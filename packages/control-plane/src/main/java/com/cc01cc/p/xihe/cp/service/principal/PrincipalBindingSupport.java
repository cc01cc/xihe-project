package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * PrincipalBindingSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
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

    WorkspaceAgent upsertWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId,
                                              JsonNode requestedPermissions, boolean ownerOnlyBinding) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        // D-180 锁序：mutex 先于默认角色行锁与 binding/principal 写入（同 create）。
        lockInstanceMutex();
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        AgentPrincipal principal = s.lifecycle.requireActivePrincipal(principalId);
        // D25-02: a preset guard cap is fixed at the input side — the write side refuses.
        // Placed before the management check: the immutability is a property of the
        // TARGET principal, not of the actor's rights (origin is already member-visible).
        // resolveCapFor stays the single entry, untouched.
        s.settings.requireMutableCap(principal);
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        if (ownerOnlyBinding) {
            s.lifecycle.requireBindingAuthority(actorId, principal);
        } else if (!s.lifecycle.isVisibleToCreator(actorId, principal)) {
            return null;
        }

        boolean inheritsBaseline = requestedPermissions == null;
        String capSource = inheritsBaseline
                ? WorkspaceAgent.CAP_SOURCE_BASELINE : WorkspaceAgent.CAP_SOURCE_EXPLICIT;
        Set<GrantIntersectionEvaluator.PermissionAtom> cap = inheritsBaseline
                ? s.cap.roleBaselineAtoms(principalId, workspaceId)
                : s.cap.parsePermissions(requestedPermissions);
        // D-174 + PLAN-0673 D-180: BOTH sides evaluate in the TARGET workspace (instance rows
        // participate everywhere, a workspace row only for its own workspace) — the pre-fix
        // unscoped reads let A's workspace-A write reach into workspace B.
        Set<GrantIntersectionEvaluator.PermissionAtom> principalPermissions =
                s.cap.principalEffectiveAtoms(principalId, workspaceId);
        if (inheritsBaseline) {
            // D-1109: the baseline is read from the role the structural binding is about to
            // materialize, so it is inside the principal's ceiling by construction. Union it in
            // rather than skipping the gate: the ceiling stays "what this principal will hold",
            // and only the inherited path can reach these atoms (an explicit cap still answers to
            // the pre-write set, D-1096).
            Set<GrantIntersectionEvaluator.PermissionAtom> inheritedCeiling =
                    new LinkedHashSet<>(principalPermissions);
            inheritedCeiling.addAll(cap);
            principalPermissions = Set.copyOf(inheritedCeiling);
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> actorPermissions = s.evaluator.union(
                s.grantRepository.findScopedGrants(GrantPrincipalPathResolver.USER, actorId,
                        GrantSources.EVALUATION_SOURCES, workspaceId));
        List<String> overPrincipal = s.cap.exceeding(cap, principalPermissions);
        // task-1004 / D-1935: `action:clone` is an **agent-only** default. AGENT_BASE_ATOMS carries
        // it (an agent may derive a second instance of itself) while human presets deliberately never
        // do, so the caller-subset rule (D-160) cannot demand it from a human actor — otherwise no
        // owner could ever raise an inherited cap. The principal side above still enforces the
        // agent's own ceiling, and every other atom stays subject to the actor check.
        // task-1004 / D-1935: `action:clone` is an **agent-only** default. AGENT_BASE_ATOMS carries
        // it (an agent may derive a second instance of itself) while human presets deliberately never
        // do, so the caller-subset rule (D-160) cannot demand it from a human actor — otherwise no
        // owner could ever raise an inherited cap. The principal side above still enforces the
        // agent's own ceiling, and every other atom stays subject to the actor check.
        //
        // task-1015: the default-materialize path is a SYSTEM write of the upper layer's roster, not
        // the creator granting someone atoms it holds. Keeping the D-160 caller-subset rule there made
        // every non-owner creator lose its defaults to agent-only baseline atoms (observed:
        // action:network@*), so only the principal ceiling is evaluated on that path. The manual face
        // below still enforces both ceilings.
        List<String> overActor = List.of();
        if (ownerOnlyBinding) {
            Set<GrantIntersectionEvaluator.PermissionAtom> actorComparable = new LinkedHashSet<>(cap);
            String cloneAtom = com.cc01cc.p.xihe.cp.policy.AtomNames.action(ToolFaceRegistry.ACTION_CLONE);
            actorComparable.removeIf(atom -> cloneAtom.equals(atom.actionClass()));
            overActor = s.cap.exceeding(actorComparable, actorPermissions);
        }
        if (!overPrincipal.isEmpty() || !overActor.isEmpty()) {
            // D-160 ③: the refusal names the exceeding atoms per side, in the 409 naming style
            // (atom@resource) — the grantor must already hold every atom it raises the cap to.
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
            // D-1109 guard 1: the same atom set under a different provenance is still a state
            // change (explicit -> baseline), otherwise "inherit" would leave no audit trace at all.
            if (previous.equals(cap) && capSource.equals(previousSource)) {
                return binding;
            }
            binding.setPermissionsSnapshot(s.cap.toJson(cap));
            binding.setCapSource(capSource);
        }

        WorkspaceAgent savedBinding = s.workspaceAgentRepository.saveAndFlush(binding);
        // PLAN-0629: a binding materializes into a workspace role binding, so reachability has one
        // source of truth. Idempotent; the existing materializer writes the `source='assigned'` grants.
        ensureWorkspaceRoleBinding(principalId, workspaceId, actorId);
        ObjectNode detail = s.objectMapper.createObjectNode();
        detail.put("authorizationAction",
                ownerOnlyBinding ? "MANAGE_WORKSPACE_AGENTS" : AgentPrincipalService.DEFAULT_MATERIALIZE_SOURCE);
        if (!ownerOnlyBinding) {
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
        // task-106: an unbound row cannot stay the workspace default — the fallback chain would keep
        // resolving a principal that no longer has a binding. The clear is recorded on its own so the
        // two durable facts stay separable in the audit trail.
        boolean wasDefault = binding.isDefault();
        s.workspaceAgentRepository.delete(binding);
        // PLAN-0629: revoking the binding revokes the role binding too — otherwise the read path
        // would keep reporting reach for a principal that was just unbound.
        revokeWorkspaceRoleBinding(principalId, workspaceId, actorId);
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "workspace_agent_unbound", "agent_principal", principal.getId().toString(), detail.toString());
        if (wasDefault) {
            s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                    "workspace_agent_default_cleared", "agent_principal", principalId.toString(),
                    s.lifecycle.defaultDetail(principalId));
        }
        return true;
    }

    public UUID setWorkspaceDefaultAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        lockInstanceMutex();
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        AgentPrincipal principal = s.lifecycle.requireActivePrincipal(principalId);
        s.lifecycle.requireBindingAuthority(actorId, principal);
        WorkspaceAgent binding = s.workspaceAgentRepository
                .findByIdForUpdate(new WorkspaceAgentId(principalId, workspaceId))
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_NOT_BOUND",
                        "Agent principal is not bound to this workspace; bind it before marking it the default"));
        UUID previous = workspaceDefaultAgentPrincipalId(workspaceId);
        if (binding.isDefault()) {
            return previous;
        }
        s.workspaceAgentRepository.clearDefault(workspaceId);
        s.workspaceAgentRepository.markDefault(workspaceId, principalId);
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "workspace_agent_default_changed", "agent_principal", principalId.toString(),
                "principalId=" + AuditLogger.escapeField(principalId.toString())
                        + ";from=" + AuditLogger.escapeField(previous == null ? null : previous.toString())
                        + ";to=" + AuditLogger.escapeField(principalId.toString()));
        return previous;
    }

    public UUID clearWorkspaceDefaultAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        lockInstanceMutex();
        s.workspaceService.requireActiveWorkspace(workspaceId.toString());
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        s.lifecycle.requireWorkspaceAgentManagement(actorId, workspaceId);
        AgentPrincipal principal = s.lifecycle.requireActivePrincipal(principalId);
        s.lifecycle.requireBindingAuthority(actorId, principal);
        WorkspaceAgent binding = s.workspaceAgentRepository
                .findByIdForUpdate(new WorkspaceAgentId(principalId, workspaceId))
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_NOT_BOUND",
                        "Agent principal is not bound to this workspace; bind it before clearing the default"));
        if (!binding.isDefault()) {
            return null;
        }
        s.workspaceAgentRepository.clearDefault(workspaceId);
        s.auditLogger.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "workspace_agent_default_cleared", "agent_principal", principalId.toString(),
                s.lifecycle.defaultDetail(principalId));
        return principalId;
    }

    public UUID workspaceDefaultAgentPrincipalId(UUID workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        return s.workspaceAgentRepository.findByIdWorkspaceIdAndIsDefaultTrue(workspaceId)
                .map(row -> row.getId().getPrincipalId())
                .orElse(null);
    }

    public boolean isSessionAgentUsable(UUID workspaceId, UUID principalId) {
        if (principalId == null) {
            return false;
        }
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId).orElse(null);
        if (principal == null || principal.getDisabledAt() != null) {
            return false;
        }
        return workspaceId == null
                || s.workspaceAgentRepository.findById(new WorkspaceAgentId(principalId, workspaceId)).isPresent();
    }

    public void requireActiveWorkspaceBinding(String principalIdValue, String workspaceIdValue) {
        s.cap.resolveCapFor(s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL"),
                s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE"));
    }

    AgentPrincipalService.ActiveWorkspaceBinding requireActiveWorkspaceBinding(UUID principalId, UUID workspaceId) {
        AgentPrincipal principal = s.lifecycle.requireActivePrincipal(principalId);
        WorkspaceAgent binding = s.workspaceAgentRepository
                .findById(new WorkspaceAgentId(principalId, workspaceId))
                .orElse(null);
        // task-58: existence probe, not "list the whole workspace then contains" (see
        // GrantPresetBindingRepository#existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId).
        if (binding == null && !s.roleBindingRepository.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "workspace", workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Agent principal holds no role binding for this Workspace");
        }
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
        // D-180 锁序：role 行锁在 mutex 之后（上层已取），写入前持锁防并发改原子（TOCTOU）。
        defaultRole = s.roleRepository.findByIdForUpdate(defaultRole.getId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "ROLE_CATALOG_INCONSISTENT",
                        "Seeded role " + AgentPrincipalService.DEFAULT_AGENT_WORKSPACE_ROLE + " vanished under lock"));
        // D-180: the structural default binding must still clear BOTH gates before any write —
        // ① the agent-principal forbidden hard gate (GRANT_ANY_ATOM bypass never skips it) and
        // ② the task-971 agent-template judgement in the TARGET scope (agent-bindable atoms +
        //    the grantor's MANAGE_WORKSPACE_AGENTS / N1 authority) — not the human subset rule,
        //    because the grantor instantiates a managed template rather than granting an atom.
        //    A refusal throws inside the transaction ⇒ binding/workspace_agents/grants stay at
        //    zero rows (403 grantor gate — never the cap's 409).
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
        // Lead ruling 2026-11-05: workspace-binding default grant ⇒ seed binding (immutable).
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

    void bindInstanceRoles(UUID principalId, UUID actorId, List<UUID> roleIds) {        List<UUID> effective = roleIds == null || roleIds.isEmpty()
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
            // Lead ruling 2026-11-05: this is the creation-time DEFAULT grant ⇒ seed binding
            // (immutable via ROLE_BINDING_IMMUTABLE). API bindings created later stay deletable.
            GrantPresetBinding row = new GrantPresetBinding(roleId,
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "instance", null, actorId);
            row.setSeed(true);
            s.roleBindingRepository.save(row);
        }
        s.roleMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorId, null);
    }

    void validateGrantableRoles(UUID actorId, List<UUID> roleIds) {
        // D-180: ids null-checked first, then locked in STABLE (sorted) order — the mutex comes
        // from the create entry, so the order is mutex → role rows → principal/binding writes.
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
            // task-971: agent-template judgement at the INSTANCE target scope — agent-bindable atoms
            // + the actor's agent-tier authority, not the human subset rule (see the method javadoc).
            agentTemplateGrantabilityAs(actorId, new LinkedHashSet<>(atomNames),
                    com.cc01cc.p.xihe.cp.policy.AccessScope.instance());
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
        s.owners.lockSingleton().orElseGet(() -> s.owners.save(new com.cc01cc.p.xihe.cp.entity.InstanceOwner()));
    }

    static CpApiException notGrantable(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "ROLE_NOT_GRANTABLE", detail);
    }
}
