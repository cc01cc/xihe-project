package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * PrincipalReadSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class PrincipalReadSupport {
    private final AgentPrincipalService s;

    PrincipalReadSupport(AgentPrincipalService s) {
        this.s = s;
    }

    public List<AgentPrincipalService.WorkspaceAgentView> listWorkspaceAgents(String actorUserId, UUID workspaceId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);

        java.util.Map<UUID, AgentPrincipalService.WorkspaceAgentView> merged = new java.util.LinkedHashMap<>();
        // One query for the whole list: the role bindings of this workspace, grouped per principal.
        java.util.Map<UUID, List<UUID>> rolesByPrincipal = roleBindingsByPrincipal(workspaceId);
        s.workspaceAgentRepository.findByIdWorkspaceId(workspaceId).stream()
                .map(binding -> s.agentPrincipalRepository.findById(binding.getId().getPrincipalId())
                        .map(principal -> new AgentPrincipalService.WorkspaceAgentView(principal.getId(), principal.getName(),
                                principal.getTemplateId(), s.lifecycle.optionalText(principal.getTemplateSnapshot(), "templateName"),
                                principal.getCreatedAt(), principal.getOrigin(), binding.getPermissionsSnapshot().deepCopy(),
                                true, principal.getDisabledAt() != null,
                                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                                principal.getContextPolicy() == null
                                        ? null : principal.getContextPolicy().deepCopy(),
                                rolesByPrincipal.getOrDefault(principal.getId(), List.of()),
                                binding.getCapSource(),
                                principal.getDefaultModelProvider(),
                                principal.getDefaultModelName()))
                        .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                                "AGENT_PRINCIPAL_INCONSISTENT", "Workspace Agent binding has no principal")))
                .forEach(view -> merged.put(view.principalId(), view));
        // PLAN-0629 (user ruling 2026-11-04): reach is a role binding, not the `scope` field. The
        // list is "bound here" ∪ "bound to a workspace role here"; the legacy scope queries are gone,
        // so a principal shows up only in workspaces it actually holds access to.
        rolesByPrincipal.keySet().stream()
                .filter(principalId -> !merged.containsKey(principalId))
                .map(s.agentPrincipalRepository::findById)
                .flatMap(java.util.Optional::stream)
                .forEach(principal -> merged.put(principal.getId(),
                        unboundView(principal, s.cap.toJson(s.cap.principalEffectiveAtoms(principal.getId(), workspaceId)),
                                rolesByPrincipal.getOrDefault(principal.getId(), List.of()))));
        return merged.values().stream().sorted(AgentPrincipalService.WORKSPACE_AGENT_LIST_ORDER).toList();
    }

    public List<AgentPrincipalService.BindableCandidate> listBindableCandidates(String actorUserId, UUID workspaceId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        // Before ANY repository read of a principal: a missing atom must not leak names.
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);

        Set<UUID> reachable = new LinkedHashSet<>();
        listWorkspaceAgents(actorUserId, workspaceId)
                .forEach(view -> reachable.add(view.principalId()));
        List<AgentPrincipal> pool = s.agentPrincipalRepository.findAllById(
                listPrincipals(actorUserId, null).stream()
                        .map(AgentPrincipalService.AgentPrincipalView::principalId)
                        .toList());
        return pool.stream()
                .filter(principal -> !reachable.contains(principal.getId()))
                .map(this::bindableCandidate)
                .sorted(AgentPrincipalService.BINDABLE_CANDIDATE_ORDER)
                .toList();
    }

    AgentPrincipalService.BindableCandidate bindableCandidate(AgentPrincipal principal) {
        boolean disabled = principal.getDisabledAt() != null;
        String unbindableReason = disabled ? "AGENT_PRINCIPAL_DISABLED" : null;
        return new AgentPrincipalService.BindableCandidate(principal.getId(), principal.getName(),
                principal.getOrigin(),
                disabled, unbindableReason == null, unbindableReason);
    }

    AgentPrincipalService.WorkspaceAgentView unboundView(AgentPrincipal principal, JsonNode cap,
                                           List<UUID> roleIds) {
        return new AgentPrincipalService.WorkspaceAgentView(principal.getId(), principal.getName(), principal.getTemplateId(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "templateName"), principal.getCreatedAt(),
                principal.getOrigin(), cap,
                false, principal.getDisabledAt() != null,
                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                principal.getContextPolicy() == null ? null : principal.getContextPolicy().deepCopy(),
                roleIds,
                // no cap binding ⇒ no stored provenance; the view answers null (bound=false).
                null,
                principal.getDefaultModelProvider(),
                principal.getDefaultModelName());
    }

    java.util.Map<UUID, List<UUID>> roleBindingsByPrincipal(UUID workspaceId) {
        return s.roleBindingRepository
                .findBySubjectTypeAndScopeTypeAndScopeId(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                        "workspace", workspaceId)
                .stream()
                .collect(java.util.stream.Collectors.groupingBy(GrantPresetBinding::getSubjectId,
                        java.util.LinkedHashMap::new,
                        java.util.stream.Collectors.mapping(GrantPresetBinding::getRoleId,
                                java.util.stream.Collectors.toList())));
    }

    public List<AgentPrincipalService.AgentPrincipalView> listPrincipals(String actorUserId, String workspaceIdValue) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        if (workspaceIdValue == null || workspaceIdValue.isBlank()) {
            // The default view is creator-scoped. Visibility only: the management atom still sees
            // everything, and the authorization surface (atoms + memberships + bindings) is unchanged.
            List<AgentPrincipal> visible = s.agentPrincipalRepository.findAll().stream()
                    .filter(principal -> s.lifecycle.holdsAgentPrincipalManagementAtom(actorId)
                            || actorId.equals(principal.getAgentOwnerUserId()))
                    .toList();
            return visible.stream()
                    .map(this::toPrincipalView).toList();
        }
        UUID workspaceId = s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE_CONTEXT");
        return listWorkspaceAgents(actorUserId, workspaceId).stream()
                .map(view -> s.agentPrincipalRepository.findById(view.principalId()))
                .flatMap(java.util.Optional::stream)
                .map(this::toPrincipalView)
                .toList();
    }

    public AgentPrincipalService.AgentPrincipalView getPrincipal(String actorUserId, UUID principalId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId)
                .orElseThrow(PrincipalReadSupport::principalNotFound);
        // The creator column is the default visibility fact — the same branch listPrincipals takes.
        boolean readable = s.lifecycle.holdsAgentPrincipalManagementAtom(actorId)
                || actorId.equals(principal.getAgentOwnerUserId());
        if (!readable) {
            throw principalNotFound();
        }
        return toPrincipalView(principal);
    }

    static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }

    AgentPrincipalService.AgentPrincipalView toPrincipalView(AgentPrincipal principal) {
        return new AgentPrincipalService.AgentPrincipalView(principal.getId(), principal.getName(), principal.getTemplateId(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "templateName"), principal.getCreatedAt(),
                principal.getOrigin(),
                principal.getDefaultModelProvider(),
                principal.getDefaultModelName(),
                principal.getAllowedModels() == null ? null : principal.getAllowedModels().deepCopy(),
                principal.getDisabledAt(),
                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                principal.getContextPolicy() == null ? null : principal.getContextPolicy().deepCopy(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "systemPrompt"),
                principal.isAcceptsDelegation(),
                principal.getDataPartition(),
                principal.getContentVisibilityPolicy());
    }

    public boolean isCreatedBy(UUID principalId, UUID userId) {
        if (principalId == null || userId == null) {
            return false;
        }
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId).orElse(null);
        if (principal == null) {
            return false;
        }
        return principal.getCreatedByUserId() != null
                && principal.getCreatedByUserId().equalsIgnoreCase(userId.toString());
    }
}
