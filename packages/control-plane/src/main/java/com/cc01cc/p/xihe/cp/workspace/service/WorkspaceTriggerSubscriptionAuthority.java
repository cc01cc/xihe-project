package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionAuthorityPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Workspace-owned authority adapter for trigger subscription management. */
@Component
public class WorkspaceTriggerSubscriptionAuthority implements TriggerSubscriptionAuthorityPort {

    private final WorkspaceService workspaces;
    private final RequesterAuthority requesterAuthority;
    private final JdbcTemplate jdbc;

    public WorkspaceTriggerSubscriptionAuthority(WorkspaceService workspaces,
                                                 RequesterAuthority requesterAuthority,
                                                 JdbcTemplate jdbc) {
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
        this.jdbc = jdbc;
    }

    @Override
    public void requireWorkspace(UUID workspaceId, UUID callerId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
    }

    @Override
    public boolean canSelfManage(UUID callerId, UUID workspaceId) {
        return requesterAuthority.holdsActionAtom(
                callerId, ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE, workspaceId);
    }

    @Override
    public boolean canManage(UUID callerId, UUID workspaceId) {
        return requesterAuthority.holdsActionAtom(
                callerId, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE, workspaceId);
    }

    @Override
    public boolean activeAgent(UUID workspaceId, UUID ownerId) {
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM workspace_agents wa
                    JOIN agent_principals ap ON ap.id = wa.principal_id
                    WHERE wa.workspace_id = ? AND wa.principal_id = ? AND ap.disabled_at IS NULL
                )
                """, Boolean.class, workspaceId, ownerId);
        return Boolean.TRUE.equals(active);
    }
}
