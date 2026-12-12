package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.awaitility.core.ConditionTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.awaitility.Awaitility.await;

final class SpawnTestSupport {
    private static final Duration TERMINAL_WAIT = Duration.ofSeconds(10);
    private static final Duration QUIESCENCE_SAMPLE = Duration.ofMillis(250);
    private static final Duration QUIESCENCE_BUDGET = Duration.ofSeconds(5);
    private SpawnTestSupport() {
    }
    static void seedAgentInvocation(McpInvocationRepository invocations, String sessionId, String runId,
                                    String workspaceId, String userId, String toolCallId, String toolName,
                                    String argumentsPreview) {
        McpInvocation invocation = new McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setSessionId(sessionId);
        invocation.setRunId(runId);
        invocation.setWorkspaceId(workspaceId);
        invocation.setUserId(userId);
        invocation.setToolCallId(toolCallId);
        invocation.setToolName(toolName);
        invocation.setSource(McpInvocation.SOURCE_AGENT);
        invocation.setStatus(McpInvocation.STATUS_ACTIVE);
        invocation.setArgumentsPreview(argumentsPreview);
        invocations.saveAndFlush(invocation);
    }
    static void clearForWorkspace(McpInvocationRepository invocations, JdbcTemplate jdbc,
                                  String workspaceId) {
        clearForWorkspace(invocations, jdbc, workspaceId, List.of());
    }
    static void clearForWorkspace(McpInvocationRepository invocations, JdbcTemplate jdbc,
                                  String workspaceId, Collection<String> deliberatelyUnsettledRunIds) {
        awaitRunsSettled(jdbc, workspaceId, deliberatelyUnsettledRunIds);
        jdbc.update(
                "DELETE FROM mcp_dispatch_history WHERE invocation_id IN "
                        + "(SELECT id FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?)",
                workspaceId);
        jdbc.update(
                "DELETE FROM mcp_attempts WHERE invocation_id IN "
                        + "(SELECT id FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?)",
                workspaceId);
        jdbc.update("DELETE FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?", workspaceId);
    }
    private static void awaitRunsSettled(JdbcTemplate jdbc, String workspaceId,
                                         Collection<String> deliberatelyUnsettledRunIds) {
        List<String> declared = List.copyOf(deliberatelyUnsettledRunIds);
        List<Object> args = new ArrayList<>();
        String activeRunsSql = "SELECT COUNT(*) FROM chat_runs WHERE "
                + activeRunsCondition(declared, args, workspaceId);
        try {
            await().atMost(TERMINAL_WAIT).pollInterval(Duration.ofMillis(50))
                    .until(() -> count(jdbc, activeRunsSql, args) == 0);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError("chat run did not reach a terminal status within " + TERMINAL_WAIT
                    + " before fixture cleanup; refusing to delete invocation rows that a live run may still "
                    + "reference (unsettledRuns=" + unsettledRuns(jdbc, workspaceId, declared)
                    + ", declaredDeliberatelyUnsettled=" + declared
                    + ", snapshot: " + snapshot(jdbc, workspaceId) + ")", e);
        }
        List<Long> previous = tableCounts(jdbc, workspaceId);
        long deadline = System.nanoTime() + QUIESCENCE_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                Thread.sleep(QUIESCENCE_SAMPLE.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for fixture quiescence", e);
            }
            List<Long> current = tableCounts(jdbc, workspaceId);
            if (current.equals(previous)) {
                return;
            }
            previous = current;
        }
        throw new AssertionError("execution-domain rows for workspace " + workspaceId
                + " never went quiet within " + QUIESCENCE_BUDGET
                + "; something is still writing after the run reached a terminal status"
                + " (snapshot: " + snapshot(jdbc, workspaceId) + ")");
    }
    private static String activeRunsCondition(List<String> declared, List<Object> args, String workspaceId) {
        StringBuilder condition = new StringBuilder("CAST(workspace_id AS VARCHAR) = ?")
                .append(" AND status NOT IN (").append(placeholders(ChatRunRepository.TERMINAL_STATUSES)).append(")");
        args.add(workspaceId);
        args.addAll(ChatRunRepository.TERMINAL_STATUSES);
        if (!declared.isEmpty()) {
            condition.append(" AND CAST(id AS VARCHAR) NOT IN (").append(placeholders(declared)).append(")");
            args.addAll(declared);
        }
        return condition.toString();
    }
    private static List<String> unsettledRuns(JdbcTemplate jdbc, String workspaceId, List<String> declared) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT CAST(id AS VARCHAR) || '=' || status FROM chat_runs WHERE "
                + activeRunsCondition(declared, args, workspaceId) + " ORDER BY created_at";
        return jdbc.query(sql, (rs, rowNum) -> rs.getString(1), args.toArray());
    }
    private static String placeholders(List<String> values) {
        return String.join(", ", Collections.nCopies(values.size(), "?"));
    }
    private static long count(JdbcTemplate jdbc, String sql, List<Object> args) {
        Long value = jdbc.queryForObject(sql, Long.class, args.toArray());
        return value == null ? 0L : value;
    }
    private static List<Long> tableCounts(JdbcTemplate jdbc, String workspaceId) {
        return List.of(
                count(jdbc, "SELECT COUNT(*) FROM mcp_dispatch_history WHERE invocation_id IN "
                        + "(SELECT id FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?)",
                        List.of(workspaceId)),
                count(jdbc, "SELECT COUNT(*) FROM mcp_attempts WHERE invocation_id IN "
                        + "(SELECT id FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?)",
                        List.of(workspaceId)),
                count(jdbc, "SELECT COUNT(*) FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?",
                        List.of(workspaceId)));
    }
    private static String snapshot(JdbcTemplate jdbc, String workspaceId) {
        List<String> runs = jdbc.query(
                "SELECT CAST(id AS VARCHAR) || '=' || status FROM chat_runs WHERE CAST(workspace_id AS VARCHAR) = ?"
                        + " ORDER BY created_at",
                (rs, rowNum) -> rs.getString(1), workspaceId);
        List<String> newestHistory = jdbc.query(
                "SELECT CAST(h.id AS VARCHAR) || ' event=' || h.event_type || ' to=' || COALESCE(h.to_status, '-')"
                        + " || ' at=' || h.created_at FROM mcp_dispatch_history h"
                        + " JOIN mcp_invocations i ON i.id = h.invocation_id"
                        + " WHERE CAST(i.workspace_id AS VARCHAR) = ? ORDER BY h.created_at DESC LIMIT 3",
                (rs, rowNum) -> rs.getString(1), workspaceId);
        return "runs=" + runs + ", counts(history,attempts,invocations)=" + tableCounts(jdbc, workspaceId)
                + ", newestHistory=" + newestHistory;
    }
}
