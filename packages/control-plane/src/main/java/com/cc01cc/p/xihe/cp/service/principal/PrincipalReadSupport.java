package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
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
                                principal.getCreatedAt(), binding.getPermissionsSnapshot().deepCopy(),
                                true, principal.getDisabledAt() != null,
                                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                                principal.getContextPolicy() == null
                                        ? null : principal.getContextPolicy().deepCopy(),
                                rolesByPrincipal.getOrDefault(principal.getId(), List.of()),
                                binding.getCapSource(), binding.isDefault()))
                        .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                                "AGENT_PRINCIPAL_INCONSISTENT", "Workspace Agent binding has no principal")))
                .forEach(view -> merged.put(view.principalId(), view));
        // PLAN-0629 (user ruling 2026-11-04): reach is a role binding, not the `scope` field. The
        // list is "bound here" ∪ "bound to a workspace role here"; the legacy scope queries are gone,
        // so a PERSONAL/INSTANCE principal shows up only in workspaces it actually holds access to.
        rolesByPrincipal.keySet().stream()
                .filter(principalId -> !merged.containsKey(principalId))
                .map(s.agentPrincipalRepository::findById)
                .flatMap(java.util.Optional::stream)
                .forEach(principal -> merged.put(principal.getId(),
                        unboundView(principal, s.cap.toJson(s.cap.principalEffectiveAtoms(principal.getId(), workspaceId)),
                                rolesByPrincipal.getOrDefault(principal.getId(), List.of()))));
        // PLAN-0629 frozen semantics (kept under PLAN-0750 M2): the workspace union is
        // REACH-GATED — bindings ∪ workspace-role reach ∪ the caller's own legacy owner rows.
        // G13=(a) deliberately does NOT relax this arm to created_by: (1) instance principals
        // created by the caller would appear without any reach, and (2) unbind must keep
        // removing the row (RoleBindingIntegrationTest#unbindRevokesImmediately). A user-level
        // row carries no owner, so it is discovered through the personal view
        // (listPrincipals, G13=(a)) and enters a workspace only through the bind surface.
        s.agentPrincipalRepository.findByOwnerUserId(actorId).stream()
                .filter(principal -> !merged.containsKey(principal.getId()))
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
        UUID workspaceDefault = s.binding.workspaceDefaultAgentPrincipalId(workspaceId);
        return pool.stream()
                .filter(principal -> !reachable.contains(principal.getId()))
                .map(principal -> bindableCandidate(actorId, principal, workspaceDefault))
                .sorted(AgentPrincipalService.BINDABLE_CANDIDATE_ORDER)
                .toList();
    }

    AgentPrincipalService.BindableCandidate bindableCandidate(UUID actorId, AgentPrincipal principal, UUID workspaceDefault) {
        boolean disabled = principal.getDisabledAt() != null;
        // Only these two refusals are reachable: the pool can only hold USER-owned rows (INSTANCE rows
        // are dropped by listPrincipals), and V170's cross-axis CHECK forbids a SYSTEM_PRESET origin on
        // a USER-owned row — so requireMutableCap's GUARD_CAP_IMMUTABLE can never apply to a candidate.
        String unbindableReason = disabled
                ? "AGENT_PRINCIPAL_DISABLED"
                : principal.getOwnerUserId() != null && !actorId.equals(principal.getOwnerUserId())
                        ? "AGENT_PRINCIPAL_OWNER_MISMATCH"
                        : null;
        return new AgentPrincipalService.BindableCandidate(principal.getId(), principal.getName(), principal.getOwnership(),
                disabled, principal.getId().equals(workspaceDefault),
                unbindableReason == null, unbindableReason);
    }

    AgentPrincipalService.WorkspaceAgentView unboundView(AgentPrincipal principal, JsonNode cap,
                                           List<UUID> roleIds) {
        return new AgentPrincipalService.WorkspaceAgentView(principal.getId(), principal.getName(), principal.getTemplateId(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "templateName"), principal.getCreatedAt(), cap,
                false, principal.getDisabledAt() != null,
                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                principal.getContextPolicy() == null ? null : principal.getContextPolicy().deepCopy(),
                roleIds,
                // no cap binding ⇒ no stored provenance; the view answers null (bound=false).
                null,
                // task-106: an unbound row can never be the workspace default.
                false);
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
            // PLAN-0750 M2 (G13=(a)): the personal view filters on created_by_user_id = self —
            // user-level principals carry no owner_user_id (G2=(b)), so the creator's visibility
            // rides on the audit creator column. Visibility only: the management atom still sees
            // everything, and the authorization surface (atoms + bindings) is unchanged.
            List<AgentPrincipal> visible = s.lifecycle.holdsAgentPrincipalManagementAtom(actorId)
                    ? s.agentPrincipalRepository.findAll()
                    : s.agentPrincipalRepository.findByCreatedByUserId(actorId.toString());
            // task-173 / D-1540 ①: the user prefix never lists an INSTANCE-owned row. "You can see it
            // but the buttons do nothing" is worse than not seeing it — the instance prefix is the
            // surface for those rows.
            return visible.stream()
                    .filter(principal -> !principal.isInstanceOwned())
                    .map(this::toPrincipalView).toList();
        }
        UUID workspaceId = s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE_CONTEXT");
        return listWorkspaceAgents(actorUserId, workspaceId).stream()
                .map(view -> s.agentPrincipalRepository.findById(view.principalId()))
                .flatMap(java.util.Optional::stream)
                // task-173 / D-1540 ①: same exclusion on the workspace branch.
                .filter(principal -> !principal.isInstanceOwned())
                .map(this::toPrincipalView)
                .toList();
    }

    public AgentPrincipalService.AgentPrincipalView getPrincipal(String actorUserId, UUID principalId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId)
                .orElseThrow(PrincipalReadSupport::principalNotFound);
        // task-173 / D-1540 ①: the user prefix never answers an INSTANCE-owned row.
        if (principal.isInstanceOwned()) {
            throw principalNotFound();
        }
        // PLAN-0750 M2 (G13=(a)): user-level rows carry no owner_user_id, so the creator column is the
        // visibility fact — the same branch listPrincipals takes (findByCreatedByUserId).
        boolean readable = s.lifecycle.holdsAgentPrincipalManagementAtom(actorId)
                || actorId.toString().equals(principal.getCreatedByUserId());
        if (!readable) {
            throw principalNotFound();
        }
        return toPrincipalView(principal);
    }

    static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }

    public List<AgentPrincipalService.AgentPrincipalView> listInstancePrincipals() {
        // task-173 (V170): the filter #40 was waiting for. Only platform agents answer here; a
        // user-created principal is not part of "what this deployment installed".
        return s.agentPrincipalRepository.findAll().stream()
                .filter(AgentPrincipal::isInstanceOwned)
                .map(this::toPrincipalView).toList();
    }

    AgentPrincipalService.AgentPrincipalView toPrincipalView(AgentPrincipal principal) {
        return new AgentPrincipalService.AgentPrincipalView(principal.getId(), principal.getName(), principal.getTemplateId(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "templateName"), principal.getCreatedAt(),
                principal.getOwnerUserId(), principal.getOwnership(),
                principal.getDefaultModelProvider(),
                principal.getDefaultModelName(),
                principal.getAllowedModels() == null ? null : principal.getAllowedModels().deepCopy(),
                principal.getDisabledAt(),
                principal.getHooks() == null ? null : principal.getHooks().deepCopy(),
                principal.getContextPolicy() == null ? null : principal.getContextPolicy().deepCopy(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "systemPrompt"));
    }

    public boolean isOwnedBy(UUID principalId, UUID userId) {
        if (principalId == null || userId == null) {
            return false;
        }
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId).orElse(null);
        if (principal == null) {
            return false;
        }
        if (userId.equals(principal.getOwnerUserId())) {
            return true;
        }
        return principal.getCreatedByUserId() != null
                && principal.getCreatedByUserId().equalsIgnoreCase(userId.toString());
    }
}
