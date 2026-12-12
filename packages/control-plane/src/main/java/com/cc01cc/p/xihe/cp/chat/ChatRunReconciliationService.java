package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.status.RequestQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
public class ChatRunReconciliationService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunReconciliationService.class);
    private static final List<String> RECONCILE_STATUSES = List.of(
            "cancelling", "accepted", "queued", "running", "streaming", "awaiting_approval",
            "dispatching");
    private final ChatRunRepository chatRunRepository;
    private final ChatActiveRunRegistry activeRunRegistry;
    private final ChatRunTerminalService terminalService;
    private final ChatRunTransportService transportAttempts;
    private final Duration grace;
    public ChatRunReconciliationService(
            ChatRunRepository chatRunRepository,
            ChatActiveRunRegistry activeRunRegistry,
            ChatRunTerminalService terminalService,
            ChatRunTransportService transportAttempts,
            @Value("${cp.chat.reconcile-grace-seconds:600}") long graceSeconds) {
        this.chatRunRepository = chatRunRepository;
        this.activeRunRegistry = activeRunRegistry;
        this.terminalService = terminalService;
        this.transportAttempts = transportAttempts;
        this.grace = Duration.ofSeconds(graceSeconds);
    }
    @Scheduled(fixedDelayString = "${cp.chat.reconcile-interval-ms:300000}",
            initialDelayString = "${cp.chat.reconcile-initial-delay-ms:120000}")
    public void reconcileStaleRuns() {
        try {
            int reconciledAttempts = transportAttempts.reconcileOrphanedTerminalAttempts();
            if (reconciledAttempts > 0) {
                logger.info("[LIFECYCLE] service=cp event=terminal_transport_attempts_reconciled count={}",
                        reconciledAttempts);
            }
        } catch (RuntimeException error) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_transport_attempt_reconcile_failed failureType={}",
                    error.getClass().getName());
        }
        Instant now = Instant.now();
        Instant cutoff = now.minus(grace);
        List<ChatRun> stale = chatRunRepository.findStaleActiveRuns(RECONCILE_STATUSES, cutoff, cutoff);
        if (stale.isEmpty()) {
            return;
        }
        int cancelled = 0;
        int ambiguous = 0;
        int skippedActive = 0;
        Instant queueCutoff = now.minus(Duration.ofSeconds(RequestQueue.TTL_SECONDS));
        for (ChatRun run : stale) {
            String runId = run.getId().toString();
            if (activeRunRegistry.isRunActiveLocally(runId)) {
                if (!activeRunRegistry.isHandedOffBefore(runId, queueCutoff)) {
                    skippedActive++;
                    logger.info("[LIFECYCLE] service=cp event=chat_run_reconcile_skipped runId={} sessionId={} status={} reason=locally_registered",
                            runId, run.getSessionId(), run.getStatus());
                    continue;
                }
                rejectExpiredQueueEntry(run, queueCutoff);
                continue;
            }
            try {
                boolean userCancelled = "cancelling".equals(run.getStatus());
                String target = userCancelled ? "cancelled" : "ambiguous";
                ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                        new ChatRunTerminalService.TerminalRequest(runId, List.of(run.getStatus()), target,
                                target, userCancelled ? null : "CP_RECONCILED",
                                userCancelled ? null : "Control plane reconciled a stale run without an active lease",
                                run.getTokenCount(), run.getAssistantChars(),
                                userCancelled ? ChatRunTerminalService.TerminalSource.CANCELLATION
                                        : ChatRunTerminalService.TerminalSource.RECONCILIATION,
                                null, null));
                if (result.committed() && userCancelled) {
                    cancelled++;
                } else if (result.committed()) {
                    ambiguous++;
                }
                logger.info("[LIFECYCLE] service=cp event=chat_run_reconciled runId={} sessionId={} status={} staleSince={}",
                        runId, run.getSessionId(), result.currentStatus(), run.getCreatedAt());
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_reconcile_failed runId={} sessionId={}",
                        runId, run.getSessionId(), e);
            }
        }
        logger.info("[LIFECYCLE] service=cp event=chat_run_reconcile_completed cancelled={} ambiguous={} skipped_active={}",
                cancelled, ambiguous, skippedActive);
    }
    private void rejectExpiredQueueEntry(ChatRun run, Instant queueCutoff) {
        String runId = run.getId().toString();
        try {
            ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                    new ChatRunTerminalService.TerminalRequest(runId, List.of("queued"), "ambiguous",
                            "ambiguous", "QUEUE_EXPIRED",
                            "The queued chat request expired before the agent recovered",
                            run.getTokenCount(), run.getAssistantChars(),
                            ChatRunTerminalService.TerminalSource.RECONCILIATION, null, null));
            if (result.committed()) {
                logger.info("[LIFECYCLE] service=cp event=chat_run_queue_expired runId={} sessionId={} status={} parkedSince=before={}",
                        runId, run.getSessionId(), result.currentStatus(), queueCutoff);
            }
        } catch (Exception e) {
            logger.error("[LIFECYCLE] service=cp event=chat_run_queue_expire_failed runId={} sessionId={}",
                    runId, run.getSessionId(), e);
        }
    }
}
