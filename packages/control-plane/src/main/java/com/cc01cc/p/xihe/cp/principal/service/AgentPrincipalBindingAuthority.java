package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class AgentPrincipalBindingAuthority {
    private final RequesterAuthority requesterAuthority;
    private final AgentPrincipalService agentPrincipalService;
    private final AgentPrincipalRepository agentPrincipalRepository;
    public AgentPrincipalBindingAuthority(RequesterAuthority requesterAuthority,
                                          AgentPrincipalService agentPrincipalService,
                                          AgentPrincipalRepository agentPrincipalRepository) {
        this.requesterAuthority = requesterAuthority;
        this.agentPrincipalService = agentPrincipalService;
        this.agentPrincipalRepository = agentPrincipalRepository;
    }
    public record Caller(String actorUserId, UUID actorUuid, UUID principalId, UUID workspaceId,
                         boolean instanceTier) {
        public String auditWorkspaceId() {
            return workspaceId == null ? null : workspaceId.toString();
        }
    }
    public Caller require(String principalIdValue, String workspaceIdValue) {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        UUID actorUuid = parseUuid(actor, "Authentication required");
        UUID principal = parseUuid(principalIdValue, "A valid principal id is required");
        UUID workspace = resolveAuthorizingWorkspace(workspaceIdValue);
        boolean instanceTier = requesterAuthority.holdsActionAtom(
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS);
        boolean workspaceTier = workspace != null && requesterAuthority.holdsActionAtom(actorUuid,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspace);
        if (!instanceTier && !workspaceTier) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_AGENT_PRINCIPALS or MANAGE_WORKSPACE_AGENTS in the authorizing workspace is required");
        }
        if (actorUuid.equals(principal)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "an agent principal cannot administer its own bindings");
        }
        requireVisible(actor, principal, workspace, instanceTier);
        return new Caller(actor, actorUuid, principal, workspace, instanceTier);
    }
    private static UUID resolveAuthorizingWorkspace(String workspaceIdValue) {
        String header = "header".equals(TenantContext.getWorkspaceSource())
                ? TenantContext.getWorkspaceId() : null;
        String query = isBlank(workspaceIdValue) ? null : workspaceIdValue.trim();
        if (header != null && query != null && !header.equalsIgnoreCase(query)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONTEXT_CONFLICT",
                    "X-Workspace-Id conflicts with ?workspaceId; send only one of them");
        }
        String effective = header != null ? header : query;
        return effective == null ? null : parseUuid(effective, "A valid workspaceId is required");
    }
    public boolean canManageWorkspace(UUID actorUuid, UUID workspaceId) {
        return requesterAuthority.holdsActionAtom(actorUuid,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspaceId);
    }
    private void requireVisible(String actor, UUID principal, UUID workspace, boolean instanceTier) {
        if (workspace == null) {
            if (!instanceTier) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "a workspace-scoped authority needs the authorizing workspaceId");
            }
            requireActivePrincipal(principal);
            return;
        }
        boolean visible = agentPrincipalService.listWorkspaceAgents(actor, workspace).stream()
                .anyMatch(view -> principal.equals(view.principalId()))
                || isCreator(principal, actor);
        if (!visible) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    NOT_VISIBLE_DETAIL);
        }
    }
    private static final String NOT_VISIBLE_DETAIL =
            "Agent principal is not visible to you in this workspace - it may exist without being "
                    + "bound here. Bind it first with PUT /api/v1/workspaces/{workspaceId}/agents/"
                    + "{principalId} (that path also requires workspace membership), or ask the "
                    + "principal's creator to bind it. Missing, disabled and not-yet-visible share "
                    + "this 404 on purpose; authority failures are reported separately as 403.";
    private boolean isCreator(UUID principalId, String actor) {
        if (actor == null || actor.isBlank()) {
            return false;
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId).orElse(null);
        return principal != null
                && principal.getCreatedByUserId() != null
                && principal.getCreatedByUserId().equals(actor);
    }
    public AgentPrincipal requireActivePrincipal(UUID principalId) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalBindingAuthority::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw principalNotFound();
        }
        return principal;
    }
    public static UUID parseUuid(Object raw, String message) {
        if (!(raw instanceof String value) || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message, e);
        }
    }
    private static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
