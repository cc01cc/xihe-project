package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.Instant;

@Service
public class ChatRunDispatchDrainService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunDispatchDrainService.class);
    private static final Duration RESUME_RETRY_DELAY = Duration.ofSeconds(60);
    private final SessionRunConcurrencyGate gate;
    private final RunDispatchQueue queue;
    private final ChatRunDispatchQueueService dispatchQueueService;
    private final ApprovalService approvalService;
    private final TaskScheduler taskScheduler;
    private final SpawnJoinDispatcher spawnJoinDispatcher;
    public ChatRunDispatchDrainService(SessionRunConcurrencyGate gate,
                                       RunDispatchQueue queue,
                                       ChatRunDispatchQueueService dispatchQueueService,
                                       ApprovalService approvalService,
                                       TaskScheduler taskScheduler,
                                       SpawnJoinDispatcher spawnJoinDispatcher) {
        this.gate = gate;
        this.queue = queue;
        this.dispatchQueueService = dispatchQueueService;
        this.approvalService = approvalService;
        this.taskScheduler = taskScheduler;
        this.spawnJoinDispatcher = spawnJoinDispatcher;
    }
    @EventListener
    public void onRunTerminalized(ChatRunTerminalizedEvent event) {
        drain(event.sessionId());
    }
    void drain(String sessionId) {
        while (gate.executingCount(sessionId) < gate.maxConcurrentRuns()) {
            RunDispatchQueue.Entry entry = queue.pollFirst(sessionId);
            if (entry == null) {
                return;
            }
            try {
                resume(entry);
            } catch (RuntimeException resumeFailed) {
                queue.reparkFirst(entry);
                logger.warn("[LIFECYCLE] service=cp event=chat_run_queue_resume_failed sessionId={} "
                                + "runId={} failureType={} requeued=true",
                        sessionId, entry.runId(), resumeFailed.getClass().getSimpleName());
                scheduleResumeRetry(sessionId);
                return;
            }
        }
    }
    private void scheduleResumeRetry(String sessionId) {
        try {
            taskScheduler.schedule(() -> {
                try {
                    drain(sessionId);
                } catch (RuntimeException retryFailed) {
                    logger.warn("[LIFECYCLE] service=cp event=chat_run_queue_retry_failed sessionId={} failureType={}",
                            sessionId, retryFailed.getClass().getSimpleName());
                }
            }, Instant.now().plus(RESUME_RETRY_DELAY));
        } catch (RuntimeException scheduleFailed) {
            logger.warn("[LIFECYCLE] service=cp event=chat_run_queue_retry_schedule_failed sessionId={} failureType={}",
                    sessionId, scheduleFailed.getClass().getSimpleName());
        }
    }
    private void resume(RunDispatchQueue.Entry entry) {
        switch (entry.payload()) {
            case RunDispatchQueue.QuestionResume payload ->
                    dispatchQueueService.resumeQuestionNow(payload);
            case RunDispatchQueue.ApprovalResume payload ->
                    approvalService.replayQueuedDecision(payload.requestId(), payload.userId(),
                            payload.workspaceId(), payload.decision());
            case RunDispatchQueue.SpawnJoinResume payload -> dispatchSpawnJoin(payload);
            default -> logger.warn("[LIFECYCLE] service=cp event=chat_run_queue_unknown_payload "
                    + "runId={} payloadType={}", entry.runId(), entry.payload().getClass().getSimpleName());
        }
    }
    private void dispatchSpawnJoin(RunDispatchQueue.SpawnJoinResume payload) {
        SpawnJoinDispatcher.Outcome outcome = spawnJoinDispatcher.dispatch(payload);
        if (outcome.dispatched()) {
            return;
        }
        if (retryableSpawnJoinRefusal(outcome.reason())) {
            throw new IllegalStateException("spawn_join_dispatch_refused:" + outcome.reason());
        }
        logger.error("[LIFECYCLE] service=cp event=chat_run_spawn_join_dispatch_refused "
                        + "sessionId={} runId={} reason={}",
                payload.sessionId(), payload.runId(), outcome.reason());
    }
    private static boolean retryableSpawnJoinRefusal(String reason) {
        return reason.startsWith("checkpoint_unavailable")
                || reason.startsWith("checkpoint_missing")
                || reason.startsWith("checkpoint_stale")
                || reason.startsWith("lease_not_acquired")
                || reason.startsWith("status_not_dispatchable:awaiting_child")
                || reason.startsWith("handoff_failed");
    }
}
