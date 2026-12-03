package triggerruntime

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerdb"
	"github.com/jackc/pgx/v5"
)

type scriptedResult struct {
	outcome ActionOutcome
	err     error
}

type scriptedExecutor struct {
	mu     sync.Mutex
	calls  int
	script []scriptedResult
}

func (executor *scriptedExecutor) Execute(
	_ context.Context,
	_ pgx.Tx,
	action ActionContext,
) (ActionOutcome, error) {
	executor.mu.Lock()
	index := executor.calls
	executor.calls++
	executor.mu.Unlock()
	if index < len(executor.script) {
		return executor.script[index].outcome, executor.script[index].err
	}
	return ActionOutcome{
		Status:    ActionSucceeded,
		ResultRef: "scripted:" + action.Delivery.ID,
	}, nil
}

func (executor *scriptedExecutor) Calls() int {
	executor.mu.Lock()
	defer executor.mu.Unlock()
	return executor.calls
}

func (state *probeState) runWorkerParityCases(
	ctx context.Context,
	app *pgx.Conn,
	workerConn *pgx.Conn,
) ([]triggerdb.CaseResult, error) {
	cases := []triggerdb.CaseResult{
		{ID: "trigger.runtime.handler.advice-separate", Status: triggerdb.StatusFail, Detail: "advice delivery separation was not verified"},
		{ID: "trigger.runtime.worker.loop", Status: triggerdb.StatusFail, Detail: "continuous worker loop was not verified"},
		{ID: "trigger.runtime.worker.concurrent-claims", Status: triggerdb.StatusFail, Detail: "concurrent workers were not verified"},
		{ID: "trigger.runtime.worker.cancel-before-effect", Status: triggerdb.StatusFail, Detail: "cancellation before action dispatch was not verified"},
		{ID: "trigger.runtime.worker.disabled-subscription", Status: triggerdb.StatusFail, Detail: "disabled subscription was not verified"},
		{ID: "trigger.runtime.worker.retry-success", Status: triggerdb.StatusFail, Detail: "retry then success was not verified"},
		{ID: "trigger.runtime.worker.depth-guard", Status: triggerdb.StatusFail, Detail: "automation depth guard was not verified"},
		{ID: "trigger.runtime.worker.idempotent-replay", Status: triggerdb.StatusFail, Detail: "event_key replay through the worker was not verified"},
	}
	workspaceID := newUUID()
	loopWorkspaceID := newUUID()
	parallelWorkspaceID := newUUID()
	cancelWorkspaceID := newUUID()
	disabledWorkspaceID := newUUID()
	retryWorkspaceID := newUUID()
	depthWorkspaceID := newUUID()
	replayWorkspaceID := newUUID()
	ownerID := newUUID()
	participantID := newUUID()
	if _, err := app.Exec(ctx, `
		INSERT INTO workspaces (id) VALUES
			($1), ($2), ($3), ($4), ($5), ($6), ($7), ($8)
	`, workspaceID, loopWorkspaceID, parallelWorkspaceID, cancelWorkspaceID,
		disabledWorkspaceID, retryWorkspaceID, depthWorkspaceID, replayWorkspaceID); err != nil {
		return cases, fmt.Errorf("insert parity workspaces: %w", err)
	}
	if _, err := app.Exec(ctx, `INSERT INTO users (id) VALUES ($1), ($2)`,
		ownerID, participantID); err != nil {
		return cases, fmt.Errorf("insert parity users: %w", err)
	}
	producer := NewProducer(app)
	now := time.Now().UTC()

	adviceEvent := Event{
		EventKey:    "approval.requested:advice:" + randomSuffix(),
		Type:        EventApprovalRequested,
		WorkspaceID: workspaceID,
		SourceKind:  "approval",
		SourceID:    newUUID(),
		ActorKind:   "user",
		ActorID:     ownerID,
		SubjectType: "approval",
		SubjectID:   newUUID(),
		Visibility:  "owner",
		OccurredAt:  now,
		Payload:     mustJSON(map[string]any{"approvalId": newUUID()}),
	}
	adviceSubscription := Subscription{
		ID:                 newUUID(),
		WorkspaceID:        workspaceID,
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   ownerID,
		EventType:          EventApprovalRequested,
		HandlerKind:        HandlerAdvice,
		ActionKind:         ActionAdvise,
		ActionSpec:         mustJSON(map[string]any{"advisorKind": "guard"}),
		Enabled:            true,
	}
	if _, err := producer.Publish(ctx, adviceEvent, adviceSubscription); err != nil {
		return cases, fmt.Errorf("publish advice event: %w", err)
	}
	var adviceDeliveries int
	if err := state.probe.QueryRow(ctx, `
		SELECT COUNT(*) FROM trigger_deliveries WHERE subscription_id = $1
	`, adviceSubscription.ID).Scan(&adviceDeliveries); err != nil {
		return cases, fmt.Errorf("count advice deliveries: %w", err)
	}
	if adviceDeliveries == 0 {
		cases[0].Status = triggerdb.StatusPass
		cases[0].Detail = "advice subscription produced no automation delivery"
	} else {
		cases[0].Detail = fmt.Sprintf("advice deliveries = %d, want 0", adviceDeliveries)
	}

	loopEvent := Event{
		EventKey:    "calendar.event.starting_soon:loop:" + randomSuffix(),
		Type:        EventCalendarStartingSoon,
		WorkspaceID: loopWorkspaceID,
		SourceKind:  "calendar",
		SourceID:    newUUID(),
		ActorKind:   "system",
		ActorID:     "parity-probe",
		SubjectType: "calendar_event",
		SubjectID:   newUUID(),
		Visibility:  "participants",
		OccurredAt:  now,
		Payload:     mustJSON(map[string]any{"participantIds": []string{ownerID}}),
	}
	loopSubscription := Subscription{
		ID:                 newUUID(),
		WorkspaceID:        loopWorkspaceID,
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   ownerID,
		EventType:          EventCalendarStartingSoon,
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionNotifyHuman,
		ActionSpec:         mustJSON(map[string]any{"selector": "participants", "title": "Loop probe"}),
		Enabled:            true,
	}
	loopPublish, err := producer.Publish(ctx, loopEvent, loopSubscription)
	if err != nil {
		return cases, fmt.Errorf("publish loop event: %w", err)
	}
	if len(loopPublish.DeliveryIDs) != 1 {
		return cases, fmt.Errorf("loop delivery count = %d, want 1", len(loopPublish.DeliveryIDs))
	}
	loopCtx, cancelLoop := context.WithCancel(ctx)
	loopWorker := NewWorker(workerConn, "worker-go-loop", WorkerOptions{
		Lease: 30 * time.Second, BatchSize: 4, PollInterval: 10 * time.Millisecond,
	})
	loopDone := make(chan error, 1)
	go func() { loopDone <- loopWorker.Run(loopCtx) }()
	loopErr := waitForDeliveryStatus(
		loopCtx, state.probe, loopPublish.DeliveryIDs[0], "succeeded", 5*time.Second,
	)
	cancelLoop()
	var runErr error
	select {
	case runErr = <-loopDone:
	case <-time.After(2 * time.Second):
		runErr = errors.New("worker loop did not stop after cancellation")
	}
	if loopErr == nil && runErr == nil {
		cases[1].Status = triggerdb.StatusPass
		cases[1].Detail = "continuous worker loop claimed and settled a durable notify_human delivery"
	} else {
		cases[1].Detail = fmt.Sprintf("loop status=%v run=%v", loopErr, runErr)
	}

	parallelSubscription := Subscription{
		ID:                 newUUID(),
		WorkspaceID:        parallelWorkspaceID,
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   ownerID,
		EventType:          EventCalendarStartingSoon,
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionNotifyHuman,
		ActionSpec:         mustJSON(map[string]any{"selector": "participants", "title": "Parallel probe"}),
		Enabled:            true,
	}
	var parallelDeliveryIDs []string
	for index := 0; index < 4; index++ {
		event := Event{
			EventKey:    fmt.Sprintf("calendar.event.starting_soon:parallel:%d:%s", index, randomSuffix()),
			Type:        EventCalendarStartingSoon,
			WorkspaceID: parallelWorkspaceID,
			SourceKind:  "calendar",
			SourceID:    newUUID(),
			ActorKind:   "system",
			ActorID:     "parity-probe",
			SubjectType: "calendar_event",
			SubjectID:   newUUID(),
			Visibility:  "participants",
			OccurredAt:  now,
			Payload:     mustJSON(map[string]any{"participantIds": []string{ownerID}}),
		}
		publish, err := producer.Publish(ctx, event, parallelSubscription)
		if err != nil {
			return cases, fmt.Errorf("publish parallel event %d: %w", index, err)
		}
		parallelDeliveryIDs = append(parallelDeliveryIDs, publish.DeliveryIDs...)
	}
	if len(parallelDeliveryIDs) != 4 {
		return cases, fmt.Errorf("parallel delivery count = %d, want 4", len(parallelDeliveryIDs))
	}
	workerBConn, err := state.connect(ctx, state.adminDSN, state.workerRole, state.workerPassword)
	if err != nil {
		return cases, err
	}
	defer workerBConn.Close(context.Background())
	workerA := NewWorker(workerConn, "worker-go-parallel-a", WorkerOptions{Lease: 30 * time.Second})
	workerB := NewWorker(workerBConn, "worker-go-parallel-b", WorkerOptions{Lease: 30 * time.Second})
	type claimBatch struct {
		worker *Worker
		claims []ClaimedDelivery
		err    error
	}
	claims := make([]claimBatch, 2)
	start := make(chan struct{})
	var wait sync.WaitGroup
	wait.Add(2)
	for index, worker := range []*Worker{workerA, workerB} {
		go func(index int, worker *Worker) {
			defer wait.Done()
			<-start
			batch, claimErr := worker.ClaimBatch(ctx, 2)
			claims[index] = claimBatch{worker: worker, claims: batch, err: claimErr}
		}(index, worker)
	}
	close(start)
	wait.Wait()
	seen := map[string]struct{}{}
	var claimErr error
	for _, batch := range claims {
		if batch.err != nil {
			claimErr = batch.err
			break
		}
		for _, claim := range batch.claims {
			if _, duplicate := seen[claim.ID]; duplicate {
				claimErr = fmt.Errorf("delivery %s was claimed twice", claim.ID)
				break
			}
			seen[claim.ID] = struct{}{}
		}
		if claimErr != nil {
			break
		}
	}
	if claimErr == nil && len(seen) != 4 {
		claimErr = fmt.Errorf("distinct claims = %d, want 4", len(seen))
	}
	if claimErr == nil {
		for _, batch := range claims {
			for index := range batch.claims {
				outcome, executeErr := batch.worker.ExecuteClaimed(ctx, &batch.claims[index])
				if executeErr != nil {
					claimErr = executeErr
					break
				}
				if outcome.Status != "succeeded" {
					claimErr = fmt.Errorf("parallel outcome = %s", outcome.Status)
					break
				}
			}
			if claimErr != nil {
				break
			}
		}
	}
	if claimErr == nil {
		var notifications int
		if err := state.probe.QueryRow(ctx, `
			SELECT COUNT(*)
			FROM human_notifications
			WHERE workspace_id = $1
		`, parallelWorkspaceID).Scan(&notifications); err != nil {
			claimErr = err
		} else if notifications != 4 {
			claimErr = fmt.Errorf("parallel notifications = %d, want 4", notifications)
		}
	}
	if claimErr == nil {
		cases[2].Status = triggerdb.StatusPass
		cases[2].Detail = "two workers made disjoint lease claims and settled four deliveries"
	} else {
		cases[2].Detail = claimErr.Error()
	}

	cancelExecutor := &scriptedExecutor{}
	cancelWorker := NewWorker(workerConn, "worker-go-cancel", WorkerOptions{
		Lease: 30 * time.Second, Executor: cancelExecutor,
	})
	startRunSubscription := Subscription{
		ID:                 newUUID(),
		WorkspaceID:        cancelWorkspaceID,
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   ownerID,
		EventType:          EventWorkspaceTaskCompleted,
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionStartAgentRun,
		ActionSpec: mustJSON(map[string]any{
			"sessionId": newUUID(), "prompt": "cancel must not start this run",
		}),
		Enabled: true,
	}
	taskEvent := Event{
		EventKey:    "workspace_task.completed:cancel:" + randomSuffix(),
		Type:        EventWorkspaceTaskCompleted,
		WorkspaceID: cancelWorkspaceID,
		SourceKind:  "workspace_task",
		SourceID:    newUUID(),
		ActorKind:   "user",
		ActorID:     ownerID,
		SubjectType: "task",
		SubjectID:   newUUID(),
		Visibility:  "workspace",
		OccurredAt:  now,
		Payload:     mustJSON(map[string]any{"completedBy": ownerID}),
	}
	cancelPublish, err := producer.Publish(ctx, taskEvent, startRunSubscription)
	if err != nil {
		return cases, fmt.Errorf("publish cancel event: %w", err)
	}
	if len(cancelPublish.DeliveryIDs) != 1 {
		return cases, fmt.Errorf("cancel delivery count = %d, want 1", len(cancelPublish.DeliveryIDs))
	}
	claimedCancel, err := cancelWorker.ClaimDue(ctx)
	if err != nil || claimedCancel == nil {
		return cases, fmt.Errorf("claim cancel delivery: claim=%v err=%v", claimedCancel, err)
	}
	cancelled, err := cancelWorker.CancelDelivery(ctx, claimedCancel.ID, "manual_cancel")
	if err != nil || !cancelled {
		return cases, fmt.Errorf("cancel leased delivery: changed=%t err=%v", cancelled, err)
	}
	cancelOutcome, err := cancelWorker.ExecuteClaimed(ctx, claimedCancel)
	if err != nil {
		cases[3].Detail = "execute cancelled delivery: " + err.Error()
	} else if cancelOutcome.Status != "cancelled" || cancelExecutor.Calls() != 0 {
		cases[3].Detail = fmt.Sprintf("outcome=%s calls=%d, want cancelled and 0", cancelOutcome.Status, cancelExecutor.Calls())
	} else {
		cases[3].Status = triggerdb.StatusPass
		cases[3].Detail = "leased delivery cancelled before dispatch; action executor was not called"
	}

	disabledSubscription := startRunSubscription
	disabledSubscription.ID = newUUID()
	disabledSubscription.WorkspaceID = disabledWorkspaceID
	disabledEvent := taskEvent
	disabledEvent.EventKey = "workspace_task.completed:disabled:" + randomSuffix()
	disabledEvent.WorkspaceID = disabledWorkspaceID
	disabledEvent.SubjectID = newUUID()
	if _, err := producer.Publish(ctx, disabledEvent, disabledSubscription); err != nil {
		return cases, fmt.Errorf("publish disabled-subscription event: %w", err)
	}
	disabledWorker := NewWorker(workerConn, "worker-go-disabled", WorkerOptions{
		Lease: 30 * time.Second, Executor: cancelExecutor,
	})
	disabledClaim, err := disabledWorker.ClaimDue(ctx)
	if err != nil || disabledClaim == nil {
		return cases, fmt.Errorf("claim disabled delivery: claim=%v err=%v", disabledClaim, err)
	}
	if _, err := app.Exec(ctx, `
		UPDATE trigger_subscriptions
		SET enabled = FALSE, revision = revision + 1, updated_at = NOW()
		WHERE id = $1
	`, disabledSubscription.ID); err != nil {
		return cases, fmt.Errorf("disable subscription: %w", err)
	}
	disabledOutcome, err := disabledWorker.ExecuteClaimed(ctx, disabledClaim)
	if err != nil {
		cases[4].Detail = "execute disabled delivery: " + err.Error()
	} else if disabledOutcome.Status != "cancelled" || cancelExecutor.Calls() != 0 {
		cases[4].Detail = fmt.Sprintf("outcome=%s calls=%d, want cancelled and 0", disabledOutcome.Status, cancelExecutor.Calls())
	} else {
		cases[4].Status = triggerdb.StatusPass
		cases[4].Detail = "disabled subscription cancelled the leased delivery without invoking the action"
	}

	retryExecutor := &scriptedExecutor{script: []scriptedResult{
		{err: errors.New("transient domain error")},
		{outcome: ActionOutcome{Status: ActionSucceeded, ResultRef: "retry-success"}},
	}}
	retrySubscription := startRunSubscription
	retrySubscription.ID = newUUID()
	retrySubscription.WorkspaceID = retryWorkspaceID
	retryEvent := taskEvent
	retryEvent.EventKey = "workspace_task.completed:retry-success:" + randomSuffix()
	retryEvent.WorkspaceID = retryWorkspaceID
	retryEvent.SubjectID = newUUID()
	if _, err := producer.Publish(ctx, retryEvent, retrySubscription); err != nil {
		return cases, fmt.Errorf("publish retry-success event: %w", err)
	}
	retryClock := &manualClock{now: now.Add(time.Second)}
	retryWorker := NewWorker(workerConn, "worker-go-retry-success", WorkerOptions{
		Lease: 30 * time.Second, Now: retryClock.Now, Executor: retryExecutor,
	})
	retryFirst, err := retryWorker.RunOnce(ctx)
	if err != nil {
		return cases, fmt.Errorf("first retry-success attempt: %w", err)
	}
	var retryNext time.Time
	if err := state.probe.QueryRow(ctx, `
		SELECT next_attempt_at FROM trigger_deliveries WHERE id = $1
	`, retryFirst.DeliveryID).Scan(&retryNext); err != nil {
		return cases, fmt.Errorf("read retry-success schedule: %w", err)
	}
	retryClock.Set(retryNext.Add(time.Millisecond))
	retrySecond, err := retryWorker.RunOnce(ctx)
	if err != nil {
		return cases, fmt.Errorf("second retry-success attempt: %w", err)
	}
	if retryFirst.Status == "pending" && retrySecond.Status == "succeeded" &&
		retrySecond.Attempts == 2 && retryExecutor.Calls() == 2 {
		cases[5].Status = triggerdb.StatusPass
		cases[5].Detail = "first action failure scheduled retry; second attempt succeeded with attempts=2"
	} else {
		cases[5].Detail = fmt.Sprintf("first=%s second=%s attempts=%d calls=%d",
			retryFirst.Status, retrySecond.Status, retrySecond.Attempts, retryExecutor.Calls())
	}

	depthExecutor := &scriptedExecutor{}
	depthSubscription := startRunSubscription
	depthSubscription.ID = newUUID()
	depthSubscription.WorkspaceID = depthWorkspaceID
	depthEvent := taskEvent
	depthEvent.EventKey = "workspace_task.completed:depth:" + randomSuffix()
	depthEvent.WorkspaceID = depthWorkspaceID
	depthEvent.SubjectID = newUUID()
	depthEvent.AutomationDepth = 4
	if _, err := producer.Publish(ctx, depthEvent, depthSubscription); err != nil {
		return cases, fmt.Errorf("publish depth event: %w", err)
	}
	depthWorker := NewWorker(workerConn, "worker-go-depth", WorkerOptions{
		Lease: 30 * time.Second, Executor: depthExecutor,
	})
	depthOutcome, err := depthWorker.RunOnce(ctx)
	if err != nil {
		cases[6].Detail = "depth guard run: " + err.Error()
	} else if depthOutcome.Status != "dead_letter" || depthExecutor.Calls() != 0 {
		cases[6].Detail = fmt.Sprintf("status=%s calls=%d, want dead_letter and 0", depthOutcome.Status, depthExecutor.Calls())
	} else {
		cases[6].Status = triggerdb.StatusPass
		cases[6].Detail = "automation depth 4 dead-lettered before the Agent action was dispatched"
	}

	replaySubscription := loopSubscription
	replaySubscription.ID = newUUID()
	replaySubscription.WorkspaceID = replayWorkspaceID
	replayEvent := loopEvent
	replayEvent.EventKey = "calendar.event.starting_soon:replay:" + randomSuffix()
	replayEvent.WorkspaceID = replayWorkspaceID
	replayEvent.SubjectID = newUUID()
	replayPublish, err := producer.Publish(ctx, replayEvent, replaySubscription)
	if err != nil {
		return cases, fmt.Errorf("publish replay event: %w", err)
	}
	if _, err := producer.Publish(ctx, replayEvent, replaySubscription); err != nil {
		return cases, fmt.Errorf("republish replay event: %w", err)
	}
	replayWorker := NewWorker(workerConn, "worker-go-replay", WorkerOptions{Lease: 30 * time.Second})
	replayOutcome, err := replayWorker.RunOnce(ctx)
	if err != nil {
		cases[7].Detail = "replay worker run: " + err.Error()
	} else {
		secondReplay, secondErr := replayWorker.RunOnce(ctx)
		if secondErr != nil {
			cases[7].Detail = "second replay worker run: " + secondErr.Error()
		} else {
			var notifications int
			if err := state.probe.QueryRow(ctx, `
				SELECT COUNT(*) FROM human_notifications WHERE delivery_id = $1
			`, replayPublish.DeliveryIDs[0]).Scan(&notifications); err != nil {
				cases[7].Detail = "count replay notifications: " + err.Error()
			} else if replayOutcome.Status == "succeeded" &&
				secondReplay.Status == "empty" && notifications == 1 {
				cases[7].Status = triggerdb.StatusPass
				cases[7].Detail = "event_key replay reused one delivery and one durable notification"
			} else {
				cases[7].Detail = fmt.Sprintf("first=%s second=%s notifications=%d",
					replayOutcome.Status, secondReplay.Status, notifications)
			}
		}
	}
	return cases, nil
}

func waitForDeliveryStatus(
	ctx context.Context,
	conn *pgx.Conn,
	deliveryID string,
	want string,
	timeout time.Duration,
) error {
	deadline := time.Now().Add(timeout)
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	var lastStatus string
	var lastErr error
	for {
		if err := conn.QueryRow(ctx, `
			SELECT status FROM trigger_deliveries WHERE id = $1
		`, deliveryID).Scan(&lastStatus); err == nil && lastStatus == want {
			return nil
		} else if err != nil {
			lastErr = err
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("delivery %s did not reach %s (last=%q err=%v)",
				deliveryID, want, lastStatus, lastErr)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}
