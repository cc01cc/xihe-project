package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class AuditViews {
    private AuditViews() {}
    public static Map<String, Object> toUserEntry(AuditEntryRow row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", row.type());
        view.put("id", row.entryId() == null ? null : row.entryId().toString());
        view.put("sessionId", uuid(row.sessionId()));
        view.put("workspaceId", uuid(row.workspaceId()));
        view.put("runId", uuid(row.runId()));
        view.put("status", row.status());
        view.put("summary", row.summary());
        view.put("source", row.source());
        view.put("errorCode", row.errorCode());
        view.put("scope", row.scope());
        view.put("cancelReason", row.cancelReason());
        view.put("toolCallId", uuid(row.toolCallId()));
        view.put("approvalRequestId", uuid(row.approvalRequestId()));
        view.put("terminalOutcome", row.terminalOutcome());
        view.put("createdAt", instant(row.createdAt()));
        view.put("startedAt", instant(row.startedAt()));
        view.put("finishedAt", instant(row.finishedAt()));
        if ("tool_bridge".equals(row.type())) {
            Map<String, String> bridge = parseBridgeDetail(row.details());
            view.put("toolName", bridge.get("toolName"));
            view.put("decisionKind", bridge.get("result"));
            view.put("errorCode", bridge.get("reason"));
            view.put("schemaFingerprint", bridge.get("schemaFingerprint"));
            view.put("searchQueryHash", bridge.get("queryHash"));
        }
        return view;
    }
    static Map<String, String> parseBridgeDetail(String detail) {
        Map<String, String> values = new LinkedHashMap<>();
        if (detail == null || detail.isBlank()) {
            return values;
        }
        for (String part : detail.split(";")) {
            int at = part.indexOf('=');
            if (at <= 0) {
                continue;
            }
            values.put(part.substring(0, at), part.substring(at + 1));
        }
        return values;
    }
    public static Map<String, Object> toInternalEntry(AuditEntryRow row) {
        Map<String, Object> view = toUserEntry(row);
        view.put("userId", uuid(row.userId()));
        view.put("idempotencyKey", row.idempotencyKey());
        view.put("requestId", uuid(row.requestId()));
        view.put("runtimeJobId", row.runtimeJobId());
        return view;
    }
    public static Map<String, Object> envelope(AuditReadService.AuditDetail detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entry", detail.entry());
        body.put("timeline", detail.timeline());
        body.put("attempts", detail.attempts());
        return body;
    }
    public static Map<String, Object> toPrincipalSummary(
            AuditReadService.PrincipalAuditRow row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("principalId", uuid(row.principalId()));
        view.put("principalName", row.principalName());
        view.put("origin", row.origin());
        view.put("runCount", row.runCount());
        view.put("toolCallCount", row.toolCallCount());
        view.put("runOutcomes", row.runOutcomes());
        view.put("toolOutcomes", row.toolOutcomes());
        view.put("firstEventAt", instant(row.firstEventAt()));
        view.put("lastEventAt", instant(row.lastEventAt()));
        return view;
    }
    public static Map<String, Object> principalEnvelope(
            AuditReadService.PrincipalAuditSummary summary) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("principalId", uuid(summary.principalId()));
        body.put("from", instant(summary.from()));
        body.put("to", instant(summary.to()));
        body.put("principals", summary.principals().stream()
                .map(AuditViews::toPrincipalSummary).toList());
        return body;
    }
    private static String uuid(UUID value) {
        return value == null ? null : value.toString();
    }
    private static String instant(Instant value) {
        return value == null ? null : value.toString();
    }
}
