package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomLabels;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.GrantabilityGuard;
import com.cc01cc.p.xihe.cp.policy.AgentBindingAtomPolicy;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * PLAN-0667 M1: the agent-principal <b>role binding</b> surface.
 *
 * <p>Why a service of its own instead of widening {@code BindingAdminService}: the user binding
 * surface (PLAN-0610) is a full-replacement set operation with owner/last-super-admin invariants
 * that say nothing about an agent principal. This surface is a small row-level CRUD whose whole
 * contract is "one binding in, one materialization out", so the two are kept apart (design D1(b);
 * {@code BindingController} stays user-only and unchanged).</p>
 *
 * <p>Invariants enforced here, not in the controller:</p>
 * <ol>
 *   <li><b>Forbidden atoms</b> — a role carrying any atom of
 *       {@link PermissionAtomCatalog#agentPrincipalForbiddenAtoms()} is refused with
 *       {@code 409 AGENT_PRINCIPAL_FORBIDDEN_ATOMS}; the detail lists atom <em>names</em> only
 *       (never resources). The list is consumed from the catalog, never copied (T0.4).</li>
 *   <li><b>Seed roles are immutable</b> — deleting a binding whose role has {@code is_system=true}
 *       answers {@code 409 ROLE_BINDING_IMMUTABLE}, because such a binding is part of the agent's
 *       baseline capability.</li>
 *   <li><b>No duplicate rows</b> — the same (role, principal, scope) answers
 *       {@code 409 ROLE_BINDING_EXISTS} before the unique key would surface as a 500.</li>
 *   <li><b>Immediate effect</b> — every write calls {@link PresetGrantMaterializer#materializeSubject}
 *       <b>in the same transaction</b>, so the agent's next session already evaluates the new
 *       grants. This is the property M4 checks on the real stack; it is asserted here first
 *       (integration test), because "materialization latency" is exactly the kind of bug that only
 *       shows up hours later otherwise.</li>
 * </ol>
 */
@Service
public class AgentPrincipalPresetBindingService {

    private static final Logger logger = LoggerFactory.getLogger(AgentPrincipalPresetBindingService.class);

    static final String RESOURCE_TYPE = "role_binding";
    static final String AUDIT_BIND = "agent_principal_role_bind";
    static final String AUDIT_UNBIND = "agent_principal_role_unbind";
    /**
     * The list never dumps the whole permission surface: {@code atoms} carries at most this many
     * localized labels while {@code atomCount} carries the real size (Lead ruling 2026-11-05: the UI
     * shows the first three plus "共 N 个"; the panel must not become a permission catalogue).
     */
    static final int ATOM_SUMMARY_LIMIT = 12;

    private final GrantPresetBindingRepository bindings;
    private final GrantPresetRepository roles;
    private final GrantPresetAtomRepository permissions;
    private final AgentPrincipalRepository principals;
    private final WorkspaceRepository workspaces;
    private final PresetGrantMaterializer materializer;
    private final AuditLogger audit;
    private final GrantabilityGuard grantability;
    private final AgentBindingAtomPolicy atomPolicy;
    private final InstanceOwnerRepository owners;

    public AgentPrincipalPresetBindingService(GrantPresetBindingRepository bindings,
                                            GrantPresetRepository roles,
                                            GrantPresetAtomRepository permissions,
                                            AgentPrincipalRepository principals,
                                            WorkspaceRepository workspaces,
                                            PresetGrantMaterializer materializer,
                                            AuditLogger audit,
                                            GrantabilityGuard grantability,
                                            AgentBindingAtomPolicy atomPolicy,
                                            InstanceOwnerRepository owners) {
        this.bindings = bindings;
        this.roles = roles;
        this.permissions = permissions;
        this.principals = principals;
        this.workspaces = workspaces;
        this.materializer = materializer;
        this.audit = audit;
        this.grantability = grantability;
        this.atomPolicy = atomPolicy;
        this.owners = owners;
    }

    /**
     * One binding as the API shows it.
     *
     * <p>{@code atoms} are <b>localized short labels</b> (from {@link PermissionAtomLabels}) of the
     * role's derived atoms, capped at {@link #ATOM_SUMMARY_LIMIT}; {@code atomCount} is the real
     * distinct count. Both are needed: labels alone would let the list grow into a full permission
     * dump, a count alone would tell the user nothing about what the role can do.</p>
     */
    public record AgentRoleBindingView(UUID bindingId, UUID principalId, UUID roleId, String name,
                                       String displayName, String description, String scopeType,
                                       UUID scopeId, String scopeName, boolean isSeed, int atomCount,
                                       List<String> atoms, UUID grantedBy, Instant grantedAt) {
    }

    @Transactional(readOnly = true)
    public List<AgentRoleBindingView> list(UUID principalId, String locale) {
        return viewOf(bindings.findBySubjectTypeAndSubjectId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId), locale);
    }

    /**
     * Bind one role to one agent principal and materialize the subject in the same transaction.
     *
     * <p>PLAN-0667 addendum (Lead ruling 2026-11-05, real-stack gap 2): the request body carries only
     * {@code roleId}; the <b>scope is derived server-side from the authorization context</b> —
     * a workspace context means workspace scope, no context means the instance scope (which needs the
     * instance-tier atom). Letting the client send {@code scopeType}/{@code scopeId} would hand the
     * authorization semantics to the caller: the same role id could be bound at a scope the caller is
     * not allowed to write. Role definitions are instance-wide, so the role row itself carries no
     * scope to copy (see {@link com.cc01cc.p.xihe.cp.policy.entity.GrantPreset}).</p>
     *
     * @param authWorkspaceId the optional {@code ?workspaceId=} authorization context; when present it
     *                        is also the derived binding scope, when absent the binding is instance-scoped.
     */
    @Transactional
    public AgentRoleBindingView bind(UUID principalId, UUID roleId, UUID actorUserId,
                                     UUID authWorkspaceId, boolean instanceTier,
                                     java.util.function.Predicate<UUID> canManageWorkspace,
                                     String locale) {
        owners.lockSingleton().orElseGet(() -> owners.save(new InstanceOwner()));
        GrantPreset role = roles.findByIdForUpdate(roleId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND", "Role not found"));
        // Forbidden atoms and the exact credential resource rule first: 409 must not depend on
        // which scope the caller can authorize.
        atomPolicy.assertAgentBindable(roleId);
        AccessScope scope = deriveScope(authWorkspaceId, instanceTier, canManageWorkspace);
        String auditWorkspaceId = scope.id() == null ? null : scope.id().toString();
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .filter(found -> found.getDisabledAt() == null)
                .orElseThrow(AgentPrincipalPresetBindingService::principalNotFound);
        atomPolicy.assertWithinCap(principal.getId(), roleId, scope.id());
        // task-971: binding a role to an agent principal is agent-template materialization, not a
        // human grant — the judge is "may an agent hold these atoms + may the caller administer this
        // agent tier", never the human subset rule (an agent preset deliberately carries
        // action:clone, which the caller does not hold). The forbidden-atoms 409 already ran above.
        grantability.assertAgentTemplateGrantable(permissions.findByIdRoleId(roleId).stream()
                .map(GrantPresetAtom::actionClass)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new)),
                scope);
        boolean duplicate = bindings.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId).stream()
                .anyMatch(row -> roleId.equals(row.getRoleId())
                        && scope.type().equals(row.getScopeType())
                        && Objects.equals(scope.id(), row.getScopeId()));
        if (duplicate) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_EXISTS",
                    "this agent principal already has that role binding in that scope");
        }
        GrantPresetBinding row = new GrantPresetBinding(roleId,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, scope.type(), scope.id(), actorUserId);
        row.setId(UUID.randomUUID());
        row.setGrantedAt(Instant.now());
        // Lead ruling 2026-11-05: a binding created through this API is a user choice — deletable
        // even when the role itself is a system role. Immutability belongs to seed/default rows.
        row.setSeed(false);
        GrantPresetBinding saved = bindings.saveAndFlush(row);

        materializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorUserId, auditWorkspaceId);
        audit.recordDurableChange(actorUserId.toString(), auditWorkspaceId, AUDIT_BIND, RESOURCE_TYPE,
                saved.getId().toString(), auditDetail(roleId, saved.getId(), principalId, "bound"));
        logger.info("[POLICY] event=agent_principal_role_bind principalId={} roleId={} scope={}:{} actor={}",
                principalId, roleId, scope.type(), scope.id(), actorUserId);
        return viewOf(saved, role, locale);
    }

    /**
     * Unbind one row. The caller's workspace right is resolved <b>from the row's own scope</b>
     * ({@code canManageWorkspace}), because a blanket "manages every workspace" flag passed from the
     * controller would let any workspace manager delete another workspace's binding.
     */
    @Transactional
    public void unbind(UUID principalId, UUID bindingId, UUID actorUserId, String auditWorkspaceId,
                       boolean instanceTier, java.util.function.Predicate<UUID> canManageWorkspace) {
        GrantPresetBinding peek = bindings.findById(bindingId)
                .filter(candidate -> GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(
                        candidate.getSubjectType()))
                .filter(candidate -> principalId.equals(candidate.getSubjectId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_BINDING_NOT_FOUND",
                        "Role binding not found"));
        // PLAN-0673 M1 lock protocol: unbind takes the SAME locks in the SAME order as bind and as
        // GrantPresetAdminService.update — instance mutex → role row — so a role definition change and a
        // binding write cannot interleave (TOCTOU on the atoms read for materialisation).
        owners.lockSingleton().orElseGet(() -> owners.save(new InstanceOwner()));
        roles.findByIdForUpdate(peek.getRoleId()).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND", "Role not found"));
        // Re-read under the role lock: a concurrent unbind of the same row may have committed
        // between the peek and the lock, and deleting a stale entity would be a silent no-op.
        GrantPresetBinding row = bindings.findById(bindingId)
                .filter(candidate -> GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(
                        candidate.getSubjectType()))
                .filter(candidate -> principalId.equals(candidate.getSubjectId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_BINDING_NOT_FOUND",
                        "Role binding not found"));
        if (AccessScope.WORKSPACE.equals(row.getScopeType()) && !instanceTier
                && (row.getScopeId() == null || !canManageWorkspace.test(row.getScopeId()))) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_WORKSPACE_AGENTS is required in this binding's workspace");
        }
        // Lead ruling 2026-11-05: immutability is a row property (seed/default binding), NOT
        // roles.is_system — a user-created binding of WS_EDITOR/AGENT_DELEGATOR must be deletable,
        // otherwise binding the most useful roles becomes a one-way door.
        if (row.isSeed()) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_IMMUTABLE",
                    "a seed binding (created by default grants) cannot be removed from an agent principal");
        }
        bindings.delete(row);
        bindings.flush();
        String rowWorkspaceId = AccessScope.WORKSPACE.equals(row.getScopeType()) && row.getScopeId() != null
                ? row.getScopeId().toString() : auditWorkspaceId;
        materializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                actorUserId, rowWorkspaceId);
        audit.recordDurableChange(actorUserId.toString(), rowWorkspaceId, AUDIT_UNBIND, RESOURCE_TYPE,
                bindingId.toString(), auditDetail(row.getRoleId(), bindingId, principalId, "unbound"));
        logger.info("[POLICY] event=agent_principal_role_unbind principalId={} bindingId={} actor={}",
                principalId, bindingId, actorUserId);
    }

    /** The principal must exist and be enabled; a disabled/missing one answers one stable 404. */
    public AgentPrincipal requirePrincipal(UUID principalId) {
        AgentPrincipal principal = principals.findById(principalId)
                .orElseThrow(AgentPrincipalPresetBindingService::principalNotFound);
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw principalNotFound();
        }
        return principal;
    }

    /** Workspace existence check for a workspace-scoped binding (404 before any write). */
    public void requireWorkspace(UUID workspaceId) {
        if (workspaces.findById(workspaceId).isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found");
        }
    }

    /**
     * The server-owned scope decision (gap 2). A workspace context means workspace scope; without it
     * the binding is instance-scoped and therefore needs the instance-tier atom. The caller never
     * supplies a scope, so no client can move a binding into a workspace it cannot manage.
     */
    private AccessScope deriveScope(UUID authWorkspaceId, boolean instanceTier,
                                    java.util.function.Predicate<UUID> canManageWorkspace) {
        if (authWorkspaceId == null) {
            if (!instanceTier) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "binding at the instance scope requires MANAGE_AGENT_PRINCIPALS");
            }
            return AccessScope.instance();
        }
        if (!instanceTier && !canManageWorkspace.test(authWorkspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_WORKSPACE_AGENTS in the authorizing workspace is required");
        }
        requireWorkspace(authWorkspaceId);
        return AccessScope.workspace(authWorkspaceId);
    }

    private static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }

    private List<AgentRoleBindingView> viewOf(List<GrantPresetBinding> rows, String locale) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, GrantPreset> byId = new LinkedHashMap<>();
        for (GrantPreset role : roles.findAllById(rows.stream().map(GrantPresetBinding::getRoleId).toList())) {
            byId.put(role.getId(), role);
        }
        List<AgentRoleBindingView> views = new ArrayList<>(rows.size());
        for (GrantPresetBinding row : rows) {
            GrantPreset role = byId.get(row.getRoleId());
            if (role != null) {
                views.add(viewOf(row, role, locale));
            }
        }
        return views;
    }

    private AgentRoleBindingView viewOf(GrantPresetBinding row, GrantPreset role, String locale) {
        List<String> atomNames = new ArrayList<>();
        for (GrantPresetAtom permission : permissions.findByIdRoleId(role.getId())) {
            if (permission.actionClass() != null && !atomNames.contains(permission.actionClass())) {
                atomNames.add(permission.actionClass());
            }
        }
        atomNames.sort(String::compareTo);
        int atomCount = atomNames.size();
        List<String> summary = new ArrayList<>();
        for (String atom : atomNames) {
            if (summary.size() >= ATOM_SUMMARY_LIMIT) {
                break;
            }
            summary.add(PermissionAtomLabels.label(atom, locale));
        }
        String scopeName = AccessScope.WORKSPACE.equals(row.getScopeType()) && row.getScopeId() != null
                ? workspaces.findById(row.getScopeId()).map(workspace -> workspace.getName()).orElse(null)
                : null;
        return new AgentRoleBindingView(row.getId(), row.getSubjectId(), row.getRoleId(), role.getName(),
                role.getDisplayName(), role.getDescription(), row.getScopeType(), row.getScopeId(),
                scopeName, row.isSeed(), atomCount, List.copyOf(summary), row.getGrantedBy(),
                row.getGrantedAt());
    }

    private static String auditDetail(UUID roleId, UUID bindingId, UUID principalId, String result) {
        return "{\"roleId\":\"" + roleId + "\",\"bindingId\":\"" + bindingId
                + "\",\"principalId\":\"" + principalId + "\",\"result\":\"" + result + "\"}";
    }
}
