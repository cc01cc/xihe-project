package triggerruntime

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

type PostgresSubscriptionRepository struct {
	conn *pgx.Conn
}

func NewPostgresSubscriptionRepository(conn *pgx.Conn) *PostgresSubscriptionRepository {
	return &PostgresSubscriptionRepository{conn: conn}
}

const subscriptionColumns = `
	id::text, workspace_id::text, owner_principal_kind, owner_principal_id::text,
	event_type, filter_json::text, handler_kind, action_kind, action_spec::text,
	enabled, enabled_since, revision, created_by_principal_kind,
	created_by_principal_id::text
`

func (repository *PostgresSubscriptionRepository) ListAutomation(ctx context.Context,
	workspaceID string, owner *Principal) ([]Subscription, error) {
	if repository == nil || repository.conn == nil {
		return nil, errors.New("subscription repository connection is nil")
	}
	query := `SELECT ` + subscriptionColumns + `
		FROM trigger_subscriptions
		WHERE workspace_id = $1 AND handler_kind = 'automation'`
	args := []any{workspaceID}
	if owner != nil {
		query += ` AND owner_principal_kind = $2 AND owner_principal_id = $3`
		args = append(args, owner.Kind, owner.ID)
	}
	query += ` ORDER BY created_at DESC, id DESC LIMIT 500`
	rows, err := repository.conn.Query(ctx, query, args...)
	if err != nil {
		return nil, fmt.Errorf("list automation subscriptions: %w", err)
	}
	defer rows.Close()
	subscriptions := make([]Subscription, 0)
	for rows.Next() {
		subscription, err := scanSubscription(rows)
		if err != nil {
			return nil, err
		}
		subscriptions = append(subscriptions, subscription)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate automation subscriptions: %w", err)
	}
	return subscriptions, nil
}

func (repository *PostgresSubscriptionRepository) Get(ctx context.Context, workspaceID,
	id string) (Subscription, error) {
	if repository == nil || repository.conn == nil {
		return Subscription{}, errors.New("subscription repository connection is nil")
	}
	subscription, err := scanSubscription(repository.conn.QueryRow(ctx,
		`SELECT `+subscriptionColumns+`
		 FROM trigger_subscriptions
		 WHERE id = $1 AND workspace_id = $2`, id, workspaceID))
	if errors.Is(err, pgx.ErrNoRows) {
		return Subscription{}, ErrSubscriptionNotFound
	}
	return subscription, err
}

func (repository *PostgresSubscriptionRepository) Create(ctx context.Context,
	subscription Subscription) (Subscription, error) {
	if repository == nil || repository.conn == nil {
		return Subscription{}, errors.New("subscription repository connection is nil")
	}
	command, err := repository.conn.Exec(ctx, `
		INSERT INTO trigger_subscriptions (
			id, workspace_id, owner_principal_kind, owner_principal_id,
			event_type, filter_json, handler_kind, action_kind, action_spec,
			enabled, enabled_since, revision,
			created_by_principal_kind, created_by_principal_id
		) VALUES (
			$1, $2, $3, $4, $5, $6::jsonb, $7, $8, $9::jsonb,
			$10, $11, $12, $13, $14
		)
	`, subscription.ID, subscription.WorkspaceID, subscription.OwnerPrincipalKind,
		subscription.OwnerPrincipalID, subscription.EventType,
		string(subscription.FilterJSON), subscription.HandlerKind,
		subscription.ActionKind, string(subscription.ActionSpec), subscription.Enabled,
		subscription.EnabledSince, subscription.Revision,
		subscription.CreatedByPrincipalKind, subscription.CreatedByPrincipalID)
	if err != nil {
		return Subscription{}, fmt.Errorf("create trigger subscription: %w", err)
	}
	if command.RowsAffected() != 1 {
		return Subscription{}, errors.New("create trigger subscription affected no rows")
	}
	return repository.Get(ctx, subscription.WorkspaceID, subscription.ID)
}

func (repository *PostgresSubscriptionRepository) Update(ctx context.Context,
	subscription Subscription, expectedRevision int) (Subscription, error) {
	if repository == nil || repository.conn == nil {
		return Subscription{}, errors.New("subscription repository connection is nil")
	}
	tx, err := repository.conn.Begin(ctx)
	if err != nil {
		return Subscription{}, fmt.Errorf("begin subscription update: %w", err)
	}
	defer func() { _ = tx.Rollback(context.Background()) }()

	now := time.Now().UTC()
	command, err := tx.Exec(ctx, `
		UPDATE trigger_subscriptions
		SET owner_principal_kind = $1,
			owner_principal_id = $2,
			event_type = $3,
			filter_json = $4::jsonb,
			handler_kind = $5,
			action_kind = $6,
			action_spec = $7::jsonb,
			enabled = $8,
			enabled_since = $9,
			revision = $10,
			updated_at = $11
		WHERE id = $12 AND workspace_id = $13 AND revision = $14
			AND handler_kind = 'automation'
	`, subscription.OwnerPrincipalKind, subscription.OwnerPrincipalID,
		subscription.EventType, string(subscription.FilterJSON), subscription.HandlerKind,
		subscription.ActionKind, string(subscription.ActionSpec), subscription.Enabled,
		subscription.EnabledSince, subscription.Revision, now, subscription.ID,
		subscription.WorkspaceID, expectedRevision)
	if err != nil {
		return Subscription{}, fmt.Errorf("update trigger subscription: %w", err)
	}
	if command.RowsAffected() != 1 {
		return Subscription{}, ErrSubscriptionRevisionConflict
	}
	if !subscription.Enabled {
		if _, err := tx.Exec(ctx, `
			UPDATE trigger_deliveries
			SET status = 'cancelled',
				last_error = 'subscription_disabled',
				finished_at = $2,
				updated_at = $2
			WHERE subscription_id = $1 AND status = 'pending'
		`, subscription.ID, now); err != nil {
			return Subscription{}, fmt.Errorf("cancel pending subscription deliveries: %w", err)
		}
	}
	updated, err := scanSubscription(tx.QueryRow(ctx,
		`SELECT `+subscriptionColumns+`
		 FROM trigger_subscriptions
		 WHERE id = $1 AND workspace_id = $2`, subscription.ID, subscription.WorkspaceID))
	if err != nil {
		return Subscription{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Subscription{}, fmt.Errorf("commit subscription update: %w", err)
	}
	return updated, nil
}

type rowScanner interface {
	Scan(dest ...any) error
}

func scanSubscription(row rowScanner) (Subscription, error) {
	var subscription Subscription
	var filterJSON, actionSpec string
	err := row.Scan(
		&subscription.ID, &subscription.WorkspaceID, &subscription.OwnerPrincipalKind,
		&subscription.OwnerPrincipalID, &subscription.EventType, &filterJSON,
		&subscription.HandlerKind, &subscription.ActionKind, &actionSpec,
		&subscription.Enabled, &subscription.EnabledSince, &subscription.Revision,
		&subscription.CreatedByPrincipalKind, &subscription.CreatedByPrincipalID,
	)
	if err != nil {
		return Subscription{}, err
	}
	subscription.FilterJSON = json.RawMessage(filterJSON)
	subscription.ActionSpec = json.RawMessage(actionSpec)
	return subscription, nil
}
