package triggerruntime

import (
	"context"
	"fmt"
	"strings"

	"github.com/jackc/pgx/v5"
)

type schemaOptions struct {
	Database       string
	AppRole        string
	AppPassword    string
	WorkerRole     string
	WorkerPassword string
}

func applyProbeSchema(ctx context.Context, conn *pgx.Conn, options schemaOptions) error {
	queries := []string{
		`CREATE TABLE workspaces (
			id UUID PRIMARY KEY
		)`,
		`CREATE TABLE users (
			id UUID PRIMARY KEY
		)`,
		`CREATE TABLE trigger_events (
			id UUID PRIMARY KEY,
			event_key VARCHAR(200) NOT NULL,
			type VARCHAR(80) NOT NULL,
			schema_version SMALLINT NOT NULL DEFAULT 1,
			workspace_id UUID NOT NULL,
			source_kind VARCHAR(32) NOT NULL,
			source_id TEXT NOT NULL,
			actor_kind VARCHAR(16) NOT NULL,
			actor_id TEXT NOT NULL,
			subject_type VARCHAR(64) NOT NULL,
			subject_id TEXT NOT NULL,
			subject_revision BIGINT,
			visibility VARCHAR(16) NOT NULL,
			occurred_at TIMESTAMPTZ NOT NULL,
			recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			payload JSONB NOT NULL,
			correlation_id VARCHAR(200),
			causation_event_id UUID,
			root_event_id UUID,
			automation_depth SMALLINT NOT NULL DEFAULT 0,
			fanout_at TIMESTAMPTZ,
			CONSTRAINT fk_trigger_events_workspace
				FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
			CONSTRAINT uq_trigger_events_key UNIQUE (event_key),
			CONSTRAINT ck_trigger_events_schema_version CHECK (schema_version = 1),
			CONSTRAINT ck_trigger_events_type CHECK (type IN (
				'approval.requested', 'chat.run.terminal', 'job.terminal',
				'workspace.file.changed', 'schedule.due',
				'calendar.event.starting_soon', 'workspace_task.completed',
				'webhook.received'
			)),
			CONSTRAINT ck_trigger_events_source_kind CHECK (source_kind IN (
				'approval', 'chat_run', 'workspace_job', 'file', 'schedule', 'calendar',
				'workspace_task', 'webhook'
			)),
			CONSTRAINT ck_trigger_events_actor_kind CHECK (actor_kind IN ('user', 'agent', 'system')),
			CONSTRAINT ck_trigger_events_visibility
				CHECK (visibility IN ('session', 'workspace', 'owner', 'participants')),
			CONSTRAINT ck_trigger_events_depth CHECK (automation_depth BETWEEN 0 AND 4),
			CONSTRAINT ck_trigger_events_payload CHECK (jsonb_typeof(payload) = 'object')
		)`,
		`CREATE INDEX idx_trigger_events_unfanned ON trigger_events (recorded_at) WHERE fanout_at IS NULL`,
		`CREATE FUNCTION trigger_events_reject_fact_mutation() RETURNS trigger AS $$
		BEGIN
			IF NEW.id IS DISTINCT FROM OLD.id
				OR NEW.event_key IS DISTINCT FROM OLD.event_key
				OR NEW.type IS DISTINCT FROM OLD.type
				OR NEW.schema_version IS DISTINCT FROM OLD.schema_version
				OR NEW.workspace_id IS DISTINCT FROM OLD.workspace_id
				OR NEW.source_kind IS DISTINCT FROM OLD.source_kind
				OR NEW.source_id IS DISTINCT FROM OLD.source_id
				OR NEW.actor_kind IS DISTINCT FROM OLD.actor_kind
				OR NEW.actor_id IS DISTINCT FROM OLD.actor_id
				OR NEW.subject_type IS DISTINCT FROM OLD.subject_type
				OR NEW.subject_id IS DISTINCT FROM OLD.subject_id
				OR NEW.subject_revision IS DISTINCT FROM OLD.subject_revision
				OR NEW.visibility IS DISTINCT FROM OLD.visibility
				OR NEW.occurred_at IS DISTINCT FROM OLD.occurred_at
				OR NEW.recorded_at IS DISTINCT FROM OLD.recorded_at
				OR NEW.payload IS DISTINCT FROM OLD.payload
				OR NEW.correlation_id IS DISTINCT FROM OLD.correlation_id
				OR NEW.causation_event_id IS DISTINCT FROM OLD.causation_event_id
				OR NEW.root_event_id IS DISTINCT FROM OLD.root_event_id
				OR NEW.automation_depth IS DISTINCT FROM OLD.automation_depth
				OR (OLD.fanout_at IS NOT NULL AND NEW.fanout_at IS DISTINCT FROM OLD.fanout_at)
			THEN
				RAISE EXCEPTION 'trigger_events fact columns are immutable';
			END IF;
			RETURN NEW;
		END;
		$$ LANGUAGE plpgsql`,
		`CREATE TRIGGER trg_trigger_events_fact_immutable
			BEFORE UPDATE ON trigger_events
			FOR EACH ROW EXECUTE FUNCTION trigger_events_reject_fact_mutation()`,
		`CREATE TABLE trigger_subscriptions (
			id UUID PRIMARY KEY,
			workspace_id UUID NOT NULL,
			owner_principal_kind VARCHAR(16) NOT NULL,
			owner_principal_id UUID NOT NULL,
			event_type VARCHAR(80) NOT NULL,
			filter_json JSONB NOT NULL DEFAULT '{}'::jsonb,
			handler_kind VARCHAR(16) NOT NULL,
			action_kind VARCHAR(32) NOT NULL,
			action_spec JSONB NOT NULL,
			enabled BOOLEAN NOT NULL DEFAULT TRUE,
			enabled_since TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			revision INTEGER NOT NULL DEFAULT 0,
			created_by_principal_kind VARCHAR(16) NOT NULL,
			created_by_principal_id UUID NOT NULL,
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			CONSTRAINT fk_trigger_subscriptions_workspace
				FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
			CONSTRAINT ck_trigger_subscriptions_owner_kind
				CHECK (owner_principal_kind IN ('user', 'agent')),
			CONSTRAINT ck_trigger_subscriptions_creator_kind
				CHECK (created_by_principal_kind IN ('user', 'agent', 'system')),
			CONSTRAINT ck_trigger_subscriptions_event_type CHECK (event_type IN (
				'approval.requested', 'chat.run.terminal', 'job.terminal',
				'workspace.file.changed', 'schedule.due',
				'calendar.event.starting_soon', 'workspace_task.completed',
				'webhook.received'
			)),
			CONSTRAINT ck_trigger_subscriptions_handler
				CHECK (handler_kind IN ('advice', 'automation')),
			CONSTRAINT ck_trigger_subscriptions_action CHECK (action_kind IN (
				'advise', 'notify_human', 'wake_agent', 'start_agent_run', 'start_workspace_job'
			)),
			CONSTRAINT ck_trigger_subscriptions_action_matrix CHECK (
				(handler_kind = 'advice'
					AND action_kind = 'advise'
					AND event_type = 'approval.requested')
				OR
				(handler_kind = 'automation' AND (
					(action_kind IN ('notify_human', 'start_agent_run')
						AND event_type <> 'approval.requested')
					OR
					(action_kind = 'wake_agent' AND event_type IN (
						'chat.run.terminal', 'schedule.due',
						'calendar.event.starting_soon', 'workspace_task.completed'
					))
					OR
					(action_kind = 'start_workspace_job' AND event_type IN (
						'job.terminal', 'workspace.file.changed', 'schedule.due',
						'workspace_task.completed', 'webhook.received'
					))
				))
			),
			CONSTRAINT ck_trigger_subscriptions_filter CHECK (jsonb_typeof(filter_json) = 'object'),
			CONSTRAINT ck_trigger_subscriptions_action_spec CHECK (jsonb_typeof(action_spec) = 'object'),
			CONSTRAINT ck_trigger_subscriptions_revision CHECK (revision >= 0)
		)`,
		`CREATE TABLE trigger_deliveries (
			id UUID PRIMARY KEY,
			event_id UUID NOT NULL,
			subscription_id UUID NOT NULL,
			handler_kind VARCHAR(16) NOT NULL,
			action_kind VARCHAR(32) NOT NULL,
			status VARCHAR(16) NOT NULL DEFAULT 'pending',
			attempts SMALLINT NOT NULL DEFAULT 0,
			next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			last_error VARCHAR(1000),
			dead_letter_at TIMESTAMPTZ,
			lease_owner VARCHAR(80),
			lease_expires_at TIMESTAMPTZ,
			started_at TIMESTAMPTZ,
			finished_at TIMESTAMPTZ,
			result_ref VARCHAR(200),
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			CONSTRAINT fk_trigger_deliveries_event
				FOREIGN KEY (event_id) REFERENCES trigger_events (id) ON DELETE CASCADE,
			CONSTRAINT fk_trigger_deliveries_subscription
				FOREIGN KEY (subscription_id) REFERENCES trigger_subscriptions (id) ON DELETE RESTRICT,
			CONSTRAINT uq_trigger_deliveries_subscription_event UNIQUE (subscription_id, event_id),
			CONSTRAINT ck_trigger_deliveries_handler CHECK (handler_kind IN ('advice', 'automation')),
			CONSTRAINT ck_trigger_deliveries_action CHECK (action_kind IN (
				'advise', 'notify_human', 'wake_agent', 'start_agent_run', 'start_workspace_job'
			)),
			CONSTRAINT ck_trigger_deliveries_status
				CHECK (status IN ('pending', 'leased', 'succeeded', 'dead_letter', 'cancelled')),
			CONSTRAINT ck_trigger_deliveries_attempts CHECK (attempts BETWEEN 0 AND 8),
			CONSTRAINT ck_trigger_deliveries_dead_letter
				CHECK ((status = 'dead_letter') = (dead_letter_at IS NOT NULL))
		)`,
		`CREATE INDEX idx_trigger_deliveries_due
			ON trigger_deliveries (next_attempt_at, created_at)
			WHERE status IN ('pending', 'leased')`,
		`CREATE TABLE human_notifications (
			id UUID PRIMARY KEY,
			workspace_id UUID NOT NULL,
			recipient_user_id UUID NOT NULL,
			source_event_id UUID NOT NULL,
			delivery_id UUID NOT NULL,
			title VARCHAR(200) NOT NULL,
			body VARCHAR(2000),
			read_at TIMESTAMPTZ,
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			CONSTRAINT fk_human_notifications_workspace
				FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
			CONSTRAINT fk_human_notifications_recipient
				FOREIGN KEY (recipient_user_id) REFERENCES users (id) ON DELETE CASCADE,
			CONSTRAINT fk_human_notifications_event
				FOREIGN KEY (source_event_id) REFERENCES trigger_events (id) ON DELETE CASCADE,
			CONSTRAINT fk_human_notifications_delivery
				FOREIGN KEY (delivery_id) REFERENCES trigger_deliveries (id) ON DELETE CASCADE,
			CONSTRAINT uq_human_notifications_delivery_recipient
				UNIQUE (delivery_id, recipient_user_id)
		)`,
		`CREATE ROLE ` + quoteIdentifier(options.AppRole) + ` LOGIN PASSWORD '` + options.AppPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`CREATE ROLE ` + quoteIdentifier(options.WorkerRole) + ` LOGIN PASSWORD '` + options.WorkerPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(options.Database) + ` TO ` + quoteIdentifier(options.AppRole),
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(options.Database) + ` TO ` + quoteIdentifier(options.WorkerRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(options.AppRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(options.WorkerRole),
		`GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ` + quoteIdentifier(options.AppRole),
		`GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ` + quoteIdentifier(options.WorkerRole),
	}
	for _, query := range queries {
		if _, err := conn.Exec(ctx, query); err != nil {
			return fmt.Errorf("apply runtime probe schema: %w", err)
		}
	}
	return nil
}

func quoteIdentifier(value string) string {
	return `"` + strings.ReplaceAll(value, `"`, `""`) + `"`
}

func safeIdentifier(value string) bool {
	if value == "" || len(value) > 63 {
		return false
	}
	for _, char := range value {
		if (char >= 'a' && char <= 'z') || (char >= '0' && char <= '9') || char == '_' {
			continue
		}
		return false
	}
	return true
}
