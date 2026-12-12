package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public class SpawnChildJoinProjection {
    private static final List<String> TERMINAL_STATUSES = ChatRunRepository.TERMINAL_STATUSES;
    private final JdbcTemplate jdbcTemplate;
    public SpawnChildJoinProjection(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }
    public void register(ChatRun parent, ChatRun child, String toolCallId) {
        jdbcTemplate.update("INSERT INTO chat_run_child_joins "
                        + "(workspace_id, parent_run_id, child_run_id, tool_call_id, state) "
                        + "VALUES (?, ?, ?, ?, 'waiting')",
                UUID.fromString(parent.getWorkspaceId()),
                parent.getId(),
                child.getId(),
                UUID.fromString(toolCallId));
    }
    public Optional<UUID> parentForChild(String childRunId) {
        if (childRunId == null || childRunId.isBlank()) {
            return Optional.empty();
        }
        List<UUID> rows = jdbcTemplate.query("SELECT parent_run_id FROM chat_run_child_joins "
                        + "WHERE child_run_id = ?",
                (rs, rowNum) -> rs.getObject("parent_run_id", UUID.class),
                UUID.fromString(childRunId));
        return rows.stream().findFirst();
    }
    public Optional<UUID> parentForToolCall(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            return Optional.empty();
        }
        List<UUID> rows = jdbcTemplate.query("SELECT parent_run_id FROM chat_run_child_joins "
                        + "WHERE tool_call_id = ? ORDER BY created_at DESC, parent_run_id DESC LIMIT 1",
                (rs, rowNum) -> rs.getObject("parent_run_id", UUID.class),
                UUID.fromString(toolCallId));
        return rows.stream().findFirst();
    }
    public boolean hasLiveChildren(UUID parentRunId) {
        Integer count = jdbcTemplate.queryForObject("SELECT count(*) "
                        + "FROM chat_run_child_joins j JOIN chat_runs r ON r.id = j.child_run_id "
                        + "WHERE j.parent_run_id = ? AND j.state = 'waiting' "
                        + "AND r.status NOT IN (?, ?, ?, ?, ?)",
                Integer.class, parentRunId, TERMINAL_STATUSES.get(0), TERMINAL_STATUSES.get(1),
                TERMINAL_STATUSES.get(2), TERMINAL_STATUSES.get(3), TERMINAL_STATUSES.get(4));
        return count != null && count > 0;
    }
    public boolean hasProjection(UUID parentRunId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_child_joins WHERE parent_run_id = ?",
                Integer.class, parentRunId);
        return count != null && count > 0;
    }
    public int settle(String childRunId, String terminalStatus) {
        if (childRunId == null || childRunId.isBlank()) {
            return 0;
        }
        return jdbcTemplate.update("UPDATE chat_run_child_joins "
                        + "SET state = 'joined', terminal_status = ?, "
                        + "child_terminal_state = COALESCE(child_terminal_state, ?), joined_at = now() "
                        + "WHERE child_run_id = ? AND state = 'waiting'",
                terminalStatus, terminalStatus, UUID.fromString(childRunId));
    }
    public int settleTerminal(String childRunId, String assistantMessageId,
                              String terminalState, String errorCode) {
        if (childRunId == null || childRunId.isBlank()) {
            return 0;
        }
        UUID child = UUID.fromString(childRunId);
        String content = assistantContent(child, assistantMessageId);
        SpawnJoinChildResult.Summary summary = SpawnJoinChildResult.summarize(content);
        String normalizedErrorCode = SpawnJoinChildResult.normalizeErrorCode(errorCode);
        return jdbcTemplate.update("UPDATE chat_run_child_joins "
                        + "SET state = 'joined', terminal_status = ?, child_terminal_state = ?, "
                        + "child_summary = ?, child_error_code = ?, child_summary_truncated = ?, "
                        + "joined_at = now() "
                        + "WHERE child_run_id = ? AND state = 'waiting'",
                terminalState, terminalState, summary.text(), normalizedErrorCode,
                summary.truncated(), child);
    }
    public List<SpawnJoinChildResult> childResultsForParent(UUID parentRunId) {
        if (parentRunId == null) {
            throw new SpawnJoinChildResult.SpawnJoinValidationException("parent run id is missing");
        }
        List<ChildJoinRow> rows = jdbcTemplate.query("SELECT j.tool_call_id::text AS tool_call_id, "
                        + "c.session_id::text AS child_session_id, j.child_run_id::text AS child_run_id, "
                        + "j.child_terminal_state, j.terminal_status, c.status AS child_status, "
                        + "j.child_summary, j.child_error_code, j.child_summary_truncated "
                        + "FROM chat_run_child_joins j JOIN chat_runs c ON c.id = j.child_run_id "
                        + "WHERE j.parent_run_id = ? "
                        + "ORDER BY j.created_at, j.tool_call_id",
                (rs, rowNum) -> new ChildJoinRow(
                        rs.getString("tool_call_id"),
                        rs.getString("child_session_id"),
                        rs.getString("child_run_id"),
                        rs.getString("child_terminal_state"),
                        rs.getString("terminal_status"),
                        rs.getString("child_status"),
                        rs.getString("child_summary"),
                        rs.getString("child_error_code"),
                        rs.getBoolean("child_summary_truncated")),
                parentRunId);
        if (rows.isEmpty()) {
            throw new SpawnJoinChildResult.SpawnJoinValidationException("parent has no child join projection");
        }
        Set<String> knownToolCallIds = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT tool_call_id::text FROM mcp_invocations "
                        + "WHERE run_id = ? AND source = 'agent' AND tool_name = 'spawn_agent'",
                String.class, parentRunId));
        List<SpawnJoinChildResult> results = rows.stream()
                .map(row -> new SpawnJoinChildResult(
                        row.toolCallId(),
                        row.childSessionId(),
                        row.childRunId(),
                        row.terminalState(),
                        row.summary(),
                        row.errorCode(),
                        row.truncated()))
                .toList();
        return SpawnJoinChildResult.validateForParent(results, knownToolCallIds);
    }
    private String assistantContent(UUID childRunId, String assistantMessageId) {
        if (assistantMessageId != null && !assistantMessageId.isBlank()) {
            try {
                List<String> content = jdbcTemplate.query(
                        "SELECT content FROM messages WHERE id = ?",
                        (rs, rowNum) -> rs.getString("content"),
                        UUID.fromString(assistantMessageId));
                if (!content.isEmpty()) {
                    return content.getFirst();
                }
            } catch (IllegalArgumentException invalidMessageId) {
            }
        }
        List<String> content = jdbcTemplate.query(
                "SELECT content FROM messages WHERE run_id = ? AND role = 'ASSISTANT' "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1",
                (rs, rowNum) -> rs.getString("content"),
                childRunId);
        return content.isEmpty() ? null : content.getFirst();
    }
    public boolean claimLastChildWake(UUID parentRunId) {
        if (parentRunId == null) {
            return false;
        }
        int updated = jdbcTemplate.update("UPDATE chat_runs p "
                        + "SET status = 'queued', awaiting_child_run_id = NULL, "
                        + "awaiting_child_tool_call_id = NULL, updated_at = CURRENT_TIMESTAMP "
                        + "WHERE p.id = ? AND p.status = 'awaiting_child' "
                        + "AND NOT EXISTS (SELECT 1 FROM chat_run_child_joins j "
                        + "JOIN chat_runs c ON c.id = j.child_run_id "
                        + "WHERE j.parent_run_id = p.id AND j.state = 'waiting' "
                        + "AND c.status NOT IN (?, ?, ?, ?, ?))",
                parentRunId, TERMINAL_STATUSES.get(0), TERMINAL_STATUSES.get(1),
                TERMINAL_STATUSES.get(2), TERMINAL_STATUSES.get(3), TERMINAL_STATUSES.get(4));
        return updated == 1;
    }
    private record ChildJoinRow(String toolCallId, String childSessionId, String childRunId,
                                String childTerminalState, String terminalStatus, String childStatus,
                                String summary, String errorCode, boolean truncated) {
        private String terminalState() {
            String state = childTerminalState != null ? childTerminalState : terminalStatus;
            if (state == null) {
                state = childStatus;
            }
            return state;
        }
    }
}
