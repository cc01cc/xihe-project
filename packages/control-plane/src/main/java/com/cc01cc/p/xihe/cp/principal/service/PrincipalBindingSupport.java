package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

class PrincipalBindingSupport {
    private final AgentPrincipalService s;
    PrincipalBindingSupport(AgentPrincipalService s) {
        this.s = s;
    }
    public WorkspaceAgent setWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId,
                                          JsonNode requestedPermissions) {
        return upsertWorkspaceCap(actorUserId, workspaceId, principalId, requestedPermissions, true);
    }
    public WorkspaceAgent materializeDefaultWorkspaceAgent(String actorUserId, UUID workspaceId,
                                                          UUID principalId) {
        return upsertWorkspaceCap(actorUserId, workspaceId, principalId, null, false);
    }
    private WorkspaceAgent materializePresetGuardWorkspaceAgent(UUID actorId, UUID workspaceId,
                                                               AgentPrincipal principal) {
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        WorkspaceAgentId bindingId = new WorkspaceAgentId(principal.getId().toString(),
                workspaceId.toString());
        WorkspaceAgent existing = s.workspaceAgentRepository.findById(bindingId).orElse(null);
        if (existing != null) {
            return existing;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> fixedCap =
                s.cap.principalEffectiveAtoms(principal.getId(), workspaceId);
        WorkspaceAgent binding = new WorkspaceAgent(principal.getId().toString(), workspaceId.toString(),
                s.cap.toJson(fixedCap), WorkspaceAgent.CAP_SOURCE_BASELINE);
        WorkspaceAgent saved = s.workspaceAgentRepository.saveAndFlush(binding);
        ObjectNode detail = s.objectMapper.createObjectNode();
        detail.put("authorizationAction", AgentPrincipalService.DEFAULT_MATERIALIZE_SOURCE);
        detail.put("source", AgentPrincipalService.DEFAULT_MATERIALIZE_SOURCE);
        detail.put("principalId", principal.getId().toString());
        detail.put("capSource", WorkspaceAgent.CAP_SOURCE_BASELINE);
        detail.set("permissionsBefore", s.cap.toJson(Set.of()));
        detail.set("permissionsAfter", s.cap.toJson(fixedCap));
        detail.put("fixedCapability", true);
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "workspace_agent_bound", "agent_principal", principal.getId().toString(),
                detail.toString());
        return saved;
    }
    WorkspaceAgent upsertWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId,
                                              JsonNode requestedPermissions, boolean explicitBinding) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        lockInstanceMutex();
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        AgentPrincipal principal = s.lifecycle.requireActivePrincipal(principalId);
        if (!explicitBinding && AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            return materializePresetGuardWorkspaceAgent(actorId, workspaceId, principal);
        }
        s.settings.requireMutableCap(principal);
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        boolean inheritsBaseline = requestedPermissions == null;
        String capSource = inheritsBaseline
                ? WorkspaceAgent.CAP_SOURCE_BASELINE : WorkspaceAgent.CAP_SOURCE_EXPLICIT;
        Set<GrantIntersectionEvaluator.PermissionAtom> cap = inheritsBaseline
                ? s.cap.roleBaselineAtoms(principalId, workspaceId)
                : s.cap.parsePermissions(requestedPermissions);
        Set<GrantIntersectionEvaluator.PermissionAtom> principalPermissions =
                s.cap.principalEffectiveAtoms(principalId, workspaceId);
        if (inheritsBaseline) {
            Set<GrantIntersectionEvaluator.PermissionAtom> inheritedCeiling =
                    new LinkedHashSet<>(principalPermissions);
            inheritedCeiling.addAll(cap);
            principalPermissions = Set.copyOf(inheritedCeiling);
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> actorPermissions = s.evaluator.union(
                s.grantRepository.findScopedGrants(GrantPrincipalPathResolver.USER, actorId,
                        GrantSources.EVALUATION_SOURCES, workspaceId));
        List<String> overPrincipal = s.cap.exceeding(cap, principalPermissions);
        List<String> overActor = List.of();
        if (explicitBinding) {
            Set<GrantIntersectionEvaluator.PermissionAtom> actorComparable = new LinkedHashSet<>(cap);
            Set<String> agentOnlyActions = PermissionAtomCatalog.agentBaselineAtoms();
            actorComparable.removeIf(atom -> agentOnlyActions.contains(atom.actionClass()));
            overActor = s.cap.exceeding(actorComparable, actorPermissions);
        }
        if (!overPrincipal.isEmpty() || !overActor.isEmpty()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PERMISSION_SCOPE_EXCEEDED",
                    "Workspace cap exceeds held permissions: principal-exceeding="
                            + overPrincipal + " actor-exceeding=" + overActor);
        }
        WorkspaceAgentId bindingId = new WorkspaceAgentId(principalId, workspaceId);
        WorkspaceAgent binding = s.workspaceAgentRepository.findById(bindingId).orElse(null);
        boolean created = binding == null;
        Set<GrantIntersectionEvaluator.PermissionAtom> previous = Set.of();
        String previousSource = created ? null : binding.getCapSource();
        if (created) {
            binding = new WorkspaceAgent(principalId.toString(), workspaceId.toString(), s.cap.toJson(cap),
                    capSource);
        } else {
            previous = s.cap.parsePermissions(binding.getPermissionsSnapshot());
            if (previous.equals(cap) && capSource.equals(previousSource)) {
                return binding;
            }
            binding.setPermissionsSnapshot(s.cap.toJson(cap));
            binding.setCapSource(capSource);
        }
        WorkspaceAgent savedBinding = s.workspaceAgentRepository.saveAndFlush(binding);
        ensureWorkspaceRoleBinding(principalId, workspaceId, actorId);
        ObjectNode detail = s.objectMapper.createObjectNode();
        detail.put("authorizationAction",
                explicitBinding ? "MANAGE_WORKSPACE_AGENTS" : AgentPrincipalService.DEFAULT_MATERIALIZE_SOURCE);
        if (!explicitBinding) {
            detail.put("source", AgentPrincipalService.DEFAULT_MATERIALIZE_SOURCE);
        }
        detail.put("principalId", principalId.toString());
        detail.put("capSource", capSource);
        if (previousSource != null) {
            detail.put("capSourceBefore", previousSource);
        }
        detail.set("permissionsBefore", s.cap.toJson(previous));
        detail.set("permissionsAfter", s.cap.toJson(cap));
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                created ? "workspace_agent_bound" : "workspace_agent_cap_updated",
                "agent_principal", principal.getId().toString(), detail.toString());
        return savedBinding;
    }
    public boolean unbindWorkspace(String actorUserId, UUID workspaceId, UUID principalId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        WorkspaceAgent binding = s.workspaceAgentRepository.findById(
                new WorkspaceAgentId(principalId, workspaceId)).orElse(null);
        if (binding == null) {
            return false;
        }
        ObjectNode detail = s.objectMapper.createObjectNode();
        detail.put("authorizationAction", "MANAGE_WORKSPACE_AGENTS");
        detail.put("principalId", principalId.toString());
        detail.set("permissionsBefore", binding.getPermissionsSnapshot().deepCopy());
        s.workspaceAgentRepository.delete(binding);
        revokeWorkspaceRoleBinding(principalId, workspaceId, actorId);
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "workspace_agent_unbound", "agent_principal", principal.getId().toString(), detail.toString());
        return true;
    }
    public boolean isSessionAgentUsable(UUID workspaceId, UUID principalId) {
        if (principalId == null) {
            return false;
        }
        return s.availabilityGuard.isActiveBinding(principalId, workspaceId);
    }
    public void requireActiveWorkspaceBinding(String principalIdValue, String workspaceIdValue) {
        s.cap.resolveCapFor(s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL"),
                s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE"));
    }
    AgentPrincipalService.ActiveWorkspaceBinding requireActiveWorkspaceBinding(UUID principalId, UUID workspaceId) {
        AgentPrincipal principal = s.availabilityGuard.requireActiveBinding(principalId, workspaceId);
        WorkspaceAgent binding = s.workspaceAgentRepository
                .findById(new WorkspaceAgentId(principalId, workspaceId))
                .orElse(null);
        return new AgentPrincipalService.ActiveWorkspaceBinding(principal, binding);
    }
    void ensureWorkspaceRoleBinding(UUID principalId, UUID workspaceId, UUID actorId) {
        if (!s.cap.workspaceRoleIds(principalId, workspaceId).isEmpty()) {
            return;
        }
        GrantPreset defaultRole = s.roleRepository.findByName(AgentPrincipalService.DEFAULT_AGENT_WORKSPACE_ROLE)
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "ROLE_CATALOG_INCONSISTENT",
                        "Seeded role " + AgentPrincipalService.DEFAULT_AGENT_WORKSPACE_ROLE + " is missing"));
        defaultRole = s.roleRepository.findByIdForUpdate(defaultRole.getId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "ROLE_CATALOG_INCONSISTENT",
                        "Seeded role " + AgentPrincipalService.DEFAULT_AGENT_WORKSPACE_ROLE + " vanished under lock"));
        List<String> defaultPresetAtoms = s.rolePermissionRepository.findByIdRoleId(defaultRole.getId())
                .stream().map(row -> row.getId().getActionClass()).toList();
        String forbidden = PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(defaultPresetAtoms);
        if (forbidden != null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "ROLE_NOT_GRANTABLE",
                    "default workspace role carries an atom that cannot be granted to an agent: "
                            + forbidden);
        }
        agentTemplateGrantabilityAs(actorId, new LinkedHashSet<>(defaultPresetAtoms),
                com.cc01cc.p.xihe.cp.policy.AccessScope.workspace(workspaceId));
        GrantPresetBinding row = new GrantPresetBinding(defaultRole.getId(),
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "workspace", workspaceId,
                actorId);
        row.setSeed(true);
        s.roleBindingRepository.save(row);
        s.roleMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorId, workspaceId.toString());
    }
    void revokeWorkspaceRoleBinding(UUID principalId, UUID workspaceId, UUID actorId) {
        List<GrantPresetBinding> rows = s.roleBindingRepository
                .findBySubjectTypeAndScopeTypeAndScopeId(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                        "workspace", workspaceId)
                .stream()
                .filter(row -> principalId.equals(row.getSubjectId()))
                .toList();
        if (rows.isEmpty()) {
            return;
        }
        s.roleBindingRepository.deleteAll(rows);
        s.roleMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorId, workspaceId.toString());
    }
    void bindInstanceRoles(UUID principalId, UUID actorId, List<UUID> roleIds) {
        List<UUID> effective = roleIds == null || roleIds.isEmpty()
                ? List.of(requireRole(AgentPrincipalService.DEFAULT_AGENT_INSTANCE_ROLE).getId())
                : roleIds;
        List<UUID> existing = s.roleBindingRepository
                .findBySubjectTypeAndSubjectIdAndScopeType(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "instance")
                .stream()
                .map(GrantPresetBinding::getRoleId)
                .toList();
        for (UUID roleId : effective) {
            if (existing.contains(roleId)) {
                continue;
            }
            GrantPresetBinding row = new GrantPresetBinding(roleId,
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "instance", null, actorId);
            row.setSeed(true);
            s.roleBindingRepository.save(row);
        }
        s.roleMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorId, null);
    }
    void validateGrantableRoles(UUID actorId, List<UUID> roleIds) {
        List<UUID> effective = roleIds == null || roleIds.isEmpty()
                ? List.of(requireRole(AgentPrincipalService.DEFAULT_AGENT_INSTANCE_ROLE).getId())
                : roleIds;
        if (effective.stream().anyMatch(java.util.Objects::isNull)) {
            throw notGrantable("roleIds must not contain null");
        }
        for (UUID roleId : new java.util.LinkedHashSet<>(
                effective.stream().sorted().toList())) {
            GrantPreset role = s.roleRepository.findByIdForUpdate(roleId)
                    .orElseThrow(() -> notGrantable("roleId is not bindable"));
            List<String> atomNames = roleAtomNames(roleId);
            String forbidden = PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(atomNames);
            if (forbidden != null) {
                throw notGrantable("instance-admin role cannot be bound to an agent principal ("
                        + forbidden + ")");
            }
            agentTemplateGrantabilityAs(actorId, new LinkedHashSet<>(atomNames), AccessScope.instance());
        }
    }
    void grantabilityAs(UUID actorId, Set<String> atoms,
                                com.cc01cc.p.xihe.cp.policy.AccessScope scope) {
        asActor(actorId, () -> s.grantability.assertGrantable(atoms, scope));
    }
    void agentTemplateGrantabilityAs(UUID actorId, Set<String> atoms,
                                             com.cc01cc.p.xihe.cp.policy.AccessScope scope) {
        asActor(actorId, () -> s.grantability.assertAgentTemplateGrantable(atoms, scope));
    }
    void asActor(UUID actorId, Runnable judgement) {
        String previous = TenantContext.getUserId();
        try {
            TenantContext.setUserId(actorId.toString());
            judgement.run();
        } finally {
            if (previous == null || previous.isBlank()) {
                TenantContext.clear();
            } else {
                TenantContext.setUserId(previous);
            }
        }
    }
    List<String> roleAtomNames(UUID roleId) {
        return s.rolePermissionRepository.findByIdRoleId(roleId).stream()
                .map(row -> row.getId().getActionClass())
                .toList();
    }
    GrantPreset requireRole(String name) {
        return s.roleRepository.findByName(name)
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "ROLE_CATALOG_INCONSISTENT", "Seeded role " + name + " is missing"));
    }
    void lockInstanceMutex() {
        s.owners.lockSingleton().orElseGet(() -> s.owners.save(new com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner()));
    }
    static CpApiException notGrantable(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "ROLE_NOT_GRANTABLE", detail);
    }
}
