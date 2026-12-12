package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class AuditWorkspaceAccess {
    private static final String ACTIVE_WORKSPACE_MEMBER = "SELECT 1 FROM workspaces w"
            + " WHERE w.id = ? AND w.deleted_at IS NULL"
            + " AND EXISTS (SELECT 1 FROM grant_preset_bindings b"
            + " JOIN grant_presets r ON r.id = b.role_id"
            + " WHERE b.subject_type = 'user' AND b.subject_id = ?"
            + " AND b.scope_type = 'workspace' AND b.scope_id = w.id"
            + " AND r.name IN ('WS_OWNER', 'WS_EDITOR', 'WS_VIEWER'))"
            + " LIMIT 1";
    private final JdbcTemplate jdbcTemplate;
    public AuditWorkspaceAccess(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }
    public void requireAccessibleWorkspace(String workspaceId, String userId) {
        UUID workspace;
        UUID user;
        try {
            workspace = UUID.fromString(workspaceId);
            user = userId == null ? null : UUID.fromString(userId);
        } catch (IllegalArgumentException malformed) {
            throw notFound();
        }
        if (user == null || jdbcTemplate.query(ACTIVE_WORKSPACE_MEMBER,
                (rs, rowNum) -> true, workspace, user).isEmpty()) {
            throw notFound();
        }
    }
    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                "Workspace not found");
    }
}
