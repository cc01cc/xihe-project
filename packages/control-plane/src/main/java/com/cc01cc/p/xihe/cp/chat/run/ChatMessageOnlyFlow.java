package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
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
    static Routing route(java.util.List<java.util.UUID> effectiveTargets,
                         boolean hasAgentRecipient, boolean humanOnlyTargetSelection,
                         boolean hasCcRecipients) {
        // task-2197: the effective TO set (stored default, explicit selection, or @Agent mentions
        // already merged by the caller) is the only reason to create a Run. Empty means a plain
        // conversation message — including an explicit clear — so no Run row is created.
        boolean ordinaryMessage = effectiveTargets == null || effectiveTargets.isEmpty();
        boolean recipientCheckRequired = !ordinaryMessage && !hasAgentRecipient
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
        // task-2278: a message-only send records this turn only. The stored default TO changes
        // exclusively through an explicit participant update, never as a side effect of an
        // ordinary message — an explicit empty TO must not erase the Session's default.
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
