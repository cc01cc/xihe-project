package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.entity.ApprovalHistory;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Answerer-chain evaluation and persistence for a freshly observed approval request. */
final class ApprovalPendingCreation {
    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private final AnswererChain answererChain;
    private final ApprovalPendingStore pendingStore;
    private final ApprovalHistoryRecorder history;
    private final TriggerEventPublisher triggerEvents;
    private final ObjectMapper objectMapper;
    private final AuditLogger audit;
    private final ApprovalAgentClient agentClient;

    ApprovalPendingCreation(AnswererChain answererChain, ApprovalPendingStore pendingStore,
                            ApprovalHistoryRecorder history, TriggerEventPublisher triggerEvents,
                            ObjectMapper objectMapper, AuditLogger audit,
                            ApprovalAgentClient agentClient) {
        this.answererChain = answererChain;
        this.pendingStore = pendingStore;
        this.history = history;
        this.triggerEvents = triggerEvents;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.agentClient = agentClient;
    }

    ChatApproval create(ChatApproval approval, Map<?, ?> payload, String runId, String requestId,
                        ChatRun run) {
        AnswererChain.Resolution resolution = answererChain.resolve(new ApprovalAnswerer.Ask(
                approval.getSessionId(), approval.getTool(), approval.getAction(), approval.getDetails()));
        if (resolution.outcome() == ApprovalAnswerer.Outcome.DEFER) {
            return storePending(approval, payload, runId, requestId, resolution, run);
        }
        return storeAnswererRejected(approval, payload, runId, requestId, resolution);
    }

    private ChatApproval storePending(ChatApproval approval, Map<?, ?> payload, String runId,
                                      String requestId, AnswererChain.Resolution resolution,
                                      ChatRun run) {
        ChatApproval saved = pendingStore.save(approval);
        String storedPolicy = null;
        try {
            storedPolicy = pendingStore.capturePolicySummary(
                    approval.getRequestId(), approval.getTool(), approval.getSessionId(),
                    approval.getUserId(), approval.getWorkspaceId());
        } catch (RuntimeException e) {
            logger.warn("[POLICY] approval_summary_failed failureType={}", e.getClass().getName());
        }
        approval.setPolicySummary(storedPolicy);
        if (saved != null) {
            saved.setPolicySummary(storedPolicy);
        }
        history.append(approval, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                null, null, history.approvalActor(approval), history.safeHistoryPreview(payload));
        publishApprovalRequested(approval, run);
        recordAnswererAudit(approval, resolution, null);
        logger.info("[LIFECYCLE] service=cp event=chat_approval_pending requestId={} sessionId={} runId={} answerer={}",
                requestId, approval.getSessionId(), runId, resolution.answerer());
        return saved == null ? approval : saved;
    }

    private void publishApprovalRequested(ChatApproval approval, ChatRun run) {
        UUID workspaceId = UUID.fromString(approval.getWorkspaceId());
        TriggerTypes.ActorKind actorKind = run.getAgentPrincipalId() == null
                ? TriggerTypes.ActorKind.USER : TriggerTypes.ActorKind.AGENT;
        String actorId = run.getAgentPrincipalId() == null
                ? run.getUserId() : run.getAgentPrincipalId().toString();
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("requestId", approval.getRequestId().toString());
        payload.put("runId", approval.getRunId());
        payload.put("sessionId", approval.getSessionId());
        payload.put("tool", approval.getTool());
        payload.put("actionClass", approval.getAction());
        payload.put("expiresAt", approval.getExpiresAt().toString());
        triggerEvents.publish(new TriggerRecords.EventDraft(
                "approval.requested:" + approval.getRequestId(),
                TriggerTypes.EventType.APPROVAL_REQUESTED,
                workspaceId,
                TriggerTypes.SourceKind.APPROVAL,
                approval.getRequestId().toString(),
                actorKind,
                actorId,
                "approval",
                approval.getRequestId().toString(),
                null,
                TriggerTypes.Visibility.SESSION,
                Instant.now(),
                payload,
                approval.getRunId(),
                null,
                null,
                0));
    }

    private ChatApproval storeAnswererRejected(ChatApproval approval, Map<?, ?> payload, String runId,
                                               String requestId, AnswererChain.Resolution resolution) {
        approval.setState("rejected");
        approval.setApproved(false);
        approval.setDecisionKind(ApprovalDecision.Kind.REJECT.wireName());
        approval.setDecidedAt(Instant.now());
        ChatApproval saved = pendingStore.save(approval);
        history.append(approval, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                null, null, history.approvalActor(approval), history.safeHistoryPreview(payload));
        history.append(approval, ApprovalHistory.EVENT_DECIDED, "pending", "rejected",
                Boolean.FALSE, ApprovalDecision.Kind.REJECT.wireName(), "answerer", null);
        recordAnswererAudit(approval, resolution, "reject");
        notifyAnswererRejection(requestId, runId, resolution);
        if (resolution.outcome() == ApprovalAnswerer.Outcome.ALLOW) {
            logger.error("[LIFECYCLE] service=cp event=approval_answerer_allow_unwired requestId={}"
                            + " sessionId={} runId={} answerer={}",
                    requestId, approval.getSessionId(), runId, resolution.answerer());
        }
        logger.info("[LIFECYCLE] service=cp event=chat_approval_answerer_rejected requestId={}"
                        + " sessionId={} runId={} answerer={} outcome={}",
                requestId, approval.getSessionId(), runId, resolution.answerer(),
                resolution.outcome().name().toLowerCase(Locale.ROOT));
        return saved == null ? approval : saved;
    }

    private void recordAnswererAudit(ChatApproval approval, AnswererChain.Resolution resolution,
                                     String decision) {
        String detail = "answerer=" + resolution.answerer()
                + " outcome=" + resolution.outcome().name().toLowerCase(Locale.ROOT);
        if (decision != null) {
            detail = detail + " decision=" + decision;
        }
        audit.record(approval.getSessionId(), approval.getTool(), "approval_answerer", detail);
    }

    private void notifyAnswererRejection(String requestId, String runId,
                                         AnswererChain.Resolution resolution) {
        try {
            agentClient.respond(requestId, false, ApprovalDecision.Kind.REJECT.wireName(),
                    resolution.reason());
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_answerer_respond_failed requestId={}"
                            + " runId={} answerer={} failureType={}",
                    requestId, runId, resolution.answerer(), e.getClass().getName(), e);
        }
    }
}
