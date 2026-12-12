package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.entity.ApprovalHistory;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Decision execution: claim, propagate, relay to the agent, and settle terminal state. */
final class ApprovalDecisionService {
    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private static final List<String> TERMINAL_EXPIRABLE_STATES = List.of("pending", "dispatch_unknown");
    private static final int MAX_PROPAGATION_PER_DECISION = 20;
    private static final int RESPOND_MAX_ATTEMPTS = 3;
    private static final long RESPOND_BACKOFF_BASE_MILLIS = 500L;
    private static final Duration LEASE_TTL = Duration.ofMinutes(10);
    private final ChatApprovalRepository approvalRepository;
    private final ChatRunRepository chatRunRepository;
    private final ApprovalAgentClient agentClient;
    private final ApprovalGrantWriter grantWriter;
    private final AuditLogger audit;
    private final PolicyRevision policyRevision;
    private final SseEmitterManager sseManager;
    private final ChatRunDispatchQueueService dispatchQueueService;
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity;
    private final Executor respondExecutor;
    private final ApprovalQueryService query;
    private final ApprovalGateService gate;
    private final ApprovalHistoryRecorder history;

    ApprovalDecisionService(ChatApprovalRepository approvalRepository, ChatRunRepository chatRunRepository,
                           ApprovalAgentClient agentClient, ApprovalGrantWriter grantWriter,
                           AuditLogger audit, PolicyRevision policyRevision, SseEmitterManager sseManager,
                           ChatRunDispatchQueueService dispatchQueueService,
                           com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity,
                           Executor respondExecutor, ApprovalQueryService query,
                           ApprovalGateService gate, ApprovalHistoryRecorder history) {
        this.approvalRepository = approvalRepository;
        this.chatRunRepository = chatRunRepository;
        this.agentClient = agentClient;
        this.grantWriter = grantWriter;
        this.audit = audit;
        this.policyRevision = policyRevision;
        this.sseManager = sseManager;
        this.dispatchQueueService = dispatchQueueService;
        this.identity = identity;
        this.respondExecutor = respondExecutor;
        this.query = query;
        this.gate = gate;
        this.history = history;
    }

    Map<String, Object> decide(String requestId, String userId, String workspaceId,
                               ApprovalDecision decision) {
        if (decision == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision is required");
        }
        ChatApproval approval = approvalRepository.findById(parseRequestId(requestId))
                .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND", "Approval request not found"));
        boolean approved = decision.kind().isApproved();
        Instant now = Instant.now();
        if (approval.getExpiresAt().isBefore(now) && !gate.isTerminal(approval.getState())) {
            int marked = approvalRepository.markExpired(approval.getRequestId(), now);
            if (marked == 0) {
                throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                        "Approval decision is already being dispatched");
            }
            history.appendQuietly(approval, ApprovalHistory.EVENT_EXPIRED,
                    approval.getState(), "expired", null, null, "system", null);
            returnRunFromAwaitingApproval(approval.getRunId());
            throw new CpApiException(HttpStatus.GONE, "APPROVAL_EXPIRED", "Approval request expired");
        }
        if (gate.isTerminal(approval.getState())) {
            return idempotentTerminal(approval, decision, approved);
        }
        if (!"pending".equals(approval.getState()) && !"dispatch_unknown".equals(approval.getState())) {
            throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                    "Approval decision is already being dispatched");
        }
        ApprovalGrantWriter.RulePlan plan = decision.kind().grantsRule()
                ? grantWriter.prepare(decision, approval.getTool(), userId, workspaceId)
                : null;
        String modeAtGrant = query.effectiveModeAtGrant(approval);
        long policyRevisionAtGrant = policyRevision.current();
        Integer sandboxGeneration = query.sandboxGeneration(workspaceId);
        String reuseScope = reuseScopeOf(decision);
        int claimed = approvalRepository.markDispatching(
                approval.getRequestId(), approved, modeAtGrant, reuseScope,
                policyRevisionAtGrant, sandboxGeneration, now);
        if (claimed == 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                    "Approval decision is already being dispatched");
        }
        approval.setModeAtGrant(modeAtGrant);
        approval.setReuseScope(reuseScope);
        approval.setPolicyRevision(policyRevisionAtGrant);
        approval.setSandboxGeneration(sandboxGeneration);
        history.appendQuietly(approval, ApprovalHistory.EVENT_DISPATCHING,
                approval.getState(), "dispatching", null, null, "user", null);
        return decideAfterClaim(requestId, userId, workspaceId, decision, approval, plan,
                modeAtGrant);
    }

    Map<String, Object> replayQueuedDecision(String requestId, String userId, String workspaceId,
                                             ApprovalDecision decision) {
        ChatApproval approval = approvalRepository.findById(parseRequestId(requestId))
                .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId()))
                .orElse(null);
        if (approval == null || !"dispatching".equals(approval.getState())) {
            logger.info("[LIFECYCLE] service=cp event=chat_approval_replay_skipped requestId={} state={}",
                    requestId, approval == null ? "gone" : approval.getState());
            return Map.of("status", "skipped", "requestId", requestId);
        }
        try {
            resumeParkedRun(approval.getRunId());
            ApprovalGrantWriter.RulePlan plan = decision.kind().grantsRule()
                    ? grantWriter.prepare(decision, approval.getTool(), userId, workspaceId)
                    : null;
            return decideAfterClaim(requestId, userId, workspaceId, decision, approval, plan,
                    approval.getModeAtGrant());
        } catch (CpApiException e) {
            approvalRepository.markDispatchUnknown(approval.getRequestId(), e.getCode(), Instant.now());
            history.appendQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", e.getCode());
            throw e;
        }
    }

    int expirePendingForTerminalRun(String runId, String terminalStatus) {
        if (runId == null || runId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        int expired = 0;
        for (ChatApproval approval : approvalRepository.findByRunIdAndStateIn(
                runId, TERMINAL_EXPIRABLE_STATES)) {
            int changed = approvalRepository.expireUnresolvedForRunTerminal(approval.getRequestId(), now);
            if (changed != 1) {
                continue;
            }
            history.append(approval, ApprovalHistory.EVENT_EXPIRED, approval.getState(), "expired",
                    null, null, "system",
                    "{\"reason\":\"chat_run_terminal\",\"terminalStatus\":\"" + terminalStatus + "\"}");
            expired++;
        }
        if (expired > 0) {
            logger.info("[LIFECYCLE] service=cp event=run_pending_approvals_expired runId={} terminalStatus={} count={}",
                    runId, terminalStatus, expired);
        }
        return expired;
    }

    private Map<String, Object> decideAfterClaim(String requestId, String userId, String workspaceId,
                                                 ApprovalDecision decision, ChatApproval approval,
                                                 ApprovalGrantWriter.RulePlan plan, String modeAtGrant) {
        boolean approved = decision.kind().isApproved();
        if (!dispatchQueueService.claimApproval(approval.getSessionId(), approval.getRunId())) {
            dispatchQueueService.parkApproval(approval, decision, userId);
            logger.info("[LIFECYCLE] service=cp event=chat_approval_queued requestId={} runId={} "
                    + "sessionId={}", requestId, approval.getRunId(), approval.getSessionId());
            return decisionResponse(requestId, "queued", approved,
                    decision.kind().wireName(), 0, null, modeAtGrant);
        }
        try {
            if (plan != null) {
                grantWriter.commit(plan, approval.getSessionId(), userId, workspaceId,
                        new ApprovalGrantWriter.GrantContext(approval.getTool(), approval.getArgumentsHash(),
                                modeAtGrant, approval.getPolicyRevision(), approval.getSandboxGeneration()));
            }
        } catch (CpApiException e) {
            approvalRepository.markDispatchUnknown(approval.getRequestId(), e.getCode(), Instant.now());
            history.appendQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", e.getCode());
            logger.error("[LIFECYCLE] service=cp event=approval_rule_write_denied requestId={} code={}",
                    requestId, e.getCode(), e);
            throw e;
        } catch (RuntimeException e) {
            int unknown = approvalRepository.markDispatchUnknown(approval.getRequestId(),
                    "POLICY_RULE_WRITE_FAILED", Instant.now());
            history.appendQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", "POLICY_RULE_WRITE_FAILED");
            logger.error("[LIFECYCLE] service=cp event=approval_rule_write_failed requestId={} marked={}",
                    requestId, unknown, e);
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "POLICY_RULE_WRITE_FAILED",
                    "Approval grant could not be materialized as a policy rule", e);
        }
        long decideStartedNanos = System.nanoTime();
        int decided = approvalRepository.markDecided(approval.getRequestId(),
                approved ? "approved" : "rejected", decision.kind().wireName(), Instant.now());
        if (decided == 0) {
            logger.error("[LIFECYCLE] service=cp event=chat_approval_decide_transition_lost requestId={} expected dispatching state", requestId);
        }
        long decidedNanos = System.nanoTime();
        logger.info("[LIFECYCLE] service=cp event=approval_decide_marked requestId={} origin={} "
                        + "decision={} marked={} markDecidedMs={}",
                requestId, approval.getOrigin(), decision.kind().wireName(), decided,
                (decidedNanos - decideStartedNanos) / 1_000_000L);
        approval.setState(approved ? "approved" : "rejected");
        approval.setApproved(approved);
        approval.setDecisionKind(decision.kind().wireName());
        approval.setDecidedAt(Instant.now());
        gate.markGateDeduped(approval.getRequestId().toString());
        history.append(approval, ApprovalHistory.EVENT_DECIDED, "dispatching",
                approved ? "approved" : "rejected", approved, decision.kind().wireName(), "user", null);
        returnRunFromAwaitingApproval(approval.getRunId());
        audit.record(approval.getSessionId(), approval.getTool(), "approval_decision",
                decision.kind().wireName() + (decision.feedback() == null ? "" : " feedback=" + safeFeedback(decision.feedback())));
        broadcastResolved(approval, requestId, userId, decision, approved);
        scheduleAgentRespond(approval, approved, decision.kind().wireName(), decision.feedback(), 1);
        int propagated = propagate(approval, decision);
        return decisionResponse(requestId, "accepted", approved, decision.kind().wireName(), propagated,
                plan, modeAtGrant);
    }

    private void resumeParkedRun(String runId) {
        int updated = chatRunRepository.resumeQueuedRun(UUID.fromString(runId),
                identity.instanceId().toString(), Instant.now().plus(LEASE_TTL));
        if (updated == 0) {
            logger.info("[LIFECYCLE] service=cp event=chat_approval_replay_run_not_queued runId={}", runId);
        }
    }

    private void scheduleAgentRespond(ChatApproval approval, boolean approved, String kind,
                                      String feedback, int attempt) {
        String requestId = approval.getRequestId().toString();
        Runnable relay = () -> runRelay(requestId, approval, approved, kind, feedback, attempt);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    relay.run();
                }
            });
        } else {
            relay.run();
        }
    }

    private void runRelay(String requestId, ChatApproval approval, boolean approved, String kind,
                          String feedback, int attempt) {
        try {
            respondExecutor.execute(() -> relayDecision(requestId, approval, approved, kind, feedback, attempt));
        } catch (RuntimeException rejected) {
            logger.error("[LIFECYCLE] service=cp event=approval_respond_not_scheduled requestId={} "
                            + "failureType={} decisionDurable=true",
                    requestId, rejected.getClass().getSimpleName());
            audit.record(approval.getSessionId(), approval.getTool(), "approval_respond_failed",
                    "code=EXECUTOR_REJECTED attempts=0");
        }
    }

    void relayDecision(String requestId, ChatApproval approval, boolean approved, String kind,
                       String feedback, int attempt) {
        int current = attempt;
        while (current <= RESPOND_MAX_ATTEMPTS) {
            long started = System.nanoTime();
            try {
                agentClient.respond(requestId, approved, kind, feedback);
                logger.info("[LIFECYCLE] service=cp event=approval_respond_done requestId={} attempt={} elapsedMs={}",
                        requestId, current, (System.nanoTime() - started) / 1_000_000L);
                return;
            } catch (RuntimeException e) {
                String code = e instanceof CpApiException cp ? cp.getCode() : "AGENT_UNAVAILABLE";
                if (current == RESPOND_MAX_ATTEMPTS) {
                    recordRelayFailure(requestId, approval, code, current);
                    return;
                }
                if (!retryableRelayCode(code)) {
                    logger.info("[LIFECYCLE] service=cp event=approval_respond_terminal requestId={} "
                                    + "attempt={} code={} decisionDurable=true",
                            requestId, current, code);
                    return;
                }
                long delay = RESPOND_BACKOFF_BASE_MILLIS * (1L << (current - 1));
                logger.warn("[LIFECYCLE] service=cp event=approval_respond_retry requestId={} attempt={} "
                                + "code={} retryInMs={}",
                        requestId, current, code, delay);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    recordRelayFailure(requestId, approval, code, current);
                    return;
                }
                current++;
            }
        }
    }

    private void recordRelayFailure(String requestId, ChatApproval approval, String code, int attempts) {
        logger.error("[LIFECYCLE] service=cp event=approval_respond_failed requestId={} origin={} code={} "
                        + "attempts={} decisionDurable=true",
                requestId, approval.getOrigin(), code, attempts);
        audit.record(approval.getSessionId(), approval.getTool(), "approval_respond_failed",
                "code=" + code + " attempts=" + attempts);
    }

    private static boolean retryableRelayCode(String code) {
        return "AGENT_UNAVAILABLE".equals(code) || "AGENT_APPROVAL_FAILED".equals(code);
    }

    private void broadcastResolved(ChatApproval approval, String requestId, String userId,
                                   ApprovalDecision decision, boolean approved) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("approvalId", requestId);
            payload.put("approved", approved);
            payload.put("decision", decision.kind().wireName());
            payload.put("decidedBy", userId);
            payload.put("decidedAt", Instant.now().toString());
            boolean delivered = sseManager.send(
                    approval.getSessionId(), EventKeys.APPROVAL_DECIDED.key(), payload);
            if (!delivered) {
                logger.debug("[LIFECYCLE] service=cp event=approval_delivery_failed requestId={}",
                        requestId);
            }
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_broadcast_failed requestId={} code={}",
                    requestId, e.getClass().getSimpleName());
        }
    }

    private void returnRunFromAwaitingApproval(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        int updated = chatRunRepository.transition(UUID.fromString(runId),
                List.of("awaiting_approval"), "running", null, null, null, 0, 0);
        logger.info("[LIFECYCLE] service=cp event=chat_approval_run_returned runId={} updated={}",
                runId, updated);
    }

    private Map<String, Object> idempotentTerminal(ChatApproval approval, ApprovalDecision decision,
                                                   boolean approved) {
        String requestId = approval.getRequestId().toString();
        String recordedKind = approval.getDecisionKind();
        if (recordedKind != null) {
            if (!recordedKind.equals(decision.kind().wireName())) {
                throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_CONFLICT",
                        "Approval request already decided with a different decision kind");
            }
            return decisionResponse(requestId, "accepted", approved, recordedKind, 0, null,
                    approval.getModeAtGrant());
        }
        if (approval.getApproved() != null && approval.getApproved() == approved) {
            return decisionResponse(requestId, "accepted", approved, decision.kind().wireName(), 0, null,
                    approval.getModeAtGrant());
        }
        throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_CONFLICT",
                "Approval request already has a different decision");
    }

    private int propagate(ChatApproval decided, ApprovalDecision decision) {
        boolean approved = decision.kind().isApproved();
        if (approved && !decision.kind().grantsRule()) {
            return 0;
        }
        List<ChatApproval> pending = approvalRepository
                .findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                        decided.getSessionId(), decided.getUserId(), decided.getWorkspaceId(), List.of("pending"));
        com.cc01cc.p.xihe.cp.policy.PolicyContext context = approved
                ? grantWriter.loadContext(decided.getUserId(), decided.getWorkspaceId(), decided.getSessionId())
                : null;
        int affected = 0;
        int attempted = 0;
        int skipped = 0;
        for (ChatApproval row : pending) {
            if (row.getExpiresAt().isBefore(Instant.now())) {
                continue;
            }
            if (approved && !grantWriter.wouldAllow(row.getTool(), context, row.getSessionId())) {
                continue;
            }
            if (attempted >= MAX_PROPAGATION_PER_DECISION) {
                skipped++;
                continue;
            }
            attempted++;
            if (dispatchPropagated(row, approved)) {
                affected++;
            }
        }
        if (skipped > 0) {
            logger.warn("[LIFECYCLE] service=cp event=approval_propagation_capped sessionId={} skipped={} limit={}",
                    decided.getSessionId(), skipped, MAX_PROPAGATION_PER_DECISION);
        }
        return affected;
    }

    private boolean dispatchPropagated(ChatApproval row, boolean approved) {
        String requestId = row.getRequestId().toString();
        String kind = approved ? "propagated_allow" : "propagated_reject";
        String modeAtGrant = query.effectiveModeAtGrant(row);
        int claimed = approvalRepository.markDispatching(
                row.getRequestId(), approved, modeAtGrant, approved ? "once" : null,
                policyRevision.current(), query.sandboxGeneration(row.getWorkspaceId()), Instant.now());
        if (claimed == 0) {
            return false;
        }
        row.setModeAtGrant(modeAtGrant);
        history.appendQuietly(row, ApprovalHistory.EVENT_DISPATCHING,
                row.getState(), "dispatching", null, null, "user", null);
        approvalRepository.markDecided(row.getRequestId(), approved ? "approved" : "rejected", kind, Instant.now());
        row.setState(approved ? "approved" : "rejected");
        row.setApproved(approved);
        row.setDecisionKind(kind);
        row.setDecidedAt(Instant.now());
        gate.markGateDeduped(requestId);
        history.append(row, ApprovalHistory.EVENT_DECIDED, "dispatching",
                approved ? "approved" : "rejected", approved, kind, "user", null);
        scheduleAgentRespond(row, approved, kind, null, 1);
        audit.record(row.getSessionId(), row.getTool(),
                approved ? "approval_propagated_allow" : "approval_propagated_reject", requestId);
        logger.info("[LIFECYCLE] service=cp event=approval_propagated requestId={} approved={} sessionId={}",
                requestId, approved, row.getSessionId());
        return true;
    }

    private static String safeFeedback(String feedback) {
        String redacted = LogRedactor.redact(feedback);
        return redacted.length() <= 200 ? redacted : redacted.substring(0, 200) + "…";
    }

    private static String reuseScopeOf(ApprovalDecision decision) {
        return decision.kind().isApproved() ? decision.kind().wireName() : null;
    }

    private Map<String, Object> decisionResponse(String requestId, String status, boolean approved,
                                                 String decisionKind, int propagated,
                                                 ApprovalGrantWriter.RulePlan plan,
                                                 String modeAtGrant) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("requestId", requestId);
        response.put("approved", approved);
        response.put("decision", decisionKind);
        response.put("propagated", propagated);
        response.put("modeAtGrant", modeAtGrant);
        if (plan != null) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("layer", plan.layer());
            rule.put("actionClass", plan.actionClass());
            rule.put("resource", plan.resource());
            rule.put("effect", plan.effect().name().toLowerCase());
            response.put("rule", rule);
        }
        return response;
    }

    private UUID parseRequestId(String requestId) {
        try {
            return UUID.fromString(requestId);
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "requestId is invalid", e);
        }
    }
}
