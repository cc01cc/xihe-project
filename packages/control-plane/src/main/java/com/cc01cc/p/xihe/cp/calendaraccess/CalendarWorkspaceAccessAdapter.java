package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.calendar.CalendarWorkspaceAccess;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Composition adapter: calendar owns the port, workspace supplies the facts. */
@Component
public class CalendarWorkspaceAccessAdapter implements CalendarWorkspaceAccess {

    private final WorkspaceService workspaces;
    private final WorkspaceAgentRepository workspaceAgents;

    public CalendarWorkspaceAccessAdapter(WorkspaceService workspaces,
                                          WorkspaceAgentRepository workspaceAgents) {
        this.workspaces = workspaces;
        this.workspaceAgents = workspaceAgents;
    }

    @Override
    public void requireAccessible(UUID workspaceId, UUID userId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
    }

    @Override
    public boolean isMember(UUID workspaceId, UUID userId) {
        return workspaceId != null && userId != null
                && workspaces.isWorkspaceMember(workspaceId.toString(), userId.toString());
    }

    @Override
    public boolean isAgentBound(UUID workspaceId, UUID agentPrincipalId) {
        return workspaceAgents.findById(new WorkspaceAgentId(agentPrincipalId, workspaceId))
                .isPresent();
    }
}
