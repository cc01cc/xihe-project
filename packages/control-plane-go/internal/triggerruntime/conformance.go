package triggerruntime

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerdb"
	"github.com/jackc/pgx/v5"
)

type Options struct {
	AdminDSN string
	Database string
	Timeout  time.Duration
}

type probeState struct {
	admin          *pgx.Conn
	probe          *pgx.Conn
	adminDSN       string
	database       string
	appRole        string
	workerRole     string
	appPassword    string
	workerPassword string
	postgresQL     string
}

func Run(ctx context.Context, options Options) (triggerdb.Result, error) {
	result := triggerdb.Result{
		Contract:              "trigger-runtime",
		Version:               1,
		GeneratedBy:           "go-cp-trigger-runtime",
		GoVersion:             runtime.Version(),
		DatabaseMode:          "isolated-disposable-database",
		ProductionSchemaWrite: false,
	}
	dsn := strings.TrimSpace(options.AdminDSN)
	if dsn == "" {
		result.Cases = append(result.Cases, triggerdb.CaseResult{
			ID:     "trigger.runtime.environment",
			Status: triggerdb.StatusSkip,
			Detail: "XH_GO_CP_TRIGGER_TEST_DSN is not set; no PostgreSQL runtime probe was attempted",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	if options.Timeout <= 0 {
		options.Timeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, options.Timeout)
	defer cancel()

	database := options.Database
	if database == "" {
		database = "xh_go_cp_trigger_runtime_" + randomSuffix()
	}
	if !safeIdentifier(database) {
		result.Cases = append(result.Cases, triggerdb.CaseResult{
			ID:     "trigger.runtime.isolation",
			Status: triggerdb.StatusFail,
			Detail: "probe database name must contain only lowercase ASCII letters, digits and underscores",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	suffix := randomSuffix()
	state := &probeState{
		database:   database,
		appRole:    "xh_go_cp_trigger_runtime_app_" + suffix,
		workerRole: "xh_go_cp_trigger_runtime_worker_" + suffix,
	}
	defer state.cleanup()

	cases, err := state.execute(ctx, dsn)
	result.Cases = cases
	result.Summary = summarize(cases)
	if err != nil {
		result.Cases = append([]triggerdb.CaseResult{{
			ID:     "trigger.runtime.environment",
			Status: triggerdb.StatusFail,
			Detail: err.Error(),
		}}, result.Cases...)
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	result.PostgresVersion = state.postgresQL
	return result, nil
}

func (state *probeState) execute(ctx context.Context, adminDSN string) ([]triggerdb.CaseResult, error) {
	admin, err := pgx.Connect(ctx, adminDSN)
	if err != nil {
		return nil, fmt.Errorf("connect to isolated PostgreSQL: %w", err)
	}
	state.admin = admin
	state.adminDSN = adminDSN
	if err := state.resetDatabase(ctx); err != nil {
		return nil, err
	}
	if err := state.schema(ctx, adminDSN); err != nil {
		return nil, err
	}
	probe, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return nil, err
	}
	state.probe = probe
	defer probe.Close(context.Background())
	app, err := state.connect(ctx, adminDSN, state.appRole, state.appPassword)
	if err != nil {
		return nil, err
	}
	defer app.Close(context.Background())
	workerConn, err := state.connect(ctx, adminDSN, state.workerRole, state.workerPassword)
	if err != nil {
		return nil, err
	}
	defer workerConn.Close(context.Background())
	if err := state.probe.QueryRow(ctx, `SHOW server_version`).Scan(&state.postgresQL); err != nil {
		return nil, fmt.Errorf("read PostgreSQL version: %w", err)
	}

	cases := []triggerdb.CaseResult{
		{ID: "trigger.runtime.isolation", Status: triggerdb.StatusPass, Detail: "created disposable database and NOBYPASSRLS app/worker roles"},
	}
	if err := state.verifyRoles(ctx); err != nil {
		cases = append(cases, triggerdb.CaseResult{ID: "trigger.runtime.roles.no-bypass", Status: triggerdb.StatusFail, Detail: err.Error()})
	} else {
		cases = append(cases, triggerdb.CaseResult{ID: "trigger.runtime.roles.no-bypass", Status: triggerdb.StatusPass, Detail: "app and worker are NOSUPERUSER NOBYPASSRLS"})
	}
	runtimeCases, err := state.runRuntimeCases(ctx, app, workerConn)
	cases = append(cases, runtimeCases...)
	if err != nil {
		return cases, err
	}
	return cases, nil
}

func (state *probeState) runRuntimeCases(ctx context.Context, app, workerConn *pgx.Conn) ([]triggerdb.CaseResult, error) {
	cases := []triggerdb.CaseResult{
		{ID: "trigger.runtime.schema", Status: triggerdb.StatusPass, Detail: "V224/V231-shaped trigger tables are present"},
		{ID: "trigger.runtime.producer.same-tx", Status: triggerdb.StatusFail, Detail: "producer transaction was not verified"},
		{ID: "trigger.runtime.producer.rollback", Status: triggerdb.StatusFail, Detail: "producer rollback was not verified"},
		{ID: "trigger.runtime.event.dedupe", Status: triggerdb.StatusFail, Detail: "event_key replay was not verified"},
		{ID: "trigger.runtime.delivery.dedupe", Status: triggerdb.StatusFail, Detail: "subscription/event delivery dedupe was not verified"},
		{ID: "trigger.runtime.worker.notify-human", Status: triggerdb.StatusFail, Detail: "durable notify_human was not verified"},
		{ID: "trigger.runtime.worker.no-double-execute", Status: triggerdb.StatusFail, Detail: "duplicate execution was not verified"},
		{ID: "trigger.runtime.retry.backoff", Status: triggerdb.StatusFail, Detail: "failure backoff was not verified"},
		{ID: "trigger.runtime.retry.dead-letter", Status: triggerdb.StatusFail, Detail: "eight-attempt dead-letter was not verified"},
		{ID: "trigger.runtime.lease.exclusive", Status: triggerdb.StatusFail, Detail: "exclusive lease was not verified"},
		{ID: "trigger.runtime.lease.expired-reclaim", Status: triggerdb.StatusFail, Detail: "expired lease reclaim was not verified"},
	}
	successWorkspaceID := newUUID()
	failureWorkspaceID := newUUID()
	leaseWorkspaceID := newUUID()
	userID := newUUID()
	otherUserID := newUUID()
	t0 := time.Now().UTC()
	if _, err := app.Exec(ctx, `INSERT INTO workspaces (id) VALUES ($1), ($2), ($3)`,
		successWorkspaceID, failureWorkspaceID, leaseWorkspaceID); err != nil {
		return cases, fmt.Errorf("insert workspaces: %w", err)
	}
	if _, err := app.Exec(ctx, `INSERT INTO users (id) VALUES ($1), ($2)`, userID, otherUserID); err != nil {
		return cases, fmt.Errorf("insert users: %w", err)
	}

	event := Event{
		ID:          newUUID(),
		EventKey:    "calendar.event.starting_soon:" + randomSuffix(),
		Type:        EventCalendarStartingSoon,
		WorkspaceID: successWorkspaceID,
		SourceKind:  "calendar",
		SourceID:    "runtime-probe",
		ActorKind:   "system",
		ActorID:     "runtime-probe",
		SubjectType: "calendar_event",
		SubjectID:   newUUID(),
		Visibility:  "participants",
		OccurredAt:  t0,
		Payload:     mustJSON(map[string]any{"participantIds": []string{userID, otherUserID}}),
	}
	subscription := Subscription{
		ID:                 newUUID(),
		WorkspaceID:        successWorkspaceID,
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   userID,
		EventType:          EventCalendarStartingSoon,
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionNotifyHuman,
		ActionSpec:         mustJSON(map[string]any{"selector": "participants", "title": "Trigger runtime probe"}),
		Enabled:            true,
	}
	producer := NewProducer(app)
	published, err := producer.Publish(ctx, event, subscription)
	if err != nil {
		return cases, fmt.Errorf("publish success event: %w", err)
	}
	var eventCount, subscriptionCount, deliveryCount int
	if err := state.probe.QueryRow(ctx, `
		SELECT
			(SELECT COUNT(*) FROM trigger_events WHERE id = $1),
			(SELECT COUNT(*) FROM trigger_subscriptions WHERE id = $2),
			(SELECT COUNT(*) FROM trigger_deliveries WHERE event_id = $1 AND subscription_id = $2)
	`, published.EventID, subscription.ID).Scan(&eventCount, &subscriptionCount, &deliveryCount); err != nil {
		return cases, fmt.Errorf("verify producer transaction: %w", err)
	}
	if eventCount == 1 && subscriptionCount == 1 && deliveryCount == 1 {
		cases[1].Status = triggerdb.StatusPass
		cases[1].Detail = "event, subscription and delivery committed in one producer transaction"
	} else {
		cases[1].Detail = fmt.Sprintf("committed event=%d subscription=%d delivery=%d, want 1 each", eventCount, subscriptionCount, deliveryCount)
	}

	rollbackEvent := Event{
		ID:          newUUID(),
		EventKey:    "calendar.event.starting_soon:rollback:" + randomSuffix(),
		Type:        EventCalendarStartingSoon,
		WorkspaceID: newUUID(),
		SourceKind:  "calendar",
		SourceID:    "runtime-probe",
		ActorKind:   "system",
		ActorID:     "runtime-probe",
		SubjectType: "calendar_event",
		SubjectID:   newUUID(),
		Visibility:  "participants",
		OccurredAt:  t0,
		Payload:     mustJSON(map[string]any{"participantIds": []string{userID}}),
	}
	rollbackSubscription := subscription
	rollbackSubscription.ID = newUUID()
	if _, err := producer.Publish(ctx, rollbackEvent, rollbackSubscription); err == nil {
		cases[2].Detail = "publisher unexpectedly committed an event with a missing workspace"
	} else {
		var count int
		if err := state.probe.QueryRow(ctx, `SELECT COUNT(*) FROM trigger_events WHERE id = $1`, rollbackEvent.ID).Scan(&count); err != nil {
			cases[2].Detail = "count rolled-back event: " + err.Error()
		} else if count == 0 {
			cases[2].Status = triggerdb.StatusPass
			cases[2].Detail = "producer transaction rolled back after the workspace foreign key failed"
		} else {
			cases[2].Detail = fmt.Sprintf("rolled-back event rows = %d, want 0", count)
		}
	}

	duplicate, err := producer.Publish(ctx, event, subscription)
	if err != nil {
		cases[3].Detail = "duplicate publish: " + err.Error()
	} else if duplicate.Duplicate && duplicate.EventID == published.EventID {
		var total int
		if err := state.probe.QueryRow(ctx, `SELECT COUNT(*) FROM trigger_events WHERE event_key = $1`, event.EventKey).Scan(&total); err != nil {
			cases[3].Detail = "count event keys: " + err.Error()
		} else if total == 1 {
			cases[3].Status = triggerdb.StatusPass
			cases[3].Detail = "event_key replay returned the original event id and created no second event"
		} else {
			cases[3].Detail = fmt.Sprintf("event rows for key = %d, want 1", total)
		}
	} else {
		cases[3].Detail = fmt.Sprintf("duplicate=%t event=%s, want true and %s", duplicate.Duplicate, duplicate.EventID, published.EventID)
	}
	if err := state.probe.QueryRow(ctx, `
		SELECT COUNT(*) FROM trigger_deliveries WHERE subscription_id = $1 AND event_id = $2
	`, subscription.ID, published.EventID).Scan(&deliveryCount); err != nil {
		cases[4].Detail = "count delivery rows: " + err.Error()
	} else if deliveryCount == 1 {
		cases[4].Status = triggerdb.StatusPass
		cases[4].Detail = "subscription/event replay produced exactly one delivery"
	} else {
		cases[4].Detail = fmt.Sprintf("delivery rows = %d, want 1", deliveryCount)
	}

	clock := &manualClock{now: t0.Add(time.Second)}
	worker := NewWorker(workerConn, "worker-go-success", WorkerOptions{Lease: 30 * time.Second, Now: clock.Now})
	outcome, err := worker.RunOnce(ctx)
	if err != nil {
		cases[5].Detail = "worker run: " + err.Error()
	} else if outcome.Status != "succeeded" || outcome.Recipients != 2 {
		cases[5].Detail = fmt.Sprintf("outcome = %+v, want succeeded with 2 recipients", outcome)
	} else {
		var notifications int
		var resultRef string
		if err := state.probe.QueryRow(ctx, `
			SELECT COUNT(*), COALESCE(MAX(result_ref), '')
			FROM human_notifications n
			JOIN trigger_deliveries d ON d.id = n.delivery_id
			WHERE n.delivery_id = $1
		`, outcome.DeliveryID).Scan(&notifications, &resultRef); err != nil {
			cases[5].Detail = "read notification rows: " + err.Error()
		} else if notifications != 2 || resultRef != "notification:"+outcome.DeliveryID {
			cases[5].Detail = fmt.Sprintf("notifications=%d resultRef=%q", notifications, resultRef)
		} else {
			cases[5].Status = triggerdb.StatusPass
			cases[5].Detail = "durable notifications were written for two recipients and delivery reached succeeded"
		}
	}
	secondOutcome, err := worker.RunOnce(ctx)
	if err != nil {
		cases[6].Detail = "second worker run: " + err.Error()
	} else {
		var notifications int
		if err := state.probe.QueryRow(ctx, `SELECT COUNT(*) FROM human_notifications WHERE delivery_id = $1`, outcome.DeliveryID).Scan(&notifications); err != nil {
			cases[6].Detail = "count repeated notifications: " + err.Error()
		} else if secondOutcome.Status == "empty" && notifications == 2 {
			cases[6].Status = triggerdb.StatusPass
			cases[6].Detail = "succeeded delivery is not claimable again; repeated execution wrote no new notifications"
		} else {
			cases[6].Detail = fmt.Sprintf("second status=%s notifications=%d, want empty and 2", secondOutcome.Status, notifications)
		}
	}

	failureEvent := Event{
		ID:          newUUID(),
		EventKey:    "calendar.event.starting_soon:retry:" + randomSuffix(),
		Type:        EventCalendarStartingSoon,
		WorkspaceID: failureWorkspaceID,
		SourceKind:  "calendar",
		SourceID:    "runtime-probe",
		ActorKind:   "system",
		ActorID:     "runtime-probe",
		SubjectType: "calendar_event",
		SubjectID:   newUUID(),
		Visibility:  "participants",
		OccurredAt:  t0,
		Payload:     mustJSON(map[string]any{"participantIds": []string{userID}}),
	}
	failureSubscription := subscription
	failureSubscription.ID = newUUID()
	failureSubscription.WorkspaceID = failureWorkspaceID
	failureSubscription.ActionSpec = mustJSON(map[string]any{
		"selector": "participants", "title": "Trigger retry probe",
	})
	if _, err := producer.Publish(ctx, failureEvent, failureSubscription); err != nil {
		return cases, fmt.Errorf("publish retry event: %w", err)
	}
	retryClock := &manualClock{now: time.Now().UTC().Add(time.Second)}
	retryScript := make([]scriptedResult, MaxAttempts)
	for index := range retryScript {
		retryScript[index] = scriptedResult{err: errors.New("transient probe failure")}
	}
	retryWorker := NewWorker(workerConn, "worker-go-retry", WorkerOptions{
		Lease: 30 * time.Second, Now: retryClock.Now,
		Executor: &scriptedExecutor{script: retryScript},
	})
	var retryOutcome WorkerOutcome
	var firstRetryStatus string
	var firstDelay time.Duration
	for attempt := 1; attempt <= MaxAttempts; attempt++ {
		retryOutcome, err = retryWorker.RunOnce(ctx)
		if err != nil {
			return cases, fmt.Errorf("retry attempt %d: %w", attempt, err)
		}
		if attempt == 1 {
			firstRetryStatus = retryOutcome.Status
			var next time.Time
			var lastError string
			if err := state.probe.QueryRow(ctx, `
				SELECT next_attempt_at, COALESCE(last_error, '')
				FROM trigger_deliveries WHERE id = $1
			`, retryOutcome.DeliveryID).Scan(&next, &lastError); err != nil {
				return cases, fmt.Errorf("read first retry schedule: %w", err)
			}
			firstDelay = next.Sub(retryClock.Now())
			if lastError == "" {
				return cases, errors.New("first failed attempt did not persist last_error")
			}
			retryClock.Set(next.Add(time.Millisecond))
			continue
		}
		if attempt < MaxAttempts {
			var next time.Time
			if err := state.probe.QueryRow(ctx, `SELECT next_attempt_at FROM trigger_deliveries WHERE id = $1`, retryOutcome.DeliveryID).Scan(&next); err != nil {
				return cases, fmt.Errorf("read retry schedule: %w", err)
			}
			retryClock.Set(next.Add(time.Millisecond))
		}
	}
	if firstDelay >= 1900*time.Millisecond && firstDelay <= 2100*time.Millisecond && firstRetryStatus == "pending" {
		cases[7].Status = triggerdb.StatusPass
		cases[7].Detail = "first failure wrote last_error and scheduled the next attempt at 2s"
	} else {
		cases[7].Detail = fmt.Sprintf("first delay=%s final status=%s", firstDelay, retryOutcome.Status)
	}
	var finalStatus string
	var finalAttempts int
	if err := state.probe.QueryRow(ctx, `
		SELECT status, attempts FROM trigger_deliveries WHERE id = $1
	`, retryOutcome.DeliveryID).Scan(&finalStatus, &finalAttempts); err != nil {
		cases[8].Detail = "read dead-letter row: " + err.Error()
	} else if finalStatus == "dead_letter" && finalAttempts == MaxAttempts {
		cases[8].Status = triggerdb.StatusPass
		cases[8].Detail = "eighth failed attempt transitioned the delivery to dead_letter with attempts=8"
	} else {
		cases[8].Detail = fmt.Sprintf("status=%s attempts=%d, want dead_letter and 8", finalStatus, finalAttempts)
	}

	leaseEvent := Event{
		ID:          newUUID(),
		EventKey:    "calendar.event.starting_soon:lease:" + randomSuffix(),
		Type:        EventCalendarStartingSoon,
		WorkspaceID: leaseWorkspaceID,
		SourceKind:  "calendar",
		SourceID:    "runtime-probe",
		ActorKind:   "system",
		ActorID:     "runtime-probe",
		SubjectType: "calendar_event",
		SubjectID:   newUUID(),
		Visibility:  "participants",
		OccurredAt:  t0,
		Payload:     mustJSON(map[string]any{"participantIds": []string{userID}}),
	}
	leaseSubscription := subscription
	leaseSubscription.ID = newUUID()
	leaseSubscription.WorkspaceID = leaseWorkspaceID
	leasePublish, err := producer.Publish(ctx, leaseEvent, leaseSubscription)
	if err != nil {
		return cases, fmt.Errorf("publish lease event: %w", err)
	}
	leaseClock := &manualClock{now: time.Now().UTC().Add(time.Second)}
	workerA := NewWorker(workerConn, "worker-go-lease-a", WorkerOptions{Lease: 30 * time.Second, Now: leaseClock.Now})
	workerB := NewWorker(workerConn, "worker-go-lease-b", WorkerOptions{Lease: 30 * time.Second, Now: leaseClock.Now})
	firstClaim, err := workerA.ClaimDue(ctx)
	if err != nil || firstClaim == nil {
		cases[9].Detail = fmt.Sprintf("worker-a claim=%v err=%v", firstClaim, err)
	} else if firstClaim.EventID != leasePublish.EventID {
		cases[9].Detail = "worker-a claimed an unexpected event"
	} else if secondClaim, err := workerB.ClaimDue(ctx); err != nil {
		cases[9].Detail = "worker-b claim: " + err.Error()
	} else if secondClaim != nil {
		cases[9].Detail = "worker-b claimed a delivery while worker-a held an unexpired lease"
	} else {
		cases[9].Status = triggerdb.StatusPass
		cases[9].Detail = "worker-b could not claim while worker-a's lease was unexpired"
	}
	leaseClock.Set(leaseClock.Now().Add(31 * time.Second))
	reclaimed, err := workerB.ClaimDue(ctx)
	if err != nil {
		cases[10].Detail = "expired reclaim: " + err.Error()
	} else if reclaimed == nil {
		cases[10].Detail = "worker-b did not reclaim the expired lease"
	} else if reclaimed.ID != firstClaim.ID || reclaimed.Attempts != 2 || reclaimed.LeaseOwner != "worker-go-lease-b" {
		cases[10].Detail = fmt.Sprintf("reclaimed id=%s attempts=%d owner=%s", reclaimed.ID, reclaimed.Attempts, reclaimed.LeaseOwner)
	} else {
		cases[10].Status = triggerdb.StatusPass
		cases[10].Detail = "worker-b reclaimed only after lease expiry; attempts advanced to 2"
	}
	parityCases, err := state.runWorkerParityCases(ctx, app, workerConn)
	cases = append(cases, parityCases...)
	if err != nil {
		return cases, err
	}
	cases = append(cases,
		triggerdb.CaseResult{
			ID:     "trigger.runtime.ingress.webhook",
			Status: triggerdb.StatusUnsupported,
			Detail: "UNSUPPORTED: webhook.received has no HTTP ingress, signature/time-window/nonce contract, or receipt-plus-event transaction in this slice",
		},
		triggerdb.CaseResult{
			ID:     "trigger.runtime.ingress.file",
			Status: triggerdb.StatusUnsupported,
			Detail: "UNSUPPORTED: workspace.file.changed has no durable source event identity in this slice and must not drive automation",
		},
	)
	return cases, nil
}

func (state *probeState) resetDatabase(ctx context.Context) error {
	if err := state.dropDatabase(ctx); err != nil {
		return err
	}
	if err := state.dropRoles(ctx); err != nil {
		return err
	}
	if _, err := state.admin.Exec(ctx, "CREATE DATABASE "+quoteIdentifier(state.database)); err != nil {
		return fmt.Errorf("create runtime probe database: %w", err)
	}
	return nil
}

func (state *probeState) schema(ctx context.Context, adminDSN string) error {
	state.appPassword = randomSuffix() + randomSuffix()
	state.workerPassword = randomSuffix() + randomSuffix()
	conn, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return err
	}
	defer conn.Close(context.Background())
	return applyProbeSchema(ctx, conn, schemaOptions{
		Database:       state.database,
		AppRole:        state.appRole,
		AppPassword:    state.appPassword,
		WorkerRole:     state.workerRole,
		WorkerPassword: state.workerPassword,
	})
}

func (state *probeState) verifyRoles(ctx context.Context) error {
	var appSuper, appBypass, workerSuper, workerBypass bool
	if err := state.admin.QueryRow(ctx, `
		SELECT
			(SELECT rolsuper FROM pg_roles WHERE rolname = $1),
			(SELECT rolbypassrls FROM pg_roles WHERE rolname = $1),
			(SELECT rolsuper FROM pg_roles WHERE rolname = $2),
			(SELECT rolbypassrls FROM pg_roles WHERE rolname = $2)
	`, state.appRole, state.workerRole).Scan(&appSuper, &appBypass, &workerSuper, &workerBypass); err != nil {
		return err
	}
	if appSuper || appBypass || workerSuper || workerBypass {
		return fmt.Errorf("app super=%t bypass=%t worker super=%t bypass=%t", appSuper, appBypass, workerSuper, workerBypass)
	}
	return nil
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
		return nil, fmt.Errorf("connect runtime probe database: %w", err)
	}
	return conn, nil
}

func (state *probeState) cleanup() {
	if state.admin == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	_ = state.dropDatabase(ctx)
	_ = state.dropRoles(ctx)
	_ = state.admin.Close(ctx)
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
			return err
		}
	}
	return nil
}

func summarize(cases []triggerdb.CaseResult) triggerdb.Summary {
	summary := triggerdb.Summary{Total: len(cases)}
	for _, testCase := range cases {
		switch testCase.Status {
		case triggerdb.StatusPass:
			summary.Pass++
		case triggerdb.StatusSkip:
			summary.Skip++
		case triggerdb.StatusFail:
			summary.Fail++
		case triggerdb.StatusUnsupported:
			summary.Unsupported++
		}
	}
	return summary
}

func mustJSON(value any) json.RawMessage {
	data, err := json.Marshal(value)
	if err != nil {
		panic(err)
	}
	return data
}

func randomSuffix() string {
	bytes := make([]byte, 6)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	return fmt.Sprintf("%x", bytes)
}

type manualClock struct {
	mu  sync.Mutex
	now time.Time
}

func (clock *manualClock) Now() time.Time {
	clock.mu.Lock()
	defer clock.mu.Unlock()
	return clock.now
}

func (clock *manualClock) Set(now time.Time) {
	clock.mu.Lock()
	defer clock.mu.Unlock()
	clock.now = now
}
