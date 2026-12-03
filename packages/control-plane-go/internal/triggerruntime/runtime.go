package triggerruntime

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

var ErrLeaseLost = errors.New("trigger delivery lease is no longer owned by this worker")

type Producer struct {
	conn *pgx.Conn
}

func NewProducer(conn *pgx.Conn) *Producer {
	return &Producer{conn: conn}
}

func (p *Producer) Publish(ctx context.Context, event Event, subscriptions ...Subscription) (PublishResult, error) {
	if p == nil || p.conn == nil {
		return PublishResult{}, errors.New("producer connection is nil")
	}
	if event.ID == "" {
		event.ID = newUUID()
	}
	payload, err := validateEvent(event)
	if err != nil {
		return PublishResult{}, err
	}
	if event.OccurredAt.IsZero() {
		event.OccurredAt = time.Now().UTC()
	}

	type preparedSubscription struct {
		subscription Subscription
		filter       []byte
		action       []byte
	}
	prepared := make([]preparedSubscription, 0, len(subscriptions))
	for _, subscription := range subscriptions {
		filter, action, err := validateSubscription(&subscription)
		if err != nil {
			return PublishResult{}, fmt.Errorf("subscription %s: %w", subscription.ID, err)
		}
		prepared = append(prepared, preparedSubscription{
			subscription: subscription,
			filter:       filter,
			action:       action,
		})
	}

	tx, err := p.conn.Begin(ctx)
	if err != nil {
		return PublishResult{}, fmt.Errorf("begin producer transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.Background()) }()

	var eventID string
	err = tx.QueryRow(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, subject_revision,
			visibility, occurred_at, payload, correlation_id,
			causation_event_id, root_event_id, automation_depth
		) VALUES (
			$1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11,
			$12, $13, $14::jsonb, NULLIF($15, ''),
			NULLIF($16, '')::uuid, NULLIF($17, '')::uuid, $18
		)
		ON CONFLICT (event_key) DO NOTHING
		RETURNING id
	`, event.ID, event.EventKey, event.Type, event.WorkspaceID, event.SourceKind,
		event.SourceID, event.ActorKind, event.ActorID, event.SubjectType,
		event.SubjectID, event.SubjectRevision, event.Visibility, event.OccurredAt,
		string(payload), event.CorrelationID, event.CausationEventID,
		event.RootEventID, event.AutomationDepth).Scan(&eventID)
	duplicate := false
	if errors.Is(err, pgx.ErrNoRows) {
		duplicate = true
		if err := tx.QueryRow(ctx, `SELECT id FROM trigger_events WHERE event_key = $1`, event.EventKey).Scan(&eventID); err != nil {
			return PublishResult{}, fmt.Errorf("read existing event by event_key: %w", err)
		}
	} else if err != nil {
		return PublishResult{}, fmt.Errorf("insert trigger event: %w", err)
	}

	for _, item := range prepared {
		subscription := item.subscription
		if _, err := tx.Exec(ctx, `
			INSERT INTO trigger_subscriptions (
				id, workspace_id, owner_principal_kind, owner_principal_id,
				event_type, filter_json, handler_kind, action_kind, action_spec,
				enabled, created_by_principal_kind, created_by_principal_id
			) VALUES ($1, $2, $3, $4, $5, $6::jsonb, $7, $8, $9::jsonb,
				$10, $11, $12)
			ON CONFLICT (id) DO NOTHING
		`, subscription.ID, subscription.WorkspaceID, subscription.OwnerPrincipalKind,
			subscription.OwnerPrincipalID, subscription.EventType, string(item.filter),
			subscription.HandlerKind, subscription.ActionKind, string(item.action),
			subscription.Enabled, subscription.CreatedByPrincipalKind,
			subscription.CreatedByPrincipalID); err != nil {
			return PublishResult{}, fmt.Errorf("insert trigger subscription %s: %w", subscription.ID, err)
		}
	}

	result := PublishResult{EventID: eventID, Duplicate: duplicate}
	if duplicate {
		if err := tx.Commit(ctx); err != nil {
			return PublishResult{}, fmt.Errorf("commit duplicate producer transaction: %w", err)
		}
		return result, nil
	}

	rows, err := tx.Query(ctx, `
		SELECT id, owner_principal_kind, owner_principal_id, handler_kind, action_kind,
			filter_json::text
		FROM trigger_subscriptions
		WHERE workspace_id = $1 AND event_type = $2 AND enabled
		ORDER BY created_at, id
	`, event.WorkspaceID, event.Type)
	if err != nil {
		return PublishResult{}, fmt.Errorf("find matching subscriptions: %w", err)
	}
	type match struct {
		id          string
		ownerKind   string
		ownerID     string
		handlerKind HandlerKind
		actionKind  ActionKind
		filter      string
	}
	var matches []match
	for rows.Next() {
		var item match
		if err := rows.Scan(&item.id, &item.ownerKind, &item.ownerID,
			&item.handlerKind, &item.actionKind, &item.filter); err != nil {
			rows.Close()
			return PublishResult{}, fmt.Errorf("scan matching subscription: %w", err)
		}
		filter, err := compileSubscriptionFilter(json.RawMessage(item.filter))
		if err != nil {
			rows.Close()
			return PublishResult{}, fmt.Errorf("decode subscription filter for %s: %w", item.id, err)
		}
		if !filter.matches(Subscription{
			OwnerPrincipalKind: item.ownerKind,
			OwnerPrincipalID:   item.ownerID,
		}, event) {
			continue
		}
		matches = append(matches, item)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return PublishResult{}, fmt.Errorf("iterate matching subscriptions: %w", err)
	}
	rows.Close()

	for _, item := range matches {
		deliveryID := newUUID()
		command, err := tx.Exec(ctx, `
			INSERT INTO trigger_deliveries (
				id, event_id, subscription_id, handler_kind, action_kind,
				status, next_attempt_at
			) VALUES ($1, $2, $3, $4, $5, 'pending', NOW())
			ON CONFLICT (subscription_id, event_id) DO NOTHING
		`, deliveryID, eventID, item.id, item.handlerKind, item.actionKind)
		if err != nil {
			return PublishResult{}, fmt.Errorf("insert trigger delivery: %w", err)
		}
		if command.RowsAffected() == 1 {
			result.DeliveryIDs = append(result.DeliveryIDs, deliveryID)
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return PublishResult{}, fmt.Errorf("commit producer transaction: %w", err)
	}
	return result, nil
}

type WorkerOptions struct {
	Lease time.Duration
	Now   func() time.Time
}

type Worker struct {
	conn     *pgx.Conn
	workerID string
	lease    time.Duration
	now      func() time.Time
}

func NewWorker(conn *pgx.Conn, workerID string, options WorkerOptions) *Worker {
	lease := options.Lease
	if lease <= 0 {
		lease = 30 * time.Second
	}
	now := options.Now
	if now == nil {
		now = func() time.Time { return time.Now().UTC() }
	}
	return &Worker{conn: conn, workerID: workerID, lease: lease, now: now}
}

func (w *Worker) ClaimDue(ctx context.Context) (*ClaimedDelivery, error) {
	if w == nil || w.conn == nil {
		return nil, errors.New("worker connection is nil")
	}
	now := w.now()
	tx, err := w.conn.Begin(ctx)
	if err != nil {
		return nil, fmt.Errorf("begin claim transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.Background()) }()

	if _, err := tx.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'dead_letter',
			dead_letter_at = $1,
			finished_at = $1,
			lease_owner = NULL,
			lease_expires_at = NULL,
			last_error = COALESCE(last_error, 'attempt limit reached'),
			updated_at = $1
		WHERE attempts >= $2
			AND (status = 'pending' OR (status = 'leased' AND lease_expires_at <= $1))
	`, now, MaxAttempts); err != nil {
		return nil, fmt.Errorf("settle exhausted deliveries: %w", err)
	}

	var claimed ClaimedDelivery
	err = tx.QueryRow(ctx, `
		WITH candidate AS (
			SELECT id
			FROM trigger_deliveries
			WHERE attempts < $2
				AND (
					(status = 'pending' AND next_attempt_at <= $1)
					OR (status = 'leased' AND lease_expires_at <= $1)
				)
			ORDER BY next_attempt_at, created_at
			FOR UPDATE SKIP LOCKED
			LIMIT 1
		)
		UPDATE trigger_deliveries AS delivery
		SET status = 'leased',
			attempts = delivery.attempts + 1,
			lease_owner = $3,
			lease_expires_at = $4,
			started_at = COALESCE(delivery.started_at, $1),
			updated_at = $1
		FROM candidate
		WHERE delivery.id = candidate.id
		RETURNING delivery.id, delivery.event_id, delivery.subscription_id,
			delivery.action_kind, delivery.attempts, delivery.lease_owner
	`, now, MaxAttempts, w.workerID, now.Add(w.lease)).Scan(
		&claimed.ID, &claimed.EventID, &claimed.SubscriptionID,
		&claimed.ActionKind, &claimed.Attempts, &claimed.LeaseOwner,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		if err := tx.Commit(ctx); err != nil {
			return nil, fmt.Errorf("commit empty claim: %w", err)
		}
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("claim trigger delivery: %w", err)
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, fmt.Errorf("commit claim transaction: %w", err)
	}
	return &claimed, nil
}

func (w *Worker) RunOnce(ctx context.Context) (WorkerOutcome, error) {
	claimed, err := w.ClaimDue(ctx)
	if err != nil {
		return WorkerOutcome{}, err
	}
	if claimed == nil {
		return WorkerOutcome{Status: "empty"}, nil
	}
	recipients, resultRef, actionErr := w.execute(ctx, claimed)
	if actionErr != nil {
		status, settleErr := w.fail(ctx, claimed, actionErr)
		if settleErr != nil {
			return WorkerOutcome{}, errors.Join(actionErr, settleErr)
		}
		return WorkerOutcome{
			Status:     status,
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			LastError:  truncateError(actionErr),
		}, nil
	}
	return WorkerOutcome{
		Status:     "succeeded",
		DeliveryID: claimed.ID,
		Attempts:   claimed.Attempts,
		Recipients: recipients,
		ResultRef:  resultRef,
	}, nil
}

func (w *Worker) execute(ctx context.Context, claimed *ClaimedDelivery) (int, string, error) {
	tx, err := w.conn.Begin(ctx)
	if err != nil {
		return 0, "", fmt.Errorf("begin action transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.Background()) }()

	var (
		workspaceID  string
		eventPayload []byte
		ownerKind    string
		ownerID      string
		actionKind   ActionKind
		actionSpec   []byte
		status       string
		leaseOwner   string
		attempts     int
	)
	if err := tx.QueryRow(ctx, `
		SELECT event.workspace_id,
			event.payload,
			subscription.owner_principal_kind,
			subscription.owner_principal_id,
			delivery.action_kind,
			subscription.action_spec,
			delivery.status,
			COALESCE(delivery.lease_owner, ''),
			delivery.attempts
		FROM trigger_deliveries AS delivery
		JOIN trigger_events AS event ON event.id = delivery.event_id
		JOIN trigger_subscriptions AS subscription ON subscription.id = delivery.subscription_id
		WHERE delivery.id = $1
		FOR UPDATE OF delivery
	`, claimed.ID).Scan(
		&workspaceID, &eventPayload, &ownerKind, &ownerID,
		&actionKind, &actionSpec, &status, &leaseOwner, &attempts,
	); err != nil {
		return 0, "", fmt.Errorf("load claimed delivery: %w", err)
	}
	if status != "leased" || leaseOwner != w.workerID {
		return 0, "", ErrLeaseLost
	}
	if actionKind != ActionNotifyHuman {
		return 0, "", fmt.Errorf("action %q is outside this runtime slice", actionKind)
	}
	spec, recipients, err := resolveNotifyHuman(actionSpec, ownerKind, ownerID, eventPayload)
	if err != nil {
		return 0, "", err
	}
	for _, recipient := range recipients {
		if _, err := tx.Exec(ctx, `
			INSERT INTO human_notifications (
				id, workspace_id, recipient_user_id, source_event_id,
				delivery_id, title, body
			) VALUES ($1, $2, $3, $4, $5, $6, NULLIF($7, ''))
			ON CONFLICT (delivery_id, recipient_user_id) DO NOTHING
		`, newUUID(), workspaceID, recipient, claimed.EventID, claimed.ID,
			spec.Title, spec.Body); err != nil {
			return 0, "", fmt.Errorf("write durable human notification: %w", err)
		}
	}
	resultRef := "notification:" + claimed.ID
	command, err := tx.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'succeeded',
			finished_at = $2,
			lease_owner = NULL,
			lease_expires_at = NULL,
			result_ref = $3,
			last_error = NULL,
			updated_at = $2
		WHERE id = $1 AND status = 'leased' AND lease_owner = $4
	`, claimed.ID, w.now(), resultRef, w.workerID)
	if err != nil {
		return 0, "", fmt.Errorf("settle succeeded delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return 0, "", ErrLeaseLost
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, "", fmt.Errorf("commit action transaction: %w", err)
	}
	return len(recipients), resultRef, nil
}

func (w *Worker) fail(ctx context.Context, claimed *ClaimedDelivery, cause error) (string, error) {
	now := w.now()
	status := "pending"
	if claimed.Attempts >= MaxAttempts {
		status = "dead_letter"
	}
	lastError := truncateError(cause)
	var rowsAffected int64
	var err error
	if status == "dead_letter" {
		commandTag, execErr := w.conn.Exec(ctx, `
			UPDATE trigger_deliveries
			SET status = 'dead_letter',
				last_error = $2,
				dead_letter_at = $3,
				finished_at = $3,
				lease_owner = NULL,
				lease_expires_at = NULL,
				updated_at = $3
			WHERE id = $1 AND status = 'leased' AND lease_owner = $4
		`, claimed.ID, lastError, now, w.workerID)
		err = execErr
		rowsAffected = commandTag.RowsAffected()
	} else {
		commandTag, execErr := w.conn.Exec(ctx, `
			UPDATE trigger_deliveries
			SET status = 'pending',
				last_error = $2,
				next_attempt_at = $3,
				lease_owner = NULL,
				lease_expires_at = NULL,
				updated_at = $4
			WHERE id = $1 AND status = 'leased' AND lease_owner = $5
		`, claimed.ID, lastError, now.Add(Backoff(claimed.Attempts)), now, w.workerID)
		err = execErr
		rowsAffected = commandTag.RowsAffected()
	}
	if err != nil {
		return "", fmt.Errorf("record failed attempt: %w", err)
	}
	if rowsAffected != 1 {
		return "", ErrLeaseLost
	}
	return status, nil
}

func newUUID() string {
	bytes := make([]byte, 16)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	bytes[6] = (bytes[6] & 0x0f) | 0x40
	bytes[8] = (bytes[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", bytes[0:4], bytes[4:6], bytes[6:8], bytes[8:10], bytes[10:16])
}
