package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/** Approval-history append helpers shared by the pending, decision, and gate slices. */
final class ApprovalHistoryRecorder {
    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private final ApprovalHistoryWriter historyWriter;
    private final ObjectMapper objectMapper;

    ApprovalHistoryRecorder(ApprovalHistoryWriter historyWriter, ObjectMapper objectMapper) {
        this.historyWriter = historyWriter;
        this.objectMapper = objectMapper;
    }

    void append(ChatApproval row, String eventType, String fromState, String toState,
                Boolean approved, String decisionKind, String actorType, String payload) {
        historyWriter.append(row.getRequestId(),
                parseQuietUuid(row.getRunId()),
                parseQuietUuid(row.getSessionId()),
                eventType, fromState, toState, approved, decisionKind, actorType, payload);
    }

    void appendQuietly(ChatApproval row, String eventType, String fromState,
                       String toState, Boolean approved, String decisionKind,
                       String actorType, String payload) {
        try {
            append(row, eventType, fromState, toState, approved, decisionKind, actorType, payload);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=approval_history_write_failed requestId={} eventType={} failureType={}",
                    row.getRequestId(), eventType, e.getClass().getName(), e);
        }
    }

    String approvalActor(ChatApproval row) {
        if (ChatApproval.ORIGIN_AGENT_RELAY.equals(row.getOrigin())) {
            return "agent";
        }
        return ChatApproval.ORIGIN_CP_GATE.equals(row.getOrigin()) ? "cp" : "system";
    }

    String safeHistoryPreview(Map<?, ?> payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            return json.length() <= PreviewLimits.APPROVAL_HISTORY_PREVIEW_CHARS
                    ? json
                    : json.substring(0, PreviewLimits.APPROVAL_HISTORY_PREVIEW_CHARS);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_preview_serialization_failed exceptionType={}",
                    e.getClass().getSimpleName());
            return "null";
        }
    }

    private static UUID parseQuietUuid(String raw) {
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
