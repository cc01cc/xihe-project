package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Message;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/** task-1673: routing and response for sends that must not create an Agent Run. */
final class ChatMessageOnlyFlow {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(ChatMessageOnlyFlow.class);

    record Routing(boolean ordinaryMessage, boolean recipientCheckRequired) {
    }

    private ChatMessageOnlyFlow() {
    }

    /**
     * An omitted TO field is an ordinary conversation message. Explicit TO=[] keeps its D-1273
     * meaning and still bypasses the no-agent guard; every other request that asks for a response
     * must have an enabled Agent recipient, except an explicit Human-only TO that notifies members
     * without invoking an Agent.
     */
    static Routing route(Object rawTargets, boolean explicitNoResponder,
                         boolean hasAgentRecipient, boolean humanOnlyTargetSelection,
                         boolean hasCcRecipients) {
        // task-1673/task-2172: an omitted TO with no CC is an ordinary conversation message. CC is
        // an observer audience on an accepted Run: dropping a CC-with-Agent send into message_only
        // would persist the delivery list but never notify anyone, and would return no runId to
        // track. A Session with no Agent has no Run to carry the notify round, so that send keeps
        // its previous message_only shape.
        boolean ordinaryMessage = ChatToTargets.isAbsent(rawTargets)
                && (!hasCcRecipients || !hasAgentRecipient);
        boolean recipientCheckRequired =
                !ordinaryMessage && !explicitNoResponder && !hasAgentRecipient
                        && !humanOnlyTargetSelection;
        return new Routing(ordinaryMessage, recipientCheckRequired);
    }

    /** Persist the user Message alone and return the contract's {@code message_only} body. */
    static ResponseEntity<Map<String, Object>> submit(ChatRunSubmission q) {
        ChatController c = q.c;
        Message only = c.chatSubmissionService.createMessageOnly(
                q.sessionId, q.userId, q.workspaceId, q.branchId, q.idempotencyKey, q.requestHash,
                q.content, q.attachmentsJson, q.attachmentIds,
                ChatDeliveryPayload.toJson(c.objectMapper, q.toParticipantIds, q.ccParticipantIds));
        q.userMessage = only;
        q.handedOff = true;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "message_only");
        body.put("origin", ChatRun.ORIGIN_USER_SUBMISSION);
        body.put("sessionId", q.sessionId);
        body.put("messageId", only.getId());
        body.put("runId", null);
        body.put("agentPrincipalId", null);
        logger.info("[LIFECYCLE] service=cp event=chat_message_only requestId={} "
                        + "sessionId={} messageId={} cause=no_target_selection",
                q.requestId, q.sessionId, only.getId());
        return ResponseEntity.accepted().body(body);
    }
}
