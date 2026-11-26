package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.chat.ApprovalPolicySummary;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.repository.ApprovalHistoryRepository;
import com.cc01cc.p.xihe.cp.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunHistoryRepository;
import com.cc01cc.p.xihe.cp.repository.McpAttemptRepository;
import com.cc01cc.p.xihe.cp.repository.McpDispatchHistoryRepository;
import com.cc01cc.p.xihe.cp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceJobHistoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PLAN-0466 T1.1/T1.2: read model for the audit query surface.
 *
 * <p>The list is a single paged SELECT against the {@code v_audit_entries} view (one
 * SQL page, no application-side merge — design 关键设计 #1/#3); the detail is the VIEW
 * row for the entry (same ACL predicate as the list, so a foreign or missing id is
 * indistinguishable) plus that domain's append-only history timeline (decision #8).</p>
 *
 * <p>ACL: the caller's user id is part of the WHERE clause — never a post-filter — so
 * a wrong-owner id returns the same 404 as an unknown id (no existence leak).</p>
 *
 * <p>task-1238 (B5): the principal axis ({@code chat_runs.agent_principal_id}) is read here too, as
 * a <b>pure read model over existing columns</b>. It is scoped by user id first and principal
 * second (D-1785 attribution), so a shared agent yields each caller only their own rows.</p>
 */
@Service
public class AuditReadService {

    static final Set<String> TYPES = Set.of(
            "chat_run", "workspace_job", "mcp_invocation", "approval");

    static final String TYPE_HINT = "chat_run|workspace_job|mcp_invocation|approval";

    private static final Logger logger = LoggerFactory.getLogger(AuditReadService.class);

    private static final String COLUMNS = "type, entry_id, user_id, session_id, workspace_id, "
            + "run_id, status, summary, source, error_code, created_at, started_at, finished_at, "
            + "terminal_outcome, scope, cancel_reason, tool_call_id, approval_request_id, "
            + "idempotency_key, request_id, runtime_job_id";

    private final JdbcTemplate jdbcTemplate;
    private final ChatRunHistoryRepository chatRunHistoryRepository;
    private final WorkspaceJobHistoryRepository workspaceJobHistoryRepository;
    private final McpDispatchHistoryRepository mcpDispatchHistoryRepository;
    private final ApprovalHistoryRepository approvalHistoryRepository;
    private final McpInvocationRepository mcpInvocationRepository;
    private final ChatApprovalRepository chatApprovalRepository;
    private final McpAttemptRepository mcpAttemptRepository;
    private final ApprovalPolicySummary approvalPolicySummary;

    public AuditReadService(JdbcTemplate jdbcTemplate,
                            ChatRunHistoryRepository chatRunHistoryRepository,
                            WorkspaceJobHistoryRepository workspaceJobHistoryRepository,
                            McpDispatchHistoryRepository mcpDispatchHistoryRepository,
                            ApprovalHistoryRepository approvalHistoryRepository,
                            McpInvocationRepository mcpInvocationRepository,
                            ChatApprovalRepository chatApprovalRepository,
                            McpAttemptRepository mcpAttemptRepository,
                            ApprovalPolicySummary approvalPolicySummary) {
        this.jdbcTemplate = jdbcTemplate;
        this.chatRunHistoryRepository = chatRunHistoryRepository;
        this.workspaceJobHistoryRepository = workspaceJobHistoryRepository;
        this.mcpDispatchHistoryRepository = mcpDispatchHistoryRepository;
        this.approvalHistoryRepository = approvalHistoryRepository;
        this.mcpInvocationRepository = mcpInvocationRepository;
        this.chatApprovalRepository = chatApprovalRepository;
        this.mcpAttemptRepository = mcpAttemptRepository;
        this.approvalPolicySummary = approvalPolicySummary;
    }

    /** One paged result of the VIEW; {@code totalPages} is 0 for an empty set. */
    public record AuditPage(List<AuditEntryRow> entries, int page, int size,
                            long totalElements, int totalPages) {}

    /** Detail envelope: whitelisted entry + that domain's history timeline + attempts. */
    public record AuditDetail(Map<String, Object> entry,
                              List<Map<String, Object>> timeline,
                              List<Map<String, Object>> attempts) {}

    /** task-1238: one principal's window aggregate — runs from chat_runs, tools via run_id. */
    public record PrincipalAuditRow(UUID principalId, String principalName, String ownership,
                                    long runCount, long toolCallCount,
                                    Map<String, Long> runOutcomes,
                                    Map<String, Long> toolOutcomes,
                                    Instant firstEventAt, Instant lastEventAt) {}

    /** task-1238: principalId is null for the list form. */
    public record PrincipalAuditSummary(UUID principalId, Instant from, Instant to,
                                        List<PrincipalAuditRow> principals) {}

    record ListFilter(String where, List<Object> params) {}

    /**
     * Owner-scoped list. {@code workspaceId} / {@code sessionId} are optional scope
     * filters; {@code type} must be a known type tag and {@code status} is a free
     * native-domain value (an unknown status simply yields an empty set).
     *
     * @param userId non-null owner id (user view only; the internal surface has no list)
     */
    @Transactional(readOnly = true)
    public AuditPage list(String userId, String sessionId, UUID workspaceId,
                          String type, String status, int page, int size) {
        return list(userId, sessionId, workspaceId, null, type, status, page, size);
    }

    /**
     * task-1238: the owner-scoped list plus the principal axis. The filter is a SQL predicate ANDed
     * with {@code user_id = ?}, so it can never widen or bypass the owner scope.
     */
    @Transactional(readOnly = true)
    public AuditPage list(String userId, String sessionId, UUID workspaceId, UUID principalId,
                          String type, String status, int page, int size) {
        if (type != null && !TYPES.contains(type)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "type must be one of " + TYPE_HINT);
        }
        ListFilter filter = listWhere(userId, sessionId, workspaceId, principalId, type, status);
        List<Object> params = filter.params();
        String where = filter.where();

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM v_audit_entries v" + where, Long.class, params.toArray());
        long totalElements = total == null ? 0L : total;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((long) page * size);
        List<AuditEntryRow> entries = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM v_audit_entries v" + where
                        + " ORDER BY created_at DESC, entry_id DESC LIMIT ? OFFSET ?",
                AuditReadService::mapRow, pageParams.toArray());

        int totalPages = totalElements == 0L ? 0
                : (int) Math.ceil((double) totalElements / (double) size);
        return new AuditPage(entries, page, size, totalElements, totalPages);
    }

    /** task-1238: WHERE builder — package-private so the test can assert the predicate text. */
    static ListFilter listWhere(String userId, String sessionId, UUID workspaceId,
                                UUID principalId, String type, String status) {
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        clauses.add("v.user_id = ?");
        params.add(UUID.fromString(userId));
        if (sessionId != null) {
            clauses.add("v.session_id = ?");
            params.add(UUID.fromString(sessionId));
        }
        if (workspaceId != null) {
            clauses.add("v.workspace_id = ?");
            params.add(workspaceId);
        }
        if (principalId != null) {
            /* The view does not repeat agent_principal_id (V55 is frozen and this card may not alter
             * schema), so attribution is read through the run the entry belongs to. For a chat_run
             * row run_id IS entry_id, so the predicate is idempotent there; for tool calls and
             * approvals it is their run's responder. */
            clauses.add("EXISTS (SELECT 1 FROM chat_runs cr WHERE cr.id = v.run_id"
                    + " AND cr.agent_principal_id = ?)");
            params.add(principalId);
        }
        if (type != null) {
            clauses.add("v.type = ?");
            params.add(type);
        }
        if (status != null) {
            clauses.add("v.status = ?");
            params.add(status);
        }
        return new ListFilter(" WHERE " + String.join(" AND ", clauses), params);
    }

    /**
     * task-1238 (B5): per-principal aggregate over the caller's own runs. Three grouped SELECTs
     * merged in memory; each carries {@code r.user_id = ?}, so the axis only narrows. Pure read.
     * {@code from} is inclusive, {@code to} exclusive, {@code limit} clamps to 1..200.
     */
    @Transactional(readOnly = true)
    public PrincipalAuditSummary principalSummary(String userId, UUID principalId,
                                                  Instant from, Instant to, int limit) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "from must be before to");
        }
        int safeLimit = Math.max(1, Math.min(200, limit));
        Map<UUID, RowBuilder> rows = new LinkedHashMap<>();

        Clause runClause = clause(userId, principalId, "r.created_at", from, to);
        String runSql = "SELECT r.agent_principal_id AS principal_id, p.name AS principal_name,"
                + " p.ownership AS ownership, COUNT(*) AS run_count, MIN(r.created_at) AS first_at,"
                + " MAX(COALESCE(r.terminal_at, r.created_at)) AS last_at"
                + " FROM chat_runs r LEFT JOIN agent_principals p ON p.id = r.agent_principal_id"
                + runClause.where() + " GROUP BY r.agent_principal_id, p.name, p.ownership"
                + " ORDER BY MAX(COALESCE(r.terminal_at, r.created_at)) DESC, r.agent_principal_id";
        List<Object> runParams = new ArrayList<>(runClause.params());
        if (principalId == null) {
            runSql += " LIMIT ?";
            runParams.add(safeLimit);
        }
        jdbcTemplate.query(runSql, (RowCallbackHandler) rs -> {
            RowBuilder row = rows.computeIfAbsent(rs.getObject("principal_id", UUID.class),
                    RowBuilder::new);
            row.principalName = rs.getString("principal_name");
            row.ownership = rs.getString("ownership");
            row.runCount = rs.getLong("run_count");
            row.firstEventAt = earlier(row.firstEventAt, instant(rs, "first_at"));
            row.lastEventAt = later(row.lastEventAt, instant(rs, "last_at"));
        }, runParams.toArray());

        /* A NULL terminal_outcome is a real state (in_flight), named rather than dropped. */
        jdbcTemplate.query(
                "SELECT r.agent_principal_id AS principal_id,"
                        + " COALESCE(r.terminal_outcome, 'in_flight') AS outcome, COUNT(*) AS n"
                        + " FROM chat_runs r" + runClause.where() + " GROUP BY 1, 2",
                (RowCallbackHandler) rs -> rows.computeIfAbsent(rs.getObject("principal_id", UUID.class),
                                RowBuilder::new)
                        .runOutcomes.merge(rs.getString("outcome"), rs.getLong("n"), Long::sum),
                runClause.params().toArray());

        /* Tool calls are attributed through their run; direct-user rows (run_id NULL) have none. */
        Clause toolClause = clause(userId, principalId, "m.created_at", from, to);
        jdbcTemplate.query(
                "SELECT r.agent_principal_id AS principal_id, m.status AS status, COUNT(*) AS n,"
                        + " MIN(m.created_at) AS first_at,"
                        + " MAX(COALESCE(m.finished_at, m.created_at)) AS last_at"
                        + " FROM mcp_invocations m JOIN chat_runs r ON r.id = m.run_id"
                        + toolClause.where() + " GROUP BY 1, 2",
                (RowCallbackHandler) rs -> {
                    RowBuilder row = rows.computeIfAbsent(rs.getObject("principal_id", UUID.class),
                            RowBuilder::new);
                    long n = rs.getLong("n");
                    row.toolCallCount += n;
                    row.toolOutcomes.merge(rs.getString("status"), n, Long::sum);
                    row.firstEventAt = earlier(row.firstEventAt, instant(rs, "first_at"));
                    row.lastEventAt = later(row.lastEventAt, instant(rs, "last_at"));
                },
                toolClause.params().toArray());

        List<PrincipalAuditRow> out = new ArrayList<>(rows.size());
        for (RowBuilder row : rows.values()) {
            out.add(row.build());
        }
        /* Tool-only rows can follow the SQL LIMIT, so the cap is re-applied on one order. */
        out.sort((left, right) -> {
            int byLast = compareDescNullsLast(left.lastEventAt(), right.lastEventAt());
            return byLast != 0 ? byLast : left.principalId().compareTo(right.principalId());
        });
        if (out.size() > safeLimit) {
            out = new ArrayList<>(out.subList(0, safeLimit));
        }
        return new PrincipalAuditSummary(principalId, from, to, out);
    }

    /** task-1238: single-principal read; no attributable activity ⇒ the same 403 as "missing". */
    @Transactional(readOnly = true)
    public PrincipalAuditSummary principalSummaryForCaller(String userId, UUID principalId,
                                                           Instant from, Instant to) {
        PrincipalAuditSummary summary = principalSummary(userId, principalId, from, to, 1);
        if (summary.principals().isEmpty()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PRINCIPAL_NOT_VISIBLE",
                    "Agent principal has no activity attributable to the caller");
        }
        return summary;
    }

    /** The shared {@code user_id + principal + window} predicate of the two aggregate queries. */
    private record Clause(String where, List<Object> params) {}

    private static Clause clause(String userId, UUID principalId, String atColumn,
                                 Instant from, Instant to) {
        StringBuilder where = new StringBuilder(
                " WHERE r.user_id = ? AND r.agent_principal_id IS NOT NULL");
        List<Object> params = new ArrayList<>();
        params.add(UUID.fromString(userId));
        appendPrincipalWindow(where, params, principalId, atColumn, from, to);
        return new Clause(where.toString(), params);
    }

    private static void appendPrincipalWindow(StringBuilder where, List<Object> params,
                                              UUID principalId, String atColumn,
                                              Instant from, Instant to) {
        if (principalId != null) {
            where.append(" AND r.agent_principal_id = ?");
            params.add(principalId);
        }
        if (from != null) {
            where.append(" AND ").append(atColumn).append(" >= ?");
            params.add(OffsetDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            where.append(" AND ").append(atColumn).append(" < ?");
            params.add(OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
        }
    }

    private static Instant earlier(Instant current, Instant candidate) {
        return candidate == null ? current
                : (current == null || candidate.isBefore(current) ? candidate : current);
    }

    private static Instant later(Instant current, Instant candidate) {
        return candidate == null ? current
                : (current == null || candidate.isAfter(current) ? candidate : current);
    }

    private static int compareDescNullsLast(Instant left, Instant right) {
        if (left == null || right == null) {
            return left == null ? (right == null ? 0 : 1) : -1;
        }
        return right.compareTo(left);
    }

    /** Mutable accumulator for one principal; converted to {@link PrincipalAuditRow} once at the end. */
    private static final class RowBuilder {
        private final UUID principalId;
        private String principalName;
        private String ownership;
        private long runCount;
        private long toolCallCount;
        private final Map<String, Long> runOutcomes = new LinkedHashMap<>();
        private final Map<String, Long> toolOutcomes = new LinkedHashMap<>();
        private Instant firstEventAt;
        private Instant lastEventAt;

        private RowBuilder(UUID principalId) {
            this.principalId = principalId;
        }

        private PrincipalAuditRow build() {
            return new PrincipalAuditRow(principalId, principalName, ownership, runCount,
                    toolCallCount,
                    Collections.unmodifiableMap(new LinkedHashMap<>(runOutcomes)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(toolOutcomes)),
                    firstEventAt, lastEventAt);
        }
    }

    /**
     * One entry + its history timeline. {@code userId == null} selects the internal
     * (service Bearer) projection; otherwise the row must belong to the caller or the
     * call fails with the same 404 as an unknown id.
     */
    @Transactional(readOnly = true)
    public AuditDetail detail(String type, UUID id, String userId) {
        requireType(type);
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS
                + " FROM v_audit_entries WHERE type = ? AND entry_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(type);
        params.add(id);
        if (userId != null) {
            sql.append(" AND user_id = ?");
            params.add(UUID.fromString(userId));
        }
        List<AuditEntryRow> rows = jdbcTemplate.query(sql.toString(),
                AuditReadService::mapRow, params.toArray());
        if (rows.isEmpty()) {
            throw notFound();
        }
        boolean internal = userId == null;
        Map<String, Object> entry = internal
                ? AuditViews.toInternalEntry(rows.get(0))
                : AuditViews.toUserEntry(rows.get(0));
        List<Map<String, Object>> timeline = new ArrayList<>();
        List<Map<String, Object>> attempts = new ArrayList<>();
        switch (type) {
            case "chat_run" -> chatRunHistoryRepository.findByRunIdOrderBySequenceAsc(id)
                    .forEach(history -> timeline.add(AuditViews.toTimeline(history)));
            case "workspace_job" -> workspaceJobHistoryRepository
                    .findByJobIdOrderBySequenceAsc(id)
                    .forEach(history -> timeline.add(AuditViews.toTimeline(history)));
            case "mcp_invocation" -> {
                mcpDispatchHistoryRepository.findByInvocationIdOrderBySequenceAsc(id)
                        .forEach(history -> timeline.add(AuditViews.toTimeline(history)));
                mcpInvocationRepository.findById(id).ifPresent(invocation ->
                        attachMcpPolicy(entry, invocation));
                mcpAttemptRepository.findByInvocationIdOrderByStartedAtAsc(id)
                        .forEach(attempt -> attempts.add(internal
                                ? AuditViews.toInternalAttempt(attempt)
                                : AuditViews.toUserAttempt(attempt)));
            }
            case "approval" -> {
                approvalHistoryRepository.findByRequestIdOrderBySequenceAsc(id)
                        .forEach(history -> timeline.add(AuditViews.toTimeline(history)));
                chatApprovalRepository.findById(id).ifPresent(approval -> {
                    attachApprovalPolicy(entry, approval);
                    entry.put("approved", approval.getApproved());
                    entry.put("decisionKind", approval.getDecisionKind());
                });
            }
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "type must be one of " + TYPE_HINT);
        }
        return new AuditDetail(entry, timeline, attempts);
    }

    /** Type tag validation shared by the detail routes. */
    public static void requireType(String type) {
        if (type == null || !TYPES.contains(type)) {
            logger.warn("Audit detail rejected: unknown type tag");
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "type must be one of " + TYPE_HINT);
        }
    }

    private static CpApiException notFound() {
        // Same code and message for "does not exist" and "not yours": a wrong-owner id
        // must not confirm existence (PLAN-0466 T1.2 / spec/security/audit.md §2).
        return new CpApiException(HttpStatus.NOT_FOUND, "AUDIT_ENTRY_NOT_FOUND",
                "Audit entry not found");
    }

    private void attachMcpPolicy(Map<String, Object> entry, McpInvocation invocation) {
        // Only the parsed safe snapshot is projected; the raw policy_summary TEXT and
        // arguments_preview columns never leave this process (T2.2).
        SafePolicySummary.parse(invocation.getPolicySummary())
                .ifPresent(policy -> entry.put("policy", policy));
    }

    private void attachApprovalPolicy(Map<String, Object> entry, ChatApproval approval) {
        approvalPolicySummary.parse(approval.getPolicySummary()).ifPresent(policy -> {
            // Approval snapshots are taken at creation (effect=ask) and carry neither an
            // automatic-allow marker nor the reuse annotation: both keys project as
            // null — "not applicable", exactly what the safe policy summary schema
            // documents for legacy-shaped snapshots. Never a guessed value.
            policy.putIfAbsent("allowedBy", null);
            policy.putIfAbsent("reused", null);
            entry.put("policy", policy);
        });
    }

    private static AuditEntryRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditEntryRow(
                rs.getString("type"),
                rs.getObject("entry_id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getString("status"),
                rs.getString("summary"),
                rs.getString("source"),
                rs.getString("error_code"),
                instant(rs, "created_at"),
                instant(rs, "started_at"),
                instant(rs, "finished_at"),
                rs.getString("terminal_outcome"),
                rs.getString("scope"),
                rs.getString("cancel_reason"),
                rs.getObject("tool_call_id", UUID.class),
                rs.getObject("approval_request_id", UUID.class),
                rs.getString("idempotency_key"),
                rs.getObject("request_id", UUID.class),
                rs.getString("runtime_job_id"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
