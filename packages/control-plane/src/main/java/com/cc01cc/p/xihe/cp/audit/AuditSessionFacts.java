package com.cc01cc.p.xihe.cp.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * The two workspace facts a session-freeze audit record needs: the execution mode
 * and the active root count.
 *
 * <p>Kept inside {@code audit} as a narrow read helper so the audit facility can
 * describe a session without importing the session/workspace entities or
 * repositories. A missing or soft-deleted workspace yields empty, which the
 * writer records as {@code unknown}/{@code 0} rather than inventing a value.</p>
 */
@Component
public class AuditSessionFacts {

    private static final String QUERY = "SELECT w.execution_mode AS execution_mode,"
            + " (SELECT COUNT(*) FROM workspace_roots r"
            + " WHERE r.workspace_id = w.id AND r.deleted_at IS NULL) AS root_count"
            + " FROM workspaces w WHERE w.id = ? AND w.deleted_at IS NULL";

    private final JdbcTemplate jdbcTemplate;

    public AuditSessionFacts(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<Facts> load(UUID workspaceId) {
        if (workspaceId == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query(QUERY,
                        (rs, rowNum) -> new Facts(rs.getString("execution_mode"),
                                rs.getInt("root_count")),
                        workspaceId)
                .stream().findFirst();
    }

    public record Facts(String executionMode, int rootCount) {
    }
}
