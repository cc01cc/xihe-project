package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0466 whitelist projections for the four-domain audit read model.
 *
 * <p>Field boundary (spec/security/audit.md §3, PLAN-0466 T2.2): no prompt, no
 * credential, no raw arguments in either tier. The user tier never emits
 * {@code userId} / {@code idempotencyKey} / {@code requestId} / {@code runtimeJobId}
 * / {@code resultRef} / {@code httpStatus}; the internal tier adds exactly those
 * and nothing else. Every method builds its map key-by-key, so a column that is not
 * listed here cannot leak into a response.</p>
 */
public final class AuditViews {

    private AuditViews() {}

    // ---------------------------------------------------------------------
    // Entry projections (list rows and detail entry object)
    // ---------------------------------------------------------------------

    /** User tier of one VIEW row: scope, status/summary, timestamps, correlation ids. */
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

    /**
     * task-2235: the tool_bridge row stores bounded key=value tokens. The wire gets the
     * whitelisted subset only; the raw detail never leaves CP.
     */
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

    /** Internal tier: user tier + the ported toInternalTrace identity/correlation keys. */
    public static Map<String, Object> toInternalEntry(AuditEntryRow row) {
        Map<String, Object> view = toUserEntry(row);
        view.put("userId", uuid(row.userId()));
        view.put("idempotencyKey", row.idempotencyKey());
        view.put("requestId", uuid(row.requestId()));
        view.put("runtimeJobId", row.runtimeJobId());
        return view;
    }

    /** Shared public/internal response envelope for the same filtered detail view. */
    public static Map<String, Object> envelope(AuditReadService.AuditDetail detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entry", detail.entry());
        body.put("timeline", detail.timeline());
        body.put("attempts", detail.attempts());
        return body;
    }

    // ---------------------------------------------------------------------
    // task-1238 (B5): principal aggregate projections
    // ---------------------------------------------------------------------

    /**
     * One principal row. Whitelisted by construction like every other projection: identity of the
     * agent principal, counts, outcome buckets and the window's first/last event — never a user id,
     * a prompt, a tool argument or a per-run detail.
     */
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

    /** Principal summary envelope; echoes the effective window so a reader can quote it. */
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

    /** ISO-8601 with {@code Z}, matching every other CP instant projection. */
    private static String instant(Instant value) {
        return value == null ? null : value.toString();
    }
}
