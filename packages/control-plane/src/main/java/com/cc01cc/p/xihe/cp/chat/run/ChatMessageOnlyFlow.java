package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import org.springframework.http.ResponseEntity;
import java.util.LinkedHashMap;
import java.util.Map;

final class ChatMessageOnlyFlow {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(ChatMessageOnlyFlow.class);
    record Routing(boolean ordinaryMessage, boolean recipientCheckRequired) {
    }
    private ChatMessageOnlyFlow() {
    }
    static Routing route(java.util.List<java.util.UUID> effectiveTargets,
                         boolean hasAgentRecipient, boolean humanOnlyTargetSelection,
                         boolean hasCcRecipients) {
        boolean ordinaryMessage = effectiveTargets == null || effectiveTargets.isEmpty();
        boolean recipientCheckRequired = !ordinaryMessage && !hasAgentRecipient
                && !humanOnlyTargetSelection;
        return new Routing(ordinaryMessage, recipientCheckRequired);
    }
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
