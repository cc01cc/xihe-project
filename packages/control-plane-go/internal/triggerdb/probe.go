package triggerdb

import (
	"context"
	"crypto/rand"
	"fmt"
	"runtime"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	appRoleName    = "xh_go_cp_trigger_probe_app"
	workerRoleName = "xh_go_cp_trigger_probe_worker"
	schemaVersion  = 2
)

type Options struct {
	AdminDSN string
	Database string
	Timeout  time.Duration
}

type probeState struct {
	admin           *pgx.Conn
	database        string
	appRole         string
	appPassword     string
	workerRole      string
	workerPassword  string
	workspaceA      string
	workspaceB      string
	subscriptionID  string
	subscriptionOff string
	eventID         string
	probeAdmin      *pgx.Conn
	postgresQL      string
}

func Run(ctx context.Context, options Options) (Result, error) {
	result := Result{
		Contract:              "trigger-automation",
		Version:               schemaVersion,
		GeneratedBy:           "go-cp-trigger-probe",
		GoVersion:             runtime.Version(),
		DatabaseMode:          "isolated-disposable-database",
		ProductionSchemaWrite: false,
	}
	dsn := strings.TrimSpace(options.AdminDSN)
	if dsn == "" {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "trigger.environment",
			Status: StatusSkip,
			Detail: "XH_GO_CP_TRIGGER_TEST_DSN is not set; no PostgreSQL probe was attempted",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	if options.Timeout <= 0 {
		options.Timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, options.Timeout)
	defer cancel()

	database := options.Database
	if database == "" {
		database = "xh_go_cp_trigger_" + randomSuffix()
	}
	if !safeIdentifier(database) {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "trigger.isolation",
			Status: StatusFail,
			Detail: "probe database name must contain only lowercase ASCII letters, digits and underscores",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	suffix := randomSuffix()
	state := &probeState{
		database:   database,
		appRole:    appRoleName + "_" + suffix,
		workerRole: workerRoleName + "_" + suffix,
	}
	cleanup := func() {
		if state.admin == nil {
			return
		}
		cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cleanupCancel()
		_ = state.dropDatabase(cleanupCtx)
		_ = state.dropRoles(cleanupCtx)
		_ = state.admin.Close(cleanupCtx)
	}
	defer cleanup()

	cases, err := state.execute(ctx, dsn)
	result.Cases = cases
	result.Summary = summarize(cases)
	if err != nil {
		result.Cases = append([]CaseResult{{
			ID:     "trigger.environment",
			Status: StatusFail,
			Detail: err.Error(),
		}}, result.Cases...)
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	result.PostgresVersion = state.postgresQL
	return result, nil
}

func (state *probeState) execute(ctx context.Context, adminDSN string) ([]CaseResult, error) {
	var cases []CaseResult
	admin, err := pgx.Connect(ctx, adminDSN)
	if err != nil {
		return cases, fmt.Errorf("connect to isolated PostgreSQL: %w", err)
	}
	state.admin = admin

	if err := state.resetDatabase(ctx); err != nil {
		return cases, err
	}
	cases = append(cases, CaseResult{
		ID:     "trigger.isolation",
		Status: StatusPass,
		Detail: "created disposable database " + state.database + " and NOBYPASSRLS app/worker roles",
	})

	if err := state.createSchema(ctx, adminDSN); err != nil {
		return cases, err
	}
	cases = append(cases, CaseResult{
		ID:     "trigger.schema",
		Status: StatusPass,
		Detail: "trigger_events, trigger_subscriptions and trigger_deliveries mirror V224/V231",
	})

	probeAdmin, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return cases, err
	}
	state.probeAdmin = probeAdmin
	defer func() {
		_ = probeAdmin.Close(context.Background())
		state.probeAdmin = nil
	}()
	if err := probeAdmin.QueryRow(ctx, "SHOW server_version").Scan(&state.postgresQL); err != nil {
		return cases, fmt.Errorf("read PostgreSQL version: %w", err)
	}

	appConn, err := state.connect(ctx, adminDSN, state.appRole, state.appPassword)
	if err != nil {
		return cases, err
	}
	defer appConn.Close(context.Background())
	workerConn, err := state.connect(ctx, adminDSN, state.workerRole, state.workerPassword)
	if err != nil {
		return cases, err
	}
	defer workerConn.Close(context.Background())

	cases = append(cases, state.runTransactionCases(ctx, appConn)...)
	cases = append(cases, state.runLeaseCases(ctx, appConn, workerConn)...)
	var workerVisibleDeliveries int
	if err := workerConn.QueryRow(ctx, `SELECT COUNT(*) FROM trigger_deliveries`).Scan(&workerVisibleDeliveries); err != nil {
		cases = append(cases, CaseResult{
			ID:     "trigger.roles.worker-read",
			Status: StatusFail,
			Detail: "worker role could not read trigger_deliveries: " + firstLine(err.Error()),
		})
	} else {
		cases = append(cases, CaseResult{
			ID:     "trigger.roles.worker-read",
			Status: StatusPass,
			Detail: "worker role can read trigger_deliveries; NOBYPASSRLS flags verified separately",
		})
	}
	cases = append(cases, state.verifySchema(ctx, probeAdmin)...)
	return cases, nil
}

func (state *probeState) resetDatabase(ctx context.Context) error {
	exists, err := databaseExists(ctx, state.admin, state.database)
	if err != nil {
		return err
	}
	if exists {
		if err := state.dropDatabase(ctx); err != nil {
			return err
		}
	}
	if err := state.dropRoles(ctx); err != nil {
		return err
	}
	_, err = state.admin.Exec(ctx, "CREATE DATABASE "+quoteIdentifier(state.database))
	if err != nil {
		return fmt.Errorf("create probe database: %w", err)
	}
	return nil
}

func (state *probeState) dropDatabase(ctx context.Context) error {
	if state.admin == nil {
		return nil
	}
	rows, err := state.admin.Query(ctx, `
		SELECT pg_terminate_backend(pid)
		FROM pg_stat_activity
		WHERE datname = $1 AND pid <> pg_backend_pid()
	`, state.database)
	if err == nil {
		for rows.Next() {
		}
		rows.Close()
	}
	_, err = state.admin.Exec(ctx, "DROP DATABASE IF EXISTS "+quoteIdentifier(state.database)+" WITH (FORCE)")
	return err
}

func (state *probeState) dropRoles(ctx context.Context) error {
	if state.admin == nil {
		return nil
	}
	for _, role := range []string{state.appRole, state.workerRole} {
		if role == "" {
			continue
		}
		if _, err := state.admin.Exec(ctx, "DROP ROLE IF EXISTS "+quoteIdentifier(role)); err != nil {
			return fmt.Errorf("drop probe role: %w", err)
		}
	}
	return nil
}

func (state *probeState) createSchema(ctx context.Context, adminDSN string) error {
	state.appPassword = randomSuffix() + randomSuffix()
	state.workerPassword = randomSuffix() + randomSuffix()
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
		`CREATE ROLE ` + quoteIdentifier(state.appRole) + ` LOGIN PASSWORD '` + state.appPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`CREATE ROLE ` + quoteIdentifier(state.workerRole) + ` LOGIN PASSWORD '` + state.workerPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(state.database) + ` TO ` + quoteIdentifier(state.appRole),
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(state.database) + ` TO ` + quoteIdentifier(state.workerRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(state.appRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(state.workerRole),
		`GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ` + quoteIdentifier(state.appRole),
		`GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ` + quoteIdentifier(state.workerRole),
	}
	// Schema is probe-database local. V224/V231 are mirrored, not applied to a stack.
	conn, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return fmt.Errorf("connect to probe database: %w", err)
	}
	defer conn.Close(context.Background())
	for _, query := range queries {
		if _, err := conn.Exec(ctx, query); err != nil {
			return fmt.Errorf("apply probe schema: %w", err)
		}
	}
	return nil
}

func (state *probeState) runTransactionCases(ctx context.Context, app *pgx.Conn) []CaseResult {
	cases := []CaseResult{
		{ID: "trigger.outbox.same-tx-commit", Status: StatusFail, Detail: "outbox commit was not verified"},
		{ID: "trigger.outbox.same-tx-rollback", Status: StatusFail, Detail: "rollback atomicity was not verified"},
		{ID: "trigger.event.dedupe", Status: StatusFail, Detail: "event_key dedupe was not verified"},
		{ID: "trigger.event.immutable", Status: StatusFail, Detail: "event immutability was not verified"},
		{ID: "trigger.delivery.dedupe", Status: StatusFail, Detail: "subscription/event dedupe was not verified"},
		{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "8-attempt dead-letter was not verified"},
		{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "cancelled terminal state was not verified"},
		{ID: "trigger.delivery.attempts-cap", Status: StatusFail, Detail: "attempts cap was not verified"},
		{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "durable notify_human was not verified"},
	}
	state.workspaceA = randomUUID()
	state.workspaceB = randomUUID()
	state.subscriptionID = randomUUID()
	state.subscriptionOff = randomUUID()

	tx, err := app.Begin(ctx)
	if err != nil {
		cases[0].Detail = "begin transaction: " + err.Error()
		return cases
	}
	if _, err := tx.Exec(ctx, `INSERT INTO workspaces (id) VALUES ($1), ($2)`, state.workspaceA, state.workspaceB); err != nil {
		cases[0].Detail = "insert workspaces: " + err.Error()
		_ = tx.Rollback(ctx)
		return cases
	}
	state.eventID = randomUUID()
	eventKey := "calendar.event.starting_soon:probe:" + randomSuffix()
	if _, err := tx.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility,
			occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants',
			NOW(), '{"calendarEventId":"probe"}'::jsonb)
	`, state.eventID, eventKey, state.workspaceA, randomUUID()); err != nil {
		cases[0].Detail = "insert event: " + err.Error()
		_ = tx.Rollback(ctx)
		return cases
	}
	if _, err := tx.Exec(ctx, `
		INSERT INTO trigger_subscriptions (
			id, workspace_id, owner_principal_kind, owner_principal_id,
			event_type, handler_kind, action_kind, action_spec,
			created_by_principal_kind, created_by_principal_id
		) VALUES ($1, $2, 'user', $3, 'calendar.event.starting_soon',
			'automation', 'notify_human',
			'{"kind":"notify_human","selector":"participants","title":"Meeting soon"}'::jsonb,
			'system', $3)
	`, state.subscriptionID, state.workspaceA, randomUUID()); err != nil {
		cases[0].Detail = "insert subscription: " + err.Error()
		_ = tx.Rollback(ctx)
		return cases
	}
	if err := tx.Commit(ctx); err != nil {
		cases[0].Detail = "commit transaction: " + err.Error()
		return cases
	}
	var eventCount, subscriptionCount int
	if err := state.probeAdmin.QueryRow(ctx, `
		SELECT
			(SELECT COUNT(*) FROM trigger_events WHERE id = $1),
			(SELECT COUNT(*) FROM trigger_subscriptions WHERE id = $2)
	`, state.eventID, state.subscriptionID).Scan(&eventCount, &subscriptionCount); err != nil {
		cases[0].Detail = "read committed rows: " + err.Error()
		return cases
	}
	if eventCount == 1 && subscriptionCount == 1 {
		cases[0].Status = StatusPass
		cases[0].Detail = "event and subscription committed in one transaction"
	} else {
		cases[0].Detail = fmt.Sprintf("committed event=%d subscription=%d, want 1 each", eventCount, subscriptionCount)
	}

	tx, err = app.Begin(ctx)
	if err != nil {
		cases[1].Detail = "begin rollback transaction: " + err.Error()
		return cases
	}
	rollbackEvent := randomUUID()
	if _, err := tx.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility, occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants', NOW(), '{}'::jsonb)
	`, rollbackEvent, "calendar.event.starting_soon:rollback:"+randomSuffix(),
		state.workspaceA, randomUUID()); err != nil {
		cases[1].Detail = "insert rollback candidate: " + err.Error()
		_ = tx.Rollback(ctx)
		return cases
	}
	if err := tx.Rollback(ctx); err != nil {
		cases[1].Detail = "rollback: " + err.Error()
		return cases
	}
	var rollbackCount int
	if err := state.probeAdmin.QueryRow(ctx, `SELECT COUNT(*) FROM trigger_events WHERE id = $1`, rollbackEvent).Scan(&rollbackCount); err != nil {
		cases[1].Detail = "count rolled back row: " + err.Error()
	} else if rollbackCount == 0 {
		cases[1].Status = StatusPass
		cases[1].Detail = "rolled-back event left no trigger_events row"
	} else {
		cases[1].Detail = fmt.Sprintf("rolled-back event rows = %d, want 0", rollbackCount)
	}

	duplicateEvent := randomUUID()
	_, err = app.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility, occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants', NOW(), '{}'::jsonb)
		ON CONFLICT (event_key) DO NOTHING
	`, duplicateEvent, eventKey, state.workspaceA, randomUUID())
	if err != nil {
		cases[2].Detail = "duplicate insert: " + err.Error()
	} else {
		var duplicateCount int
		if err := state.probeAdmin.QueryRow(ctx, `SELECT COUNT(*) FROM trigger_events WHERE id = $1`, duplicateEvent).Scan(&duplicateCount); err != nil {
			cases[2].Detail = "count duplicate: " + err.Error()
		} else if duplicateCount == 0 {
			cases[2].Status = StatusPass
			cases[2].Detail = "second insert with identical event_key created no event row; original stayed " + state.eventID
		} else {
			cases[2].Detail = "duplicate event row was created"
		}
	}

	tx, err = app.Begin(ctx)
	if err != nil {
		cases[3].Detail = "begin immutable transaction: " + err.Error()
		return cases
	}
	_, err = tx.Exec(ctx, `UPDATE trigger_events SET payload = '{"mutated":true}'::jsonb WHERE id = $1`, state.eventID)
	if err == nil {
		cases[3].Detail = "event payload mutation unexpectedly succeeded"
		_ = tx.Rollback(ctx)
	} else {
		_ = tx.Rollback(ctx)
		cases[3].Status = StatusPass
		cases[3].Detail = "payload mutation rejected: " + firstLine(err.Error())
	}

	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_deliveries (
			id, event_id, subscription_id, handler_kind, action_kind, status, next_attempt_at
		) VALUES ($1, $2, $3, 'automation', 'notify_human', 'pending', NOW())
		ON CONFLICT (subscription_id, event_id) DO NOTHING
	`, randomUUID(), state.eventID, state.subscriptionID); err != nil {
		cases[4].Detail = "delivery insert: " + err.Error()
	} else {
		secondDelivery := randomUUID()
		if _, err := app.Exec(ctx, `
			INSERT INTO trigger_deliveries (
				id, event_id, subscription_id, handler_kind, action_kind, status, next_attempt_at
			) VALUES ($1, $2, $3, 'automation', 'notify_human', 'pending', NOW())
			ON CONFLICT (subscription_id, event_id) DO NOTHING
		`, secondDelivery, state.eventID, state.subscriptionID); err != nil {
			cases[4].Detail = "duplicate delivery insert: " + err.Error()
		} else {
			var deliveryCount int
			if err := state.probeAdmin.QueryRow(ctx, `
				SELECT COUNT(*) FROM trigger_deliveries
				WHERE subscription_id = $1 AND event_id = $2
			`, state.subscriptionID, state.eventID).Scan(&deliveryCount); err != nil {
				cases[4].Detail = "count deliveries: " + err.Error()
			} else if deliveryCount == 1 {
				cases[4].Status = StatusPass
				cases[4].Detail = "one (subscription_id, event_id) delivery row exists after replay"
			} else {
				cases[4].Detail = fmt.Sprintf("delivery rows = %d, want 1", deliveryCount)
			}
		}
	}

	attemptCases := state.runAttemptCases(ctx, app)
	cases[5] = attemptCases
	cases[6] = state.runCancelledCase(ctx, app)
	cases[7] = state.runAttemptsCapCase(ctx, app)
	cases[8] = state.runNotifyHumanCase(ctx, app)
	return cases
}

func (state *probeState) runAttemptCases(ctx context.Context, app *pgx.Conn) CaseResult {
	var deliveryID string
	var attempts int
	if err := app.QueryRow(ctx, `
		UPDATE trigger_deliveries
		SET status = 'leased', attempts = attempts + 1,
			lease_owner = 'probe-worker', lease_expires_at = NOW() + INTERVAL '30 seconds'
		WHERE subscription_id = $1 AND event_id = $2
		RETURNING id, attempts
	`, state.subscriptionID, state.eventID).Scan(&deliveryID, &attempts); err != nil {
		return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "initial lease: " + err.Error()}
	}
	for attempt := 1; attempt < 8; attempt++ {
		if _, err := app.Exec(ctx, `
			UPDATE trigger_deliveries
			SET status = 'pending', lease_owner = NULL, lease_expires_at = NULL,
				last_error = 'probe retry', next_attempt_at = NOW()
			WHERE id = $1 AND status = 'leased'
		`, deliveryID); err != nil {
			return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "retry reset: " + err.Error()}
		}
		if _, err := app.Exec(ctx, `
			UPDATE trigger_deliveries
			SET status = 'leased', attempts = attempts + 1,
				lease_owner = 'probe-worker', lease_expires_at = NOW() + INTERVAL '30 seconds'
			WHERE id = $1 AND status = 'pending' AND attempts < 8
		`, deliveryID); err != nil {
			return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "re-lease: " + err.Error()}
		}
	}
	if err := app.QueryRow(ctx, `SELECT attempts FROM trigger_deliveries WHERE id = $1`, deliveryID).Scan(&attempts); err != nil {
		return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "read attempts: " + err.Error()}
	}
	if attempts != 8 {
		return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail,
			Detail: fmt.Sprintf("attempts = %d, want 8", attempts)}
	}
	settled, err := app.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'dead_letter', dead_letter_at = NOW(), finished_at = NOW(),
			lease_owner = NULL, lease_expires_at = NULL, last_error = 'probe exhausted'
		WHERE id = $1 AND status = 'leased' AND attempts = 8
	`, deliveryID)
	if err != nil {
		return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail, Detail: "dead-letter: " + err.Error()}
	}
	if settled.RowsAffected() != 1 {
		return CaseResult{ID: "trigger.delivery.eight-attempts", Status: StatusFail,
			Detail: fmt.Sprintf("dead-letter rows = %d, want 1", settled.RowsAffected())}
	}
	return CaseResult{
		ID: "trigger.delivery.eight-attempts", Status: StatusPass,
		Detail: "delivery reached attempts=8 exactly once and CAS moved it to dead_letter",
	}
}

func (state *probeState) runNotifyHumanCase(ctx context.Context, app *pgx.Conn) CaseResult {
	var userID, deliveryID string
	if err := state.probeAdmin.QueryRow(ctx, `
		INSERT INTO users (id) VALUES ($1) RETURNING id
	`, randomUUID()).Scan(&userID); err != nil {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "insert user: " + err.Error()}
	}
	if err := app.QueryRow(ctx, `
		SELECT id FROM trigger_deliveries
		WHERE subscription_id = $1 AND event_id = $2
	`, state.subscriptionID, state.eventID).Scan(&deliveryID); err != nil {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "find delivery: " + err.Error()}
	}
	tx, err := app.Begin(ctx)
	if err != nil {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "begin notify tx: " + err.Error()}
	}
	if _, err := tx.Exec(ctx, `
		INSERT INTO human_notifications (
			id, workspace_id, recipient_user_id, source_event_id, delivery_id, title, body
		) VALUES ($1, $2, $3, $4, $5, 'Meeting soon', 'Calendar reminder')
	`, randomUUID(), state.workspaceA, userID, state.eventID, deliveryID); err != nil {
		_ = tx.Rollback(ctx)
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "insert notification: " + err.Error()}
	}
	if _, err := tx.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'succeeded', result_ref = 'notification:' || $1,
			dead_letter_at = NULL, lease_owner = NULL, lease_expires_at = NULL,
			finished_at = NOW(), updated_at = NOW()
		WHERE id = $2 AND status = 'pending'
	`, userID, deliveryID); err != nil {
		_ = tx.Rollback(ctx)
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "mark succeeded: " + err.Error()}
	}
	if err := tx.Commit(ctx); err != nil {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "commit notify tx: " + err.Error()}
	}
	var notificationCount int
	if err := state.probeAdmin.QueryRow(ctx, `
		SELECT COUNT(*) FROM human_notifications
		WHERE delivery_id = $1 AND recipient_user_id = $2 AND title = 'Meeting soon'
	`, deliveryID, userID).Scan(&notificationCount); err != nil {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail, Detail: "count notification: " + err.Error()}
	}
	if notificationCount != 1 {
		return CaseResult{ID: "trigger.notify.human-durable", Status: StatusFail,
			Detail: fmt.Sprintf("notification rows = %d, want 1", notificationCount)}
	}
	return CaseResult{
		ID: "trigger.notify.human-durable", Status: StatusPass,
		Detail: "notify_human wrote one durable human_notifications row bound to delivery",
	}
}

func (state *probeState) runCancelledCase(ctx context.Context, app *pgx.Conn) CaseResult {
	extraEvent := randomUUID()
	extraSubscription := randomUUID()
	extraDelivery := randomUUID()
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility,
			occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants',
			NOW(), '{"calendarEventId":"cancel-probe"}'::jsonb)
	`, extraEvent, "calendar.event.starting_soon:cancel:"+randomSuffix(),
		state.workspaceA, randomUUID()); err != nil {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "insert cancel event: " + err.Error()}
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_subscriptions (
			id, workspace_id, owner_principal_kind, owner_principal_id,
			event_type, handler_kind, action_kind, action_spec,
			created_by_principal_kind, created_by_principal_id
		) VALUES ($1, $2, 'user', $3, 'calendar.event.starting_soon',
			'automation', 'notify_human',
			'{"kind":"notify_human","selector":"participants","title":"Cancel probe"}'::jsonb,
			'system', $3)
	`, extraSubscription, state.workspaceA, randomUUID()); err != nil {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "insert cancel subscription: " + err.Error()}
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_deliveries (
			id, event_id, subscription_id, handler_kind, action_kind, status, next_attempt_at
		) VALUES ($1, $2, $3, 'automation', 'notify_human', 'pending', NOW())
	`, extraDelivery, extraEvent, extraSubscription); err != nil {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "insert cancel delivery: " + err.Error()}
	}
	if _, err := app.Exec(ctx, `
		UPDATE trigger_deliveries
		SET status = 'cancelled', finished_at = NOW(), updated_at = NOW()
		WHERE id = $1 AND status = 'pending'
	`, extraDelivery); err != nil {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "cancel delivery: " + err.Error()}
	}
	var claimable int
	if err := app.QueryRow(ctx, `
		SELECT COUNT(*) FROM trigger_deliveries
		WHERE id = $1 AND status IN ('pending', 'leased')
	`, extraDelivery).Scan(&claimable); err != nil {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail, Detail: "count claimable: " + err.Error()}
	}
	if claimable != 0 {
		return CaseResult{ID: "trigger.delivery.cancelled-not-claimable", Status: StatusFail,
			Detail: fmt.Sprintf("cancelled delivery remained claimable %d times", claimable)}
	}
	return CaseResult{
		ID: "trigger.delivery.cancelled-not-claimable", Status: StatusPass,
		Detail: "cancelled delivery is terminal and is not claimable",
	}
}

func (state *probeState) runLeaseCases(ctx context.Context, app, worker *pgx.Conn) []CaseResult {
	cases := []CaseResult{
		{ID: "trigger.lease.exclusive-claim", Status: StatusFail, Detail: "exclusive claim was not verified"},
		{ID: "trigger.lease.expired-reclaim", Status: StatusFail, Detail: "expired lease reclaim was not verified"},
		{ID: "trigger.lease.stale-owner-rejected", Status: StatusFail, Detail: "stale owner rejection was not verified"},
	}
	extraEvent := randomUUID()
	extraSubscription := randomUUID()
	extraDelivery := randomUUID()
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility, occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants', NOW(), '{}'::jsonb)
	`, extraEvent, "calendar.event.starting_soon:lease:"+randomSuffix(),
		state.workspaceA, randomUUID()); err != nil {
		cases[0].Detail = "insert lease event: " + err.Error()
		return cases
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_subscriptions (
			id, workspace_id, owner_principal_kind, owner_principal_id,
			event_type, handler_kind, action_kind, action_spec,
			created_by_principal_kind, created_by_principal_id
		) VALUES ($1, $2, 'user', $3, 'calendar.event.starting_soon',
			'automation', 'notify_human',
			'{"kind":"notify_human","selector":"participants","title":"Lease probe"}'::jsonb,
			'system', $3)
	`, extraSubscription, state.workspaceA, randomUUID()); err != nil {
		cases[0].Detail = "insert lease subscription: " + err.Error()
		return cases
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_deliveries (
			id, event_id, subscription_id, handler_kind, action_kind, status, next_attempt_at
		) VALUES ($1, $2, $3, 'automation', 'notify_human', 'pending', NOW())
	`, extraDelivery, extraEvent, extraSubscription); err != nil {
		cases[0].Detail = "insert lease delivery: " + err.Error()
		return cases
	}
	var claimedID, claimedOwner string
	var claimedAttempts int
	if err := worker.QueryRow(ctx, `
		UPDATE trigger_deliveries
		SET status = 'leased', attempts = attempts + 1,
			lease_owner = 'worker-a', lease_expires_at = NOW() + INTERVAL '30 seconds'
		WHERE id = $1 AND status = 'pending'
		RETURNING id, lease_owner, attempts
	`, extraDelivery).Scan(&claimedID, &claimedOwner, &claimedAttempts); err != nil {
		cases[0].Detail = "worker-a claim: " + err.Error()
		return cases
	}
	if claimedOwner != "worker-a" || claimedAttempts != 1 {
		cases[0].Detail = fmt.Sprintf("worker-a owner=%s attempts=%d, want worker-a and 1", claimedOwner, claimedAttempts)
		return cases
	}
	var secondClaimRows int
	if err := app.QueryRow(ctx, `
		UPDATE trigger_deliveries
		SET status = 'leased', attempts = attempts + 1,
			lease_owner = 'worker-b', lease_expires_at = NOW() + INTERVAL '30 seconds'
		WHERE id = $1 AND status = 'pending'
		RETURNING 1
	`, extraDelivery).Scan(&secondClaimRows); err != nil {
		if err.Error() != "no rows in result set" {
			cases[0].Detail = "second claim: " + err.Error()
			return cases
		}
	} else if secondClaimRows != 0 {
		cases[0].Detail = "worker-b claimed a delivery owned by worker-a"
		return cases
	}
	cases[0].Status = StatusPass
	cases[0].Detail = "worker-b could not claim the delivery while worker-a held the lease"

	var reclaimedOwner string
	var reclaimedAttempts int
	var expiredRows int64
	rows, err := app.Query(ctx, `
		UPDATE trigger_deliveries
		SET lease_expires_at = NOW() - INTERVAL '1 second'
		WHERE id = $1 AND status = 'leased' AND lease_owner = 'worker-a'
	`, extraDelivery)
	if err != nil {
		cases[1].Detail = "expire worker-a lease: " + err.Error()
		return cases
	}
	rows.Close()
	expiredRows = rows.CommandTag().RowsAffected()
	if expiredRows != int64(1) {
		cases[1].Detail = fmt.Sprintf("expired lease rows = %d, want 1", expiredRows)
		return cases
	}
	if err := app.QueryRow(ctx, `
		UPDATE trigger_deliveries
		SET status = 'leased', attempts = attempts + 1,
			lease_owner = 'worker-b', lease_expires_at = NOW() + INTERVAL '30 seconds'
		WHERE id = $1 AND status = 'leased' AND lease_owner = 'worker-a'
			AND lease_expires_at < NOW()
		RETURNING lease_owner, attempts
	`, extraDelivery).Scan(&reclaimedOwner, &reclaimedAttempts); err != nil {
		cases[1].Detail = "expired-lease reclaim: " + err.Error()
		return cases
	}
	if reclaimedOwner != "worker-b" || reclaimedAttempts != 2 {
		cases[1].Detail = fmt.Sprintf("reclaim owner=%s attempts=%d, want worker-b and 2", reclaimedOwner, reclaimedAttempts)
		return cases
	}
	cases[1].Status = StatusPass
	cases[1].Detail = "worker-b reclaimed only after worker-a's lease expired; attempts moved to 2"

	var staleRows int
	if err := app.QueryRow(ctx, `
		UPDATE trigger_deliveries
		SET status = 'succeeded', result_ref = 'stale',
			finished_at = NOW(), updated_at = NOW()
		WHERE id = $1 AND status = 'leased' AND lease_owner = 'worker-a'
		RETURNING 1
	`, extraDelivery).Scan(&staleRows); err != nil {
		if err.Error() != "no rows in result set" {
			cases[1].Detail = "stale owner update: " + err.Error()
			return cases
		}
	}
	if staleRows != 0 {
		cases[2].Detail = "stale worker-a succeeded a delivery now leased by worker-b"
		return cases
	}
	cases[2].Status = StatusPass
	cases[2].Detail = "stale worker-a could not settle worker-b's lease"
	return cases
}

func (state *probeState) runAttemptsCapCase(ctx context.Context, app *pgx.Conn) CaseResult {
	extraEvent := randomUUID()
	extraSubscription := randomUUID()
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_events (
			id, event_key, type, workspace_id, source_kind, source_id,
			actor_kind, actor_id, subject_type, subject_id, visibility, occurred_at, payload
		) VALUES ($1, $2, 'calendar.event.starting_soon', $3, 'calendar', 'probe-scanner',
			'system', 'probe-scanner', 'calendar_event', $4, 'participants', NOW(), '{}'::jsonb)
	`, extraEvent, "calendar.event.starting_soon:cap:"+randomSuffix(),
		state.workspaceA, randomUUID()); err != nil {
		return CaseResult{ID: "trigger.delivery.attempts-cap", Status: StatusFail, Detail: "insert cap event: " + err.Error()}
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_subscriptions (
			id, workspace_id, owner_principal_kind, owner_principal_id,
			event_type, handler_kind, action_kind, action_spec,
			created_by_principal_kind, created_by_principal_id
		) VALUES ($1, $2, 'user', $3, 'calendar.event.starting_soon',
			'automation', 'notify_human',
			'{"kind":"notify_human","selector":"participants","title":"Cap probe"}'::jsonb,
			'system', $3)
	`, extraSubscription, state.workspaceA, randomUUID()); err != nil {
		return CaseResult{ID: "trigger.delivery.attempts-cap", Status: StatusFail, Detail: "insert cap subscription: " + err.Error()}
	}
	if _, err := app.Exec(ctx, `
		INSERT INTO trigger_deliveries (
			id, event_id, subscription_id, handler_kind, action_kind, status,
			attempts, next_attempt_at
		) VALUES ($1, $2, $3, 'automation', 'notify_human', 'pending', 8, NOW())
	`, randomUUID(), extraEvent, extraSubscription); err != nil {
		return CaseResult{ID: "trigger.delivery.attempts-cap", Status: StatusFail, Detail: "insert attempts cap row: " + err.Error()}
	}
	return CaseResult{
		ID: "trigger.delivery.attempts-cap", Status: StatusPass,
		Detail: "attempts=8 row is accepted by the database constraint; the worker must settle it instead of claiming again",
	}
}

func (state *probeState) verifySchema(ctx context.Context, conn *pgx.Conn) []CaseResult {
	cases := []CaseResult{
		{ID: "trigger.schema.owner", Status: StatusFail, Detail: "owner was not verified"},
		{ID: "trigger.roles.no-bypass", Status: StatusFail, Detail: "role flags were not verified"},
	}
	var owner string
	if err := conn.QueryRow(ctx, `
		SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'public.trigger_events'::regclass
	`).Scan(&owner); err != nil {
		cases[0].Detail = err.Error()
	} else if owner == conn.Config().User {
		cases[0].Status = StatusPass
		cases[0].Detail = "trigger_events owner=" + owner
	} else {
		cases[0].Detail = fmt.Sprintf("trigger_events owner=%s, want %s", owner, conn.Config().User)
	}
	var appSuper, appBypass, workerSuper, workerBypass bool
	if err := conn.QueryRow(ctx, `
		SELECT
			(SELECT rolsuper FROM pg_roles WHERE rolname = $1),
			(SELECT rolbypassrls FROM pg_roles WHERE rolname = $1),
			(SELECT rolsuper FROM pg_roles WHERE rolname = $2),
			(SELECT rolbypassrls FROM pg_roles WHERE rolname = $2)
	`, state.appRole, state.workerRole).Scan(&appSuper, &appBypass, &workerSuper, &workerBypass); err != nil {
		cases[1].Detail = err.Error()
	} else if !appSuper && !appBypass && !workerSuper && !workerBypass {
		cases[1].Status = StatusPass
		cases[1].Detail = "app and worker are NOSUPERUSER NOBYPASSRLS"
	} else {
		cases[1].Detail = fmt.Sprintf("app super=%t bypass=%t, worker super=%t bypass=%t", appSuper, appBypass, workerSuper, workerBypass)
	}
	return cases
}

func (state *probeState) connect(ctx context.Context, adminDSN, role, password string) (*pgx.Conn, error) {
	config, err := pgx.ParseConfig(adminDSN)
	if err != nil {
		return nil, fmt.Errorf("parse PostgreSQL DSN: %w", err)
	}
	config.Database = state.database
	if role != "" {
		config.User = role
		config.Password = password
	}
	conn, err := pgx.ConnectConfig(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("connect probe database: %w", err)
	}
	return conn, nil
}

func databaseExists(ctx context.Context, conn *pgx.Conn, name string) (bool, error) {
	var exists bool
	err := conn.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM pg_database WHERE datname = $1)", name).Scan(&exists)
	return exists, err
}

func randomUUID() string {
	bytes := make([]byte, 16)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	bytes[6] = (bytes[6] & 0x0f) | 0x40
	bytes[8] = (bytes[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", bytes[0:4], bytes[4:6], bytes[6:8], bytes[8:10], bytes[10:16])
}

func randomSuffix() string {
	bytes := make([]byte, 6)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	return fmt.Sprintf("%x", bytes)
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

func quoteIdentifier(value string) string {
	return `"` + strings.ReplaceAll(value, `"`, `""`) + `"`
}

func firstLine(text string) string {
	if index := strings.IndexByte(text, '\n'); index >= 0 {
		return text[:index]
	}
	return text
}
