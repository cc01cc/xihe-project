package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ApprovalHistory;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRunHistory;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class ChatRunRecoveryService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunRecoveryService.class);
    private static final List<String> LIVE_APPROVAL_STATES = List.of("pending", "dispatching", "dispatch_unknown");
    private final ChatRunRepository chatRunRepository;
    private final ChatApprovalRepository approvalRepository;
    private final UserQuestionRepository questionRepository;
    private final ChatActiveRunRegistry activeRunRegistry;
    private final ChatRunTerminalService terminalService;
    private final ChatRunHistoryWriter historyWriter;
    private final ApprovalHistoryWriter approvalHistoryWriter;
    private final RunCheckpointService runCheckpointService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RunWakeupService runWakeupService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SpawnChildJoinProjection spawnChildJoins;
    public ChatRunRecoveryService(ChatRunRepository chatRunRepository,
                                  ChatApprovalRepository approvalRepository,
                                  UserQuestionRepository questionRepository,
                                  ChatActiveRunRegistry activeRunRegistry,
                                  ChatRunTerminalService terminalService,
                                  ChatRunHistoryWriter historyWriter,
                                  ApprovalHistoryWriter approvalHistoryWriter,
                                  RunCheckpointService runCheckpointService) {
        this.chatRunRepository = chatRunRepository;
        this.approvalRepository = approvalRepository;
        this.questionRepository = questionRepository;
        this.activeRunRegistry = activeRunRegistry;
        this.terminalService = terminalService;
        this.historyWriter = historyWriter;
        this.approvalHistoryWriter = approvalHistoryWriter;
        this.runCheckpointService = runCheckpointService;
    }
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        int cancelled = reconcileCancellingRuns();
        int rearmed = reconcileSuspendedParents();
        List<ChatRun> recoverable = chatRunRepository.findRecoverableRuns(ChatRunRepository.ACTIVE_LEASE_STATUSES)
                .stream()
                .filter(run -> !RunWakeupService.AWAITING_CHILD_STATUS.equals(run.getStatus()))
                .filter(run -> !isRearmableSpawnJoin(run))
                .toList();
        if (recoverable.isEmpty()) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_recovery_completed recovered=0 ambiguous=0 "
                    + "cancelled={} spawnRearmed={}", cancelled, rearmed);
            return;
        }
        int restored = 0;
        int ambiguous = 0;
        int replayable = 0;
        for (ChatRun run : recoverable) {
            try {
                if (hasReplayableParkedAnswer(run)) {
                    replayable++;
                    logger.info("[LIFECYCLE] service=cp event=chat_run_recovery_skipped runId={} sessionId={} status={} reason=replayable_parked_answer",
                            run.getId(), run.getSessionId(), run.getStatus());
                } else if (hasLiveApproval(run)) {
                    String fromStatus = run.getStatus();
                    run.setStatus("awaiting_approval");
                    chatRunRepository.save(run);
                    historyWriter.append(ChatRunHistory.EVENT_RESTORE,
                            ChatRunHistory.SOURCE_RECOVERY, "system",
                            run.getId(), UUID.fromString(run.getSessionId()), fromStatus,
                            "awaiting_approval", null, null, null);
                    settleDispatchingApprovals(run);
                    activeRunRegistry.restore(run.getSessionId(), run.getId().toString());
                    restored++;
                    logger.info("[LIFECYCLE] service=cp event=chat_run_recovered runId={} sessionId={} status=awaiting_approval reason=live_approval",
                            run.getId(), run.getSessionId());
                } else if (hasLiveQuestion(run)) {
                    String fromStatus = run.getStatus();
                    run.setStatus("running");
                    chatRunRepository.save(run);
                    historyWriter.append(ChatRunHistory.EVENT_RESTORE,
                            ChatRunHistory.SOURCE_RECOVERY, "system",
                            run.getId(), UUID.fromString(run.getSessionId()), fromStatus,
                            "running", null, null, null);
                    activeRunRegistry.restore(run.getSessionId(), run.getId().toString());
                    restored++;
                    logger.info("[LIFECYCLE] service=cp event=chat_run_recovered runId={} sessionId={} status=running reason=live_pending_question",
                            run.getId(), run.getSessionId());
                } else {
                    ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                            new ChatRunTerminalService.TerminalRequest(run.getId().toString(),
                                    List.of(run.getStatus()), "ambiguous", "ambiguous", "CP_RESTARTED",
                                    "Control plane restarted while the chat run was active",
                                    run.getTokenCount(), run.getAssistantChars(),
                                    ChatRunTerminalService.TerminalSource.RECONCILIATION, null, null));
                    if (result.committed()) {
                        ambiguous++;
                        logger.info("[LIFECYCLE] service=cp event=chat_run_recovered runId={} sessionId={} status=ambiguous errorCode=CP_RESTARTED",
                                run.getId(), run.getSessionId());
                    }
                }
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_recovery_failed runId={} sessionId={}",
                        run.getId(), run.getSessionId(), e);
            }
        }
        logger.info("[LIFECYCLE] service=cp event=chat_run_recovery_completed recovered={} ambiguous={} cancelled={} replayable={}",
                restored, ambiguous, cancelled, replayable);
    }
    private int reconcileSuspendedParents() {
        int rearmed = 0;
        if (runWakeupService == null) {
            return 0;
        }
        for (ChatRun parent : chatRunRepository.findByStatus(RunWakeupService.AWAITING_CHILD_STATUS)) {
            try {
                RunWakeupService.WakeOutcome outcome = runWakeupService.reconcileAfterRestart(parent);
                switch (outcome) {
                    case WOKEN -> {
                        rearmed++;
                        logger.info("[LIFECYCLE] service=cp event=chat_run_recovered runId={} sessionId={} "
                                        + "status=queued reason=spawn_child_terminal_before_restart",
                                parent.getId(), parent.getSessionId());
                    }
                    case STILL_WAITING -> logger.info(
                            "[LIFECYCLE] service=cp event=chat_run_recovery_skipped runId={} sessionId={} "
                                    + "status=awaiting_child reason=spawn_child_still_running",
                            parent.getId(), parent.getSessionId());
                    case NO_WAKEUP -> logger.warn(
                            "[LIFECYCLE] service=cp event=chat_run_recovery_awaiting_child_unlinked runId={} "
                                    + "sessionId={} awaitingChildRunId={}",
                            parent.getId(), parent.getSessionId(), parent.getAwaitingChildRunId());
                }
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_recovery_failed runId={} sessionId={} "
                                + "status=awaiting_child",
                        parent.getId(), parent.getSessionId(), e);
            }
        }
        return rearmed;
    }
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void captureRecoveredRuns() {
        try {
            int captured = runCheckpointService.captureTerminalRuns();
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_recovery_capture_completed runsCaptured={}",
                    captured);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_recovery_capture_failed", e);
        }
    }
    private int reconcileCancellingRuns() {
        int cancelled = 0;
        for (ChatRun run : chatRunRepository.findByStatus("cancelling")) {
            try {
                ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                        new ChatRunTerminalService.TerminalRequest(run.getId().toString(),
                                List.of("cancelling"), "cancelled", "cancelled", null, null,
                                run.getTokenCount(), run.getAssistantChars(),
                                ChatRunTerminalService.TerminalSource.CANCELLATION, null, null));
                if (result.committed()) {
                    cancelled++;
                    logger.info("[LIFECYCLE] service=cp event=chat_run_recovered runId={} sessionId={} status=cancelled reason=restart_during_cancel",
                            run.getId(), run.getSessionId());
                }
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_recovery_failed runId={} sessionId={} status=cancelling",
                        run.getId(), run.getSessionId(), e);
            }
        }
        return cancelled;
    }
    private boolean hasLiveApproval(ChatRun run) {
        List<ChatApproval> approvals = approvalRepository.findByRunIdAndStateIn(
                run.getId().toString(), LIVE_APPROVAL_STATES);
        Instant now = Instant.now();
        return approvals.stream().anyMatch(approval -> approval.getExpiresAt().isAfter(now));
    }
    private boolean hasLiveQuestion(ChatRun run) {
        List<UserQuestion> pending = questionRepository.findByRunIdAndStateIn(
                run.getId(), List.of(UserQuestion.STATE_PENDING));
        Instant now = Instant.now();
        return pending.stream().anyMatch(question -> question.getExpiresAt() == null
                || question.getExpiresAt().isAfter(now));
    }
    private boolean hasReplayableParkedAnswer(ChatRun run) {
        return "queued".equals(run.getStatus())
                && questionRepository.existsByRunIdAndState(run.getId(), UserQuestion.STATE_ANSWERED);
    }
    private boolean isRearmableSpawnJoin(ChatRun run) {
        return "queued".equals(run.getStatus())
                && spawnChildJoins != null
                && spawnChildJoins.hasProjection(run.getId());
    }
    private void settleDispatchingApprovals(ChatRun run) {
        Instant now = Instant.now();
        for (ChatApproval approval : approvalRepository.findByRunIdAndStateIn(
                run.getId().toString(), List.of("dispatching"))) {
            int marked = approvalRepository.markDispatchUnknown(approval.getRequestId(), "CP_RESTARTED", now);
            if (marked == 0) {
                logger.warn("[LIFECYCLE] service=cp event=chat_approval_dispatch_unknown_skipped requestId={} state was no longer dispatching",
                        approval.getRequestId());
                continue;
            }
            approvalHistoryWriter.append(approval.getRequestId(),
                    UUID.fromString(approval.getRunId()), UUID.fromString(approval.getSessionId()),
                    ApprovalHistory.EVENT_DISPATCH_UNKNOWN, "dispatching", "dispatch_unknown",
                    approval.getApproved(), approval.getDecisionKind(), "system", "CP_RESTARTED");
            logger.info("[LIFECYCLE] service=cp event=chat_approval_dispatch_unknown requestId={} runId={} reason=cp_restart",
                    approval.getRequestId(), approval.getRunId());
        }
    }
}
