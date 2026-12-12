package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.operation.JobScopeClosureService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Extracted helpers. */
final class ChatRunTerminalServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunTerminalService.class);
    private final ChatRunTerminalService owner;
    private final JobScopeClosureService jobScopeClosureService;
    private final RunCheckpointService checkpoints;
    private final InboxRepository inboxes;
    private final SseEmitterManager sseEmitters;
    private final ChatRunTransportService transportAttempts;
    private final com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor;

    ChatRunTerminalServiceSupport(ChatRunTerminalService owner, JobScopeClosureService jobScopeClosureService,
                                  RunCheckpointService checkpoints, InboxRepository inboxes,
                                  SseEmitterManager sseEmitters, ChatRunTransportService transportAttempts,
                                  com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor) {
        this.owner = owner;
        this.jobScopeClosureService = jobScopeClosureService;
        this.checkpoints = checkpoints;
        this.inboxes = inboxes;
        this.sseEmitters = sseEmitters;
        this.transportAttempts = transportAttempts;
        this.governor = governor;
    }
    void releaseGovernorSlotsOnCommit(String runId) {
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    governor.releaseRun(runId);
                }
            });
        } catch (RuntimeException error) {
            ChatRunTerminalService.logger.warn("[LIFECYCLE] service=cp event=governor_slot_release_registration_failed runId={} error={}",
                    runId, error.getMessage());
        }
    }
    void upsertChildTerminalInbox(UUID parentSessionId, UUID childSessionId, UUID childRunId,
                                          String state) {
        String payload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"" + state + "\"}";
        inboxes.upsertChildTerminal(UUID.randomUUID(), parentSessionId, childRunId, payload);
        ChatRunTerminalService.logger.debug("[LIFECYCLE] service=cp event=derived_inbox_upserted runId={} parentSessionId={} state={}",
                childRunId, parentSessionId, state);
    }
    static String inboxState(ChatRunTerminalService.TerminalRequest request) {
        if (request.terminalOutcome() != null) {
            return request.terminalOutcome();
        }
        return switch (request.status()) {
            case "succeeded" -> "success";
            case "partial" -> "partial";
            case "failed" -> "error";
            case "cancelled" -> "cancelled";
            case "ambiguous" -> "ambiguous";
            default -> throw new IllegalArgumentException(
                    "Unsupported terminal status for Inbox payload: " + request.status());
        };
    }
    void publishDerivedStateAfterCommit(UUID parentSessionId, UUID childSessionId, UUID childRunId,
                                                String state, Instant terminalAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Map<String, String> payload = new LinkedHashMap<>();
                payload.put("sessionId", childSessionId.toString());
                payload.put("runId", childRunId.toString());
                payload.put("state", state);
                payload.put("at", terminalAt.toString());
                try {
                    boolean delivered = sseEmitters.send(parentSessionId.toString(),
                            EventKeys.DERIVED_STATE_CHANGED.key(), payload);
                    ChatRunTerminalService.logger.info("[LIFECYCLE] service=cp event=derived_state_terminal_hint parentSessionId={} "
                                    + "childRunId={} delivered={}", parentSessionId, childRunId, delivered);
                } catch (RuntimeException error) {
                    ChatRunTerminalService.logger.warn("[LIFECYCLE] service=cp event=derived_state_sse_failed runId={} parentSessionId={}",
                            childRunId, parentSessionId, error);
                }
            }
        });
    }
    void requestCheckpointAfterCommit(String runId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    checkpoints.requestCapture(runId);
                } catch (RuntimeException error) {
                    ChatRunTerminalService.logger.warn("[LIFECYCLE] service=cp event=terminal_checkpoint_trigger_failed runId={} error={}",
                            runId, error.getMessage(), error);
                }
            }
        });
    }
    void requestRunScopeClosureAfterCommit(String runId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    jobScopeClosureService.closeRunScope(runId);
                } catch (RuntimeException error) {
                    ChatRunTerminalService.logger.warn("[LIFECYCLE] service=cp event=job_scope_run_close_failed runId={} error={}",
                            runId, error.getMessage(), error);
                }
            }
        });
    }
    void reconcileTransportAttemptsAfterCommit(String runId, Instant terminalAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    int reconciled = transportAttempts.reconcileRunAfterTerminal(runId, terminalAt);
                    if (reconciled > 0) {
                        ChatRunTerminalService.logger.info("[LIFECYCLE] service=cp event=transport_attempts_partial_after_terminal "
                                        + "runId={} count={}",
                                runId, reconciled);
                    }
                } catch (RuntimeException error) {
                    ChatRunTerminalService.logger.warn("[LIFECYCLE] service=cp event=transport_attempts_after_commit_reconcile_failed "
                                    + "runId={} failureType={}",
                            runId, error.getClass().getName());
                }
            }
        });
    }
    CpApiException terminalInvariant(String detail, UUID runId) {
        ChatRunTerminalService.logger.error("[LIFECYCLE] service=cp event=terminal_invariant_failed runId={} detail={}", runId, detail);
        return new CpApiException(HttpStatus.CONFLICT, "RUN_TERMINAL_INVARIANT_VIOLATION", detail);
    }
    static UUID parseWaiting(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
