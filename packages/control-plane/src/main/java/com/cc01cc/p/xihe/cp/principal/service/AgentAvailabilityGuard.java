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

/**
 * D-2002: the single "may this Agent act now?" admission.
 *
 * <p>{@code AgentPrincipalService#requireActivePrincipal} predated this card and only checked
 * {@code disabled_at}; lifecycle disable also has to stop every runtime side effect. Every new
 * admission site calls this guard, while the existing service delegate stays for compatibility.
 */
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

    /**
     * Same admission plus the workspace reach check. A workspace-scoped caller may only act on an
     * Agent that is either explicitly bound to that workspace or holds a workspace role binding.
     * Instance-scope callers pass {@code workspaceId=null} and keep the principal-only rule.
     */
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

    /**
     * The one predicate for admission sites that already hold the row (projections, entity
     * lookups). It is deliberately the same rule as {@link #requireActive(UUID)}; keeping a
     * second local {@code disabledAt != null} test is what lets a new face drift.
     */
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
