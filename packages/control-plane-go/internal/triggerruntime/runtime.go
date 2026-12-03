package triggerruntime

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"time"
	"unicode/utf8"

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
		if subscription.WorkspaceID != event.WorkspaceID {
			return PublishResult{}, fmt.Errorf(
				"subscription %s workspace %s does not match event workspace %s",
				subscription.ID, subscription.WorkspaceID, event.WorkspaceID,
			)
		}
		if subscription.EnabledSince.IsZero() {
			subscription.EnabledSince = event.OccurredAt
		}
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
				enabled, enabled_since, created_by_principal_kind, created_by_principal_id
			) VALUES ($1, $2, $3, $4, $5, $6::jsonb, $7, $8, $9::jsonb,
				$10, $11, $12, $13)
			ON CONFLICT (id) DO NOTHING
		`, subscription.ID, subscription.WorkspaceID, subscription.OwnerPrincipalKind,
			subscription.OwnerPrincipalID, subscription.EventType, string(item.filter),
			subscription.HandlerKind, subscription.ActionKind, string(item.action),
			subscription.Enabled, subscription.EnabledSince,
			subscription.CreatedByPrincipalKind, subscription.CreatedByPrincipalID); err != nil {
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
		WHERE workspace_id = $1
			AND event_type = $2
			AND enabled
			AND enabled_since <= $3
			AND handler_kind = 'automation'
		ORDER BY created_at, id
	`, event.WorkspaceID, event.Type, event.OccurredAt)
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
	Lease        time.Duration
	Now          func() time.Time
	BatchSize    int
	PollInterval time.Duration
	Executor     ActionExecutor
}

type Worker struct {
	conn         *pgx.Conn
	workerID     string
	lease        time.Duration
	now          func() time.Time
	batchSize    int
	pollInterval time.Duration
	executor     ActionExecutor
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
	batchSize := options.BatchSize
	if batchSize <= 0 {
		batchSize = 20
	}
	pollInterval := options.PollInterval
	if pollInterval <= 0 {
		pollInterval = time.Second
	}
	executor := options.Executor
	if executor == nil {
		executor = NewActionRegistry()
	}
	return &Worker{
		conn:         conn,
		workerID:     workerID,
		lease:        lease,
		now:          now,
		batchSize:    batchSize,
		pollInterval: pollInterval,
		executor:     executor,
	}
}

func (w *Worker) ClaimDue(ctx context.Context) (*ClaimedDelivery, error) {
	claimed, err := w.ClaimBatch(ctx, 1)
	if err != nil || len(claimed) == 0 {
		return nil, err
	}
	return &claimed[0], nil
}

// ClaimBatch leases up to limit due automation deliveries. The lease and the
// attempt counter move in the same statement, so an expired worker cannot
// silently execute under a newer owner.
func (w *Worker) ClaimBatch(ctx context.Context, limit int) ([]ClaimedDelivery, error) {
	if w == nil || w.conn == nil {
		return nil, errors.New("worker connection is nil")
	}
	if limit <= 0 {
		limit = w.batchSize
	}
	if limit <= 0 {
		limit = 1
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
			AND handler_kind = 'automation'
			AND (status = 'pending' OR (status = 'leased' AND lease_expires_at <= $1))
	`, now, MaxAttempts); err != nil {
		return nil, fmt.Errorf("settle exhausted deliveries: %w", err)
	}

	rows, err := tx.Query(ctx, `
		WITH candidate AS (
			SELECT id
			FROM trigger_deliveries
			WHERE handler_kind = 'automation'
				AND attempts < $2
				AND (
					(status = 'pending' AND next_attempt_at <= $1)
					OR (status = 'leased' AND lease_expires_at <= $1)
				)
			ORDER BY next_attempt_at, created_at
			FOR UPDATE SKIP LOCKED
			LIMIT $5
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
	`, now, MaxAttempts, w.workerID, now.Add(w.lease), limit)
	if err != nil {
		return nil, fmt.Errorf("claim trigger delivery: %w", err)
	}
	var claimed []ClaimedDelivery
	for rows.Next() {
		var item ClaimedDelivery
		if err := rows.Scan(
			&item.ID, &item.EventID, &item.SubscriptionID,
			&item.ActionKind, &item.Attempts, &item.LeaseOwner,
		); err != nil {
			rows.Close()
			return nil, fmt.Errorf("scan claimed trigger delivery: %w", err)
		}
		claimed = append(claimed, item)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return nil, fmt.Errorf("iterate claimed trigger deliveries: %w", err)
	}
	rows.Close()
	if err := tx.Commit(ctx); err != nil {
		return nil, fmt.Errorf("commit claim transaction: %w", err)
	}
	return claimed, nil
}

type deliveryContext struct {
	Event          Event
	Subscription   Subscription
	Status         string
	LeaseOwner     string
	LeaseExpiresAt time.Time
	Attempts       int
}

func (w *Worker) RunOnce(ctx context.Context) (WorkerOutcome, error) {
	outcomes, err := w.runBatch(ctx, 1)
	if err != nil {
		return WorkerOutcome{}, err
	}
	if len(outcomes) == 0 {
		return WorkerOutcome{Status: "empty"}, nil
	}
	return outcomes[0], nil
}

// RunBatch claims and executes up to the configured worker batch size.
func (w *Worker) RunBatch(ctx context.Context) ([]WorkerOutcome, error) {
	return w.runBatch(ctx, w.batchSize)
}

func (w *Worker) runBatch(ctx context.Context, limit int) ([]WorkerOutcome, error) {
	claims, err := w.ClaimBatch(ctx, limit)
	if err != nil {
		return nil, err
	}
	outcomes := make([]WorkerOutcome, 0, len(claims))
	for index := range claims {
		outcome, err := w.ExecuteClaimed(ctx, &claims[index])
		if err != nil {
			if errors.Is(err, ErrLeaseLost) {
				outcomes = append(outcomes, WorkerOutcome{
					Status:     "lease_lost",
					DeliveryID: claims[index].ID,
					Attempts:   claims[index].Attempts,
					LastError:  err.Error(),
				})
				continue
			}
			return outcomes, err
		}
		outcomes = append(outcomes, outcome)
	}
	return outcomes, nil
}

// Run is the continuous claim loop. It stops only on context cancellation or a
// transport/database error. An empty poll waits on a timer, not a busy loop.
func (w *Worker) Run(ctx context.Context) error {
	for {
		outcomes, err := w.RunBatch(ctx)
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		if len(outcomes) >= w.batchSize {
			continue
		}
		timer := time.NewTimer(w.pollInterval)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil
		case <-timer.C:
		}
	}
}

// ExecuteClaimed runs the fixed action and settles the delivery. Successful
// action effects and delivery settlement commit in one transaction; failed
// action effects are rolled back before retry/dead-letter settlement.
func (w *Worker) ExecuteClaimed(
	ctx context.Context,
	claimed *ClaimedDelivery,
) (WorkerOutcome, error) {
	if claimed == nil {
		return WorkerOutcome{}, errors.New("claimed delivery is nil")
	}
	tx, err := w.conn.Begin(ctx)
	if err != nil {
		return WorkerOutcome{}, fmt.Errorf("begin action transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.Background()) }()

	delivery, err := w.loadDeliveryContext(ctx, tx, claimed.ID)
	if err != nil {
		return WorkerOutcome{}, err
	}
	if delivery.Status == "cancelled" {
		if err := tx.Commit(ctx); err != nil {
			return WorkerOutcome{}, fmt.Errorf("commit cancelled delivery read: %w", err)
		}
		return WorkerOutcome{
			Status:     "cancelled",
			DeliveryID: claimed.ID,
			Attempts:   delivery.Attempts,
		}, nil
	}
	if delivery.Status != "leased" || delivery.LeaseOwner != w.workerID {
		return WorkerOutcome{}, ErrLeaseLost
	}
	if !delivery.LeaseExpiresAt.After(w.now()) {
		return WorkerOutcome{}, ErrLeaseLost
	}
	if !delivery.Subscription.Enabled {
		if err := w.cancelDeliveryTx(ctx, tx, claimed, "subscription_disabled"); err != nil {
			return WorkerOutcome{}, err
		}
		if err := tx.Commit(ctx); err != nil {
			return WorkerOutcome{}, fmt.Errorf("commit disabled subscription cancellation: %w", err)
		}
		return WorkerOutcome{
			Status:     "cancelled",
			DeliveryID: claimed.ID,
			Attempts:   delivery.Attempts,
			LastError:  "subscription_disabled",
		}, nil
	}
	if delivery.Event.AutomationDepth > 4 ||
		(createsAutomation(delivery.Subscription.ActionKind) &&
			delivery.Event.AutomationDepth >= 4) {
		const detail = "automationDepth must be at most 4; an action at depth 4 must not create a fifth level"
		if err := w.deadLetterTx(ctx, tx, claimed,
			"automation_depth_exceeded", detail); err != nil {
			return WorkerOutcome{}, err
		}
		if err := tx.Commit(ctx); err != nil {
			return WorkerOutcome{}, fmt.Errorf("commit automation depth dead-letter: %w", err)
		}
		return WorkerOutcome{
			Status:     "dead_letter",
			DeliveryID: claimed.ID,
			Attempts:   delivery.Attempts,
			LastError:  "automation_depth_exceeded",
		}, nil
	}

	outcome, actionErr := w.executor.Execute(ctx, tx, ActionContext{
		Event:        delivery.Event,
		Subscription: delivery.Subscription,
		Delivery:     *claimed,
		Payload:      delivery.Event.Payload,
	})
	if actionErr != nil {
		_ = tx.Rollback(context.Background())
		status, settleErr := w.recordFailure(
			ctx, claimed, "action_error", truncateError(actionErr),
		)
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
	if err := requireActionOutcome(outcome); err != nil {
		_ = tx.Rollback(context.Background())
		if settleErr := w.markDeadLetter(
			ctx, claimed, "invalid_action_outcome", err.Error(),
		); settleErr != nil {
			return WorkerOutcome{}, errors.Join(err, settleErr)
		}
		return WorkerOutcome{
			Status:     "dead_letter",
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			LastError:  err.Error(),
		}, nil
	}

	switch outcome.Status {
	case ActionSucceeded:
		if err := w.succeedDeliveryTx(ctx, tx, claimed, outcome.ResultRef); err != nil {
			return WorkerOutcome{}, err
		}
		if err := tx.Commit(ctx); err != nil {
			return WorkerOutcome{}, fmt.Errorf("commit action transaction: %w", err)
		}
		return WorkerOutcome{
			Status:     "succeeded",
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			Recipients: outcome.Recipients,
			ResultRef:  outcome.ResultRef,
		}, nil
	case ActionRetryable:
		_ = tx.Rollback(context.Background())
		status, settleErr := w.recordFailure(
			ctx, claimed, outcome.Code, outcome.Detail,
		)
		if settleErr != nil {
			return WorkerOutcome{}, settleErr
		}
		return WorkerOutcome{
			Status:     status,
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			LastError:  failureText(outcome.Code, outcome.Detail),
		}, nil
	case ActionDeadLetter:
		_ = tx.Rollback(context.Background())
		if err := w.markDeadLetter(
			ctx, claimed, outcome.Code, outcome.Detail,
		); err != nil {
			return WorkerOutcome{}, err
		}
		return WorkerOutcome{
			Status:     "dead_letter",
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			LastError:  failureText(outcome.Code, outcome.Detail),
		}, nil
	case ActionTargetGone:
		_ = tx.Rollback(context.Background())
		if err := w.markCancelled(
			ctx, claimed, failureText(outcome.Code, outcome.Detail),
		); err != nil {
			return WorkerOutcome{}, err
		}
		return WorkerOutcome{
			Status:     "cancelled",
			DeliveryID: claimed.ID,
			Attempts:   claimed.Attempts,
			LastError:  failureText(outcome.Code, outcome.Detail),
		}, nil
	default:
		return WorkerOutcome{}, fmt.Errorf("unsupported action outcome %q", outcome.Status)
	}
}

func (w *Worker) loadDeliveryContext(
	ctx context.Context,
	tx pgx.Tx,
	deliveryID string,
) (deliveryContext, error) {
	var (
		delivery        deliveryContext
		event           Event
		subscription    Subscription
		subjectRevision int64
	)
	if err := tx.QueryRow(ctx, `
		SELECT event.id, event.event_key, event.type, event.workspace_id,
			event.source_kind, event.source_id, event.actor_kind, event.actor_id,
			event.subject_type, event.subject_id,
			COALESCE(event.subject_revision, 0),
			event.visibility, event.occurred_at, event.payload,
			COALESCE(event.correlation_id, ''),
			COALESCE(event.causation_event_id::text, ''),
			COALESCE(event.root_event_id::text, ''),
			event.automation_depth,
			subscription.id, subscription.workspace_id,
			subscription.owner_principal_kind, subscription.owner_principal_id,
			subscription.event_type, subscription.filter_json,
			subscription.handler_kind, subscription.action_kind,
			subscription.action_spec, subscription.enabled,
			subscription.enabled_since, subscription.revision,
			subscription.created_by_principal_kind,
			subscription.created_by_principal_id,
			delivery.status, COALESCE(delivery.lease_owner, ''),
			COALESCE(delivery.lease_expires_at, 'epoch'::timestamptz),
			delivery.attempts
		FROM trigger_deliveries AS delivery
		JOIN trigger_events AS event ON event.id = delivery.event_id
		JOIN trigger_subscriptions AS subscription
			ON subscription.id = delivery.subscription_id
		WHERE delivery.id = $1
		FOR UPDATE OF delivery
	`, deliveryID).Scan(
		&event.ID, &event.EventKey, &event.Type, &event.WorkspaceID,
		&event.SourceKind, &event.SourceID, &event.ActorKind, &event.ActorID,
		&event.SubjectType, &event.SubjectID, &subjectRevision,
		&event.Visibility, &event.OccurredAt, &event.Payload,
		&event.CorrelationID, &event.CausationEventID, &event.RootEventID,
		&event.AutomationDepth,
		&subscription.ID, &subscription.WorkspaceID,
		&subscription.OwnerPrincipalKind, &subscription.OwnerPrincipalID,
		&subscription.EventType, &subscription.FilterJSON,
		&subscription.HandlerKind, &subscription.ActionKind,
		&subscription.ActionSpec, &subscription.Enabled,
		&subscription.EnabledSince, &subscription.Revision,
		&subscription.CreatedByPrincipalKind,
		&subscription.CreatedByPrincipalID,
		&delivery.Status, &delivery.LeaseOwner,
		&delivery.LeaseExpiresAt, &delivery.Attempts,
	); err != nil {
		return delivery, fmt.Errorf("load claimed delivery: %w", err)
	}
	if subjectRevision != 0 {
		event.SubjectRevision = &subjectRevision
	}
	delivery.Event = event
	delivery.Subscription = subscription
	return delivery, nil
}

func (w *Worker) succeedDeliveryTx(
	ctx context.Context,
	tx pgx.Tx,
	claimed *ClaimedDelivery,
	resultRef string,
) error {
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
		return fmt.Errorf("settle succeeded delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return ErrLeaseLost
	}
	return nil
}

func (w *Worker) cancelDeliveryTx(
	ctx context.Context,
	tx pgx.Tx,
	claimed *ClaimedDelivery,
	reason string,
) error {
	command, err := tx.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'cancelled',
			last_error = $2,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE id = $1 AND status = 'leased' AND lease_owner = $4
	`, claimed.ID, truncateString(reason), w.now(), w.workerID)
	if err != nil {
		return fmt.Errorf("cancel delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return ErrLeaseLost
	}
	return nil
}

func (w *Worker) deadLetterTx(
	ctx context.Context,
	tx pgx.Tx,
	claimed *ClaimedDelivery,
	code string,
	detail string,
) error {
	command, err := tx.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'dead_letter',
			last_error = $2,
			dead_letter_at = $3,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE id = $1 AND status = 'leased' AND lease_owner = $4
	`, claimed.ID, failureText(code, detail), w.now(), w.workerID)
	if err != nil {
		return fmt.Errorf("dead-letter delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return ErrLeaseLost
	}
	return nil
}

func (w *Worker) markDeadLetter(
	ctx context.Context,
	claimed *ClaimedDelivery,
	code string,
	detail string,
) error {
	now := w.now()
	command, err := w.conn.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'dead_letter',
			last_error = $2,
			dead_letter_at = $3,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE id = $1 AND status = 'leased' AND lease_owner = $4
	`, claimed.ID, failureText(code, detail), now, w.workerID)
	if err != nil {
		return fmt.Errorf("dead-letter delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return ErrLeaseLost
	}
	return nil
}

func (w *Worker) markCancelled(
	ctx context.Context,
	claimed *ClaimedDelivery,
	reason string,
) error {
	now := w.now()
	command, err := w.conn.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'cancelled',
			last_error = $2,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE id = $1 AND status = 'leased' AND lease_owner = $4
	`, claimed.ID, truncateString(reason), now, w.workerID)
	if err != nil {
		return fmt.Errorf("cancel delivery: %w", err)
	}
	if command.RowsAffected() != 1 {
		return ErrLeaseLost
	}
	return nil
}

func (w *Worker) recordFailure(
	ctx context.Context,
	claimed *ClaimedDelivery,
	code string,
	detail string,
) (string, error) {
	now := w.now()
	lastError := failureText(code, detail)
	if claimed.Attempts >= MaxAttempts {
		if err := w.markDeadLetter(ctx, claimed, code, detail); err != nil {
			return "", err
		}
		return "dead_letter", nil
	}
	command, err := w.conn.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'pending',
			last_error = $2,
			next_attempt_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $4
		WHERE id = $1 AND status = 'leased' AND lease_owner = $5
	`, claimed.ID, lastError, now.Add(Backoff(claimed.Attempts)), now, w.workerID)
	if err != nil {
		return "", fmt.Errorf("record failed attempt: %w", err)
	}
	if command.RowsAffected() != 1 {
		return "", ErrLeaseLost
	}
	return "pending", nil
}

// CancelDelivery cancels a pending or leased delivery. A worker that already
// owns the lease will observe the cancelled row and must not invoke its action.
func (w *Worker) CancelDelivery(
	ctx context.Context,
	deliveryID string,
	reason string,
) (bool, error) {
	command, err := w.conn.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'cancelled',
			last_error = $2,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE id = $1 AND status IN ('pending', 'leased')
	`, deliveryID, truncateString(reason), w.now())
	if err != nil {
		return false, fmt.Errorf("cancel delivery: %w", err)
	}
	return command.RowsAffected() == 1, nil
}

// CancelPendingForSubscription is the subscription-disable hook. Leased rows
// are left for their owner to observe the disabled subscription.
func (w *Worker) CancelPendingForSubscription(
	ctx context.Context,
	subscriptionID string,
	reason string,
) (int64, error) {
	command, err := w.conn.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'cancelled',
			last_error = $2,
			finished_at = $3,
			lease_owner = NULL,
			lease_expires_at = NULL,
			updated_at = $3
		WHERE subscription_id = $1 AND status = 'pending'
	`, subscriptionID, truncateString(reason), w.now())
	if err != nil {
		return 0, fmt.Errorf("cancel pending deliveries: %w", err)
	}
	return command.RowsAffected(), nil
}

func failureText(code, detail string) string {
	if code == "" {
		code = "action_failed"
	}
	if detail == "" {
		return code
	}
	return truncateString(code + ": " + detail)
}

func truncateString(value string) string {
	if utf8.RuneCountInString(value) <= 1000 {
		return value
	}
	return string([]rune(value)[:1000])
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
