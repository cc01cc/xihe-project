package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.UUID;

@Service
public class AgentAvailabilityGuard {
    private final AgentPrincipalRepository principals;
    private final WorkspaceAgentRepository workspaceAgents;
    private final GrantPresetBindingRepository roleBindings;
    public AgentAvailabilityGuard(AgentPrincipalRepository principals,
                                  WorkspaceAgentRepository workspaceAgents,
                                  GrantPresetBindingRepository roleBindings) {
        this.principals = principals;
        this.workspaceAgents = workspaceAgents;
        this.roleBindings = roleBindings;
    }
    public AgentPrincipal requireActive(UUID principalId) {
        AgentPrincipal principal = principals.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (!isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "AGENT_PRINCIPAL_DISABLED", "Agent principal is disabled");
        }
        return principal;
    }
    public AgentPrincipal requireActiveBinding(UUID principalId, UUID workspaceId) {
        AgentPrincipal principal = requireActive(principalId);
        if (workspaceId != null && !hasWorkspaceReach(principalId, workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Agent principal holds no role binding for this Workspace");
        }
        return principal;
    }
    public boolean isActive(UUID principalId) {
        if (principalId == null) {
            return false;
        }
        return principals.findById(principalId).map(AgentAvailabilityGuard::isActivelyUsable)
                .orElse(false);
    }
    public boolean isActiveBinding(UUID principalId, UUID workspaceId) {
        if (!isActive(principalId)) {
            return false;
        }
        return workspaceId == null || hasWorkspaceReach(principalId, workspaceId);
    }
    public static boolean isActivelyUsable(AgentPrincipal principal) {
        return principal != null && principal.getDisabledAt() == null;
    }
    private boolean hasWorkspaceReach(UUID principalId, UUID workspaceId) {
        if (workspaceAgents.findById(new WorkspaceAgentId(principalId, workspaceId)).isPresent()) {
            return true;
        }
        return roleBindings.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "workspace", workspaceId);
    }
}
