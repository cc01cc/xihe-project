package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1880: the durable projection of every child run in one spawn fan-out.
 *
 * <p>The existing {@code awaiting_child_* } columns remain the single-child compatibility
 * anchor. This projection answers the multi-child question the anchor cannot: is any child
 * still live, and which parent owns a terminal child event? It deliberately has no count
 * limit — {@code delegation_policy.maxCount} is the only fan-out budget.</p>
 */
@Component
public class SpawnChildJoinProjection {

    private static final List<String> TERMINAL_STATUSES = ChatRunRepository.TERMINAL_STATUSES;

    private final JdbcTemplate jdbcTemplate;

    public SpawnChildJoinProjection(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Called in the same transaction that inserts the child ChatRun. */
    public void register(ChatRun parent, ChatRun child, String toolCallId) {
        jdbcTemplate.update("INSERT INTO chat_run_child_joins "
                        + "(workspace_id, parent_run_id, child_run_id, tool_call_id, state) "
                        + "VALUES (?, ?, ?, ?, 'waiting')",
                UUID.fromString(parent.getWorkspaceId()),
                parent.getId(),
                child.getId(),
                UUID.fromString(toolCallId));
    }

    /** Parent for a child terminal event, including children that were not the scalar anchor. */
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

    /** Parent for a tool-call wakeup when the child run id is not available. */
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

    /**
     * True while at least one child row is still non-terminal. The status join is deliberate:
     * an event can be lost, so a projected "waiting" row must not keep a finished child alive.
     */
    public boolean hasLiveChildren(UUID parentRunId) {
        Integer count = jdbcTemplate.queryForObject("SELECT count(*) "
                        + "FROM chat_run_child_joins j JOIN chat_runs r ON r.id = j.child_run_id "
                        + "WHERE j.parent_run_id = ? AND j.state = 'waiting' "
                        + "AND r.status NOT IN (?, ?, ?, ?, ?)",
                Integer.class, parentRunId, TERMINAL_STATUSES.get(0), TERMINAL_STATUSES.get(1),
                TERMINAL_STATUSES.get(2), TERMINAL_STATUSES.get(3), TERMINAL_STATUSES.get(4));
        return count != null && count > 0;
    }

    /** Whether this parent was created after the projection existed. */
    public boolean hasProjection(UUID parentRunId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_child_joins WHERE parent_run_id = ?",
                Integer.class, parentRunId);
        return count != null && count > 0;
    }

    /** Idempotent terminal projection; a repeated child event changes nothing. */
    public int settle(String childRunId, String terminalStatus) {
        if (childRunId == null || childRunId.isBlank()) {
            return 0;
        }
        return jdbcTemplate.update("UPDATE chat_run_child_joins "
                        + "SET state = 'joined', terminal_status = ?, joined_at = now() "
                        + "WHERE child_run_id = ? AND state = 'waiting'",
                terminalStatus, UUID.fromString(childRunId));
    }

    /**
     * Atomically claim the single parent wake after the last child has settled.
     *
     * <p>The listener transactions for two terminal children can both observe "no live child"
     * before either commits. This UPDATE is the decision point: PostgreSQL serialises the parent
     * row update, and the second transaction's {@code status = 'awaiting_child'} predicate is
     * re-evaluated after the lock is released. A caller must publish the queued event only when
     * this returns {@code 1}; it must never use an earlier read as the publication permission.</p>
     */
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
}
