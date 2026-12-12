package com.cc01cc.p.xihe.cp.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class AuditHistoryReader {
    private final JdbcTemplate jdbcTemplate;
    public AuditHistoryReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }
    List<Map<String, Object>> chatRunTimeline(UUID runId) {
        return jdbcTemplate.query(
                "SELECT sequence, event_type, from_status, to_status, actor_type,"
                        + " terminal_outcome, error_code, created_at"
                        + " FROM chat_run_history WHERE run_id = ? ORDER BY sequence ASC",
                AuditTimelineMapper.CHAT_RUN, runId);
    }
    List<Map<String, Object>> workspaceJobTimeline(UUID jobId) {
        return jdbcTemplate.query(
                "SELECT sequence, event_type, from_status, to_status, cancel_reason,"
                        + " error_code, created_at"
                        + " FROM workspace_job_history WHERE job_id = ? ORDER BY sequence ASC",
                AuditTimelineMapper.WORKSPACE_JOB, jobId);
    }
    List<Map<String, Object>> mcpDispatchTimeline(UUID invocationId) {
        return jdbcTemplate.query(
                "SELECT sequence, event_type, from_status, to_status, actor_type, attempt_id,"
                        + " created_at"
                        + " FROM mcp_dispatch_history WHERE invocation_id = ? ORDER BY sequence ASC",
                AuditTimelineMapper.MCP_DISPATCH, invocationId);
    }
    List<Map<String, Object>> approvalTimeline(UUID requestId) {
        return jdbcTemplate.query(
                "SELECT sequence, event_type, from_state, to_state, actor_type, approved,"
                        + " decision_kind, created_at"
                        + " FROM approval_history WHERE request_id = ? ORDER BY sequence ASC",
                AuditTimelineMapper.APPROVAL, requestId);
    }
    List<Map<String, Object>> mcpAttempts(UUID invocationId, boolean internal) {
        RowMapper<Map<String, Object>> mapper = (rs, rowNum) -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", uuid(rs.getObject("id", UUID.class)));
            view.put("invocationId", uuid(rs.getObject("invocation_id", UUID.class)));
            view.put("stage", rs.getString("stage"));
            view.put("retryNo", rs.getObject("retry_no", Integer.class));
            view.put("module", rs.getString("module"));
            view.put("status", rs.getString("status"));
            view.put("errorCode", rs.getString("error_code"));
            view.put("durationMs", rs.getObject("duration_ms", Long.class));
            view.put("startedAt", instant(rs, "started_at"));
            view.put("finishedAt", instant(rs, "finished_at"));
            if (internal) {
                view.put("httpStatus", rs.getObject("http_status", Integer.class));
                view.put("resultRef", rs.getString("result_ref"));
            }
            return view;
        };
        return jdbcTemplate.query(
                "SELECT id, invocation_id, stage, retry_no, module, status, error_code,"
                        + " duration_ms, started_at, finished_at, http_status, result_ref"
                        + " FROM mcp_attempts WHERE invocation_id = ? ORDER BY started_at ASC",
                mapper, invocationId);
    }
    void attachMcpPolicy(Map<String, Object> entry, UUID invocationId) {
        jdbcTemplate.query("SELECT policy_summary FROM mcp_invocations WHERE id = ?",
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        attachPolicy(entry, rs.getString("policy_summary")), invocationId);
    }
    void attachApproval(Map<String, Object> entry, UUID requestId) {
        jdbcTemplate.query(
                "SELECT approved, decision_kind, policy_summary FROM approval_requests"
                        + " WHERE request_id = ?",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    entry.put("approved", rs.getObject("approved", Boolean.class));
                    entry.put("decisionKind", rs.getString("decision_kind"));
                    attachPolicy(entry, rs.getString("policy_summary"));
                },
                requestId);
    }
    private static void attachPolicy(Map<String, Object> entry, String serialized) {
        AuditPolicySummary.parse(serialized).ifPresent(policy -> entry.put("policy", policy));
    }
    private static String uuid(UUID value) {
        return value == null ? null : value.toString();
    }
    private static String instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        Instant instant = value == null ? null : value.toInstant();
        return instant == null ? null : instant.toString();
    }
}
