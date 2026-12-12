package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class BindingAdminService {
    private static final Logger logger = LoggerFactory.getLogger(BindingAdminService.class);
    private static final String SUBJECT_USER = AuthzContext.SUBJECT_USER;
    private static final String RESOURCE_TYPE = "role_binding";
    private final GrantPresetRepository roles;
    private final GrantPresetAtomRepository permissions;
    private final GrantPresetBindingRepository bindings;
    private final UserRepository users;
    private final WorkspaceRepository workspaces;
    private final InstanceOwnerRepository owners;
    private final PresetGrantMaterializer materializer;
    private final RequesterAuthority requester;
    private final AuditLogger audit;
    private final DbLockTimeout dbLockTimeout;
    private final GrantabilityGuard grantability;
    public BindingAdminService(GrantPresetRepository roles,
                               GrantPresetAtomRepository permissions,
                               GrantPresetBindingRepository bindings,
                               UserRepository users,
                               WorkspaceRepository workspaces,
                               InstanceOwnerRepository owners,
                               PresetGrantMaterializer materializer,
                               RequesterAuthority requester,
                               AuditLogger audit,
                               DbLockTimeout dbLockTimeout,
                               GrantabilityGuard grantability) {
        this.roles = roles;
        this.permissions = permissions;
        this.bindings = bindings;
        this.users = users;
        this.workspaces = workspaces;
        this.owners = owners;
        this.materializer = materializer;
        this.requester = requester;
        this.audit = audit;
        this.dbLockTimeout = dbLockTimeout;
        this.grantability = grantability;
    }
    @Transactional(readOnly = true)
    public AccessScope resolveScope(String scopeType, String scopeId) {
        String type = scopeType == null || scopeType.isBlank() ? AccessScope.INSTANCE
                : scopeType.trim().toLowerCase(Locale.ROOT);
        if (AccessScope.INSTANCE.equals(type)) {
            if (scopeId != null && !scopeId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                        "scope=instance must not carry a scopeId");
            }
            return AccessScope.instance();
        }
        if (!AccessScope.WORKSPACE.equals(type)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "scope must be 'instance' or 'workspace'");
        }
        if (scopeId == null || scopeId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "scope=workspace requires a scopeId");
        }
        UUID workspaceId;
        try {
            workspaceId = UUID.fromString(scopeId.trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "scopeId must be a workspace UUID");
        }
        if (workspaces.findByIdAndDeletedAtIsNull(workspaceId).isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
        return AccessScope.workspace(workspaceId);
    }
    @Transactional(readOnly = true)
    public GrantPresetAdminViews.BindingSetView list(String scopeType, String scopeId) {
        AccessScope scope = resolveScope(scopeType, scopeId);
        requester.requireManageRoles();
        if (!scope.isInstance()) {
            requester.requireWorkspaceBindingAuthority(scope.id());
        }
        return new GrantPresetAdminViews.BindingSetView(scope.type(), scope.id(),
                viewOf(bindingsInScope(scope), scope));
    }
    @Transactional
    public GrantPresetAdminViews.BindingSetView replace(String scopeType, String scopeId,
                                                 List<GrantPresetAdminViews.BindingInput> requested) {
        dbLockTimeout.apply();
        AccessScope scope = resolveScope(scopeType, scopeId);
        requester.requireManageRoles();
        if (!scope.isInstance()) {
            requester.requireWorkspaceBindingAuthority(scope.id());
        }
        lockInstanceMutex();
        Map<BindingKey, UUID> desired = validateAndCollect(requested);
        List<GrantPresetBinding> existing = bindingsInScope(scope);
        Map<BindingKey, GrantPresetBinding> existingByKey = new LinkedHashMap<>();
        for (GrantPresetBinding binding : existing) {
            existingByKey.put(new BindingKey(binding.getSubjectId(), binding.getRoleId()), binding);
        }
        List<GrantPresetBinding> toDelete = existing.stream()
                .filter(binding -> !desired.containsKey(
                        new BindingKey(binding.getSubjectId(), binding.getRoleId())))
                .toList();
        List<Map.Entry<BindingKey, UUID>> toInsert = desired.entrySet().stream()
                .filter(entry -> !existingByKey.containsKey(entry.getKey()))
                .toList();
        if (toDelete.isEmpty() && toInsert.isEmpty()) {
            logger.info("[POLICY] event=grant_preset_bindings_unchanged scope={} scopeId={} count={}",
                    scope.type(), scope.id(), existing.size());
            return new GrantPresetAdminViews.BindingSetView(scope.type(), scope.id(),
                    viewOf(bindingsInScope(scope), scope));
        }
        requireGrantable(toInsert.stream().map(Map.Entry::getValue).toList(), scope);
        Set<UUID> affected = new LinkedHashSet<>();
        toDelete.forEach(binding -> affected.add(binding.getSubjectId()));
        toInsert.forEach(entry -> affected.add(entry.getKey().subjectId()));
        List<UUID> orderedAffected = new ArrayList<>(affected);
        orderedAffected.sort(UUID::compareTo);
        bindings.deleteAll(toDelete);
        for (Map.Entry<BindingKey, UUID> entry : toInsert) {
            bindings.save(new GrantPresetBinding(entry.getValue(), SUBJECT_USER,
                    entry.getKey().subjectId(), scope.type(), scope.id(), actorUuid()));
        }
        bindings.flush();
        requireScopeKeepsItsOwner(scope);
        for (UUID subjectId : orderedAffected) {
            if (scope.isInstance()) {
                materializer.materializeSubjectWithEpochBump(SUBJECT_USER, subjectId, actorUuid(),
                        null);
            } else {
                materializer.materializeSubject(SUBJECT_USER, subjectId, actorUuid(), null);
            }
        }
        String scopeIdValue = scope.isInstance() ? null : scope.id().toString();
        if (scope.isInstance()) {
            audit.recordInstanceDurableChange(actorId(), "grant_preset_bindings_replaced",
                    RESOURCE_TYPE, "instance",
                    "scope=" + scope.type() + " added=" + toInsert.size() + " removed="
                            + toDelete.size() + " subjects=" + orderedAffected.size());
        } else {
            audit.recordDurableChange(actorId(), scopeIdValue, "grant_preset_bindings_replaced",
                    RESOURCE_TYPE, scope.id().toString(),
                    "scope=" + scope.type() + " added=" + toInsert.size() + " removed="
                            + toDelete.size() + " subjects=" + orderedAffected.size());
        }
        logger.info("[POLICY] event=grant_preset_bindings_replaced scope={} scopeId={} added={} removed={}"
                        + " subjects={}", scope.type(), scope.id(), toInsert.size(), toDelete.size(),
                orderedAffected.size());
        return new GrantPresetAdminViews.BindingSetView(scope.type(), scope.id(),
                viewOf(bindingsInScope(scope), scope));
    }
    private void requireScopeKeepsItsOwner(AccessScope scope) {
        if (scope.isInstance()) {
            ScopeOwnerGuard.Facts facts = ScopeOwnerGuard.requireInstanceFacts(roles, bindings);
            if (!facts.holdsUsableOwner()) {
                logger.warn("[POLICY] event=grant_preset_bindings_rejected reason=last_super_admin");
                throw new CpApiException(HttpStatus.CONFLICT, "LAST_SUPER_ADMIN",
                        "The instance must keep at least one usable SUPER_ADMIN binding");
            }
            return;
        }
        ScopeOwnerGuard.Facts facts = ScopeOwnerGuard.requireWorkspaceFacts(roles, bindings, scope.id());
        if (!facts.holdsUsableOwner()) {
            logger.warn("[POLICY] event=grant_preset_bindings_rejected reason=last_owner workspaceId={}",
                    scope.id());
            throw new CpApiException(HttpStatus.CONFLICT, "LAST_OWNER",
                    "The workspace must keep at least one usable WS_OWNER binding");
        }
    }
    public void requireOrgUnitRoleBindingsAreGovernance(java.util.Collection<UUID> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) {
            return;
        }
        Set<UUID> distinct = new LinkedHashSet<>(roleIds);
        Map<UUID, List<String>> atomsByRole = new LinkedHashMap<>();
        for (GrantPresetAtom permission : permissions.findByIdRoleIdIn(distinct)) {
            UUID roleId = permission.roleId();
            if (roleId != null) {
                atomsByRole.computeIfAbsent(roleId, id -> new ArrayList<>()).add(permission.actionClass());
            }
        }
        Map<UUID, String> roleNameById = new LinkedHashMap<>();
        for (GrantPreset role : roles.findAllById(distinct)) {
            roleNameById.put(role.getId(), role.getName());
        }
        for (UUID roleId : distinct) {
            String roleName = roleNameById.get(roleId);
            if (roleName == null) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND",
                        "Role not found: " + roleId);
            }
            List<String> atoms = atomsByRole.getOrDefault(roleId, List.of());
            List<String> offending = OrgUnitGovernancePolicy.offendingAtoms(atoms);
            if (!offending.isEmpty()) {
                logger.warn("[POLICY] event=org_unit_preset_bindings_rejected"
                                + " reason=non_governance_role roleId={} roleName={} atoms={}",
                        roleId, roleName, String.join(",", offending));
            }
            OrgUnitGovernancePolicy.requireGovernanceRole(roleName, atoms);
        }
    }
    private Map<BindingKey, UUID> validateAndCollect(List<GrantPresetAdminViews.BindingInput> requested) {
        if (requested == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "bindings must be an array (send [] to clear the scope)");
        }
        Map<BindingKey, UUID> desired = new LinkedHashMap<>();
        Map<UUID, User> userCache = new LinkedHashMap<>();
        Map<UUID, GrantPreset> roleCache = new LinkedHashMap<>();
        for (GrantPresetAdminViews.BindingInput input : requested) {
            if (input == null || input.subjectId() == null || input.roleId() == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_BINDING",
                        "every binding requires subjectId and presetId");
            }
            if (input.subjectType() != null && !SUBJECT_USER.equals(input.subjectType())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_BINDING",
                        "only user subjects can be bound through this API");
            }
            GrantPreset role = roleCache.computeIfAbsent(input.roleId(), roleId ->
                    roles.findById(roleId).orElseThrow(() -> new CpApiException(
                            HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND", "Role not found: " + roleId)));
            User user = userCache.computeIfAbsent(input.subjectId(), userId ->
                    users.findById(userId).orElseThrow(() -> new CpApiException(
                            HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found: " + userId)));
            if (user.getDeletedAt() != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "USER_DELETED",
                        "A soft-deleted account cannot receive bindings");
            }
            BindingKey key = new BindingKey(user.getId(), role.getId());
            if (desired.put(key, role.getId()) != null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_BINDING",
                        "duplicate binding for subject " + user.getId());
            }
        }
        return desired;
    }
    private void requireGrantable(java.util.Collection<UUID> roleIds, AccessScope scope) {
        Set<UUID> distinctRoles = new LinkedHashSet<>(roleIds);
        Set<String> atoms = new LinkedHashSet<>();
        if (!distinctRoles.isEmpty()) {
            for (GrantPresetAtom permission : permissions.findByIdRoleIdIn(distinctRoles)) {
                atoms.add(permission.actionClass());
            }
        }
        for (String atom : atoms) {
            PermissionAtomCatalog.requireScopeCompatible(atom, scope.type());
        }
        grantability.assertGrantable(atoms, scope);
    }
    private List<GrantPresetBinding> bindingsInScope(AccessScope scope) {
        List<GrantPresetBinding> rows = scope.isInstance()
                ? bindings.findBySubjectTypeAndScopeType(SUBJECT_USER, AccessScope.INSTANCE)
                : bindings.findBySubjectTypeAndScopeTypeAndScopeId(SUBJECT_USER,
                AccessScope.WORKSPACE, scope.id());
        return rows.stream()
                .sorted(Comparator.comparing(GrantPresetBinding::getSubjectId)
                        .thenComparing(GrantPresetBinding::getRoleId))
                .toList();
    }
    private List<GrantPresetAdminViews.BindingView> viewOf(List<GrantPresetBinding> rows,
                                                           AccessScope scope) {
        if (rows.isEmpty()) {
            return List.of();
        }
        ScopeOwnerGuard.Facts guard = ScopeOwnerGuard.facts(roles, bindings, scope).orElse(null);
        Set<UUID> roleIds = new LinkedHashSet<>();
        rows.forEach(binding -> roleIds.add(binding.getRoleId()));
        Map<UUID, String> roleNames = new LinkedHashMap<>();
        for (GrantPreset role : roles.findAllById(roleIds)) {
            roleNames.put(role.getId(), role.getName());
        }
        Set<UUID> subjectIds = new LinkedHashSet<>();
        rows.forEach(binding -> subjectIds.add(binding.getSubjectId()));
        Map<UUID, Boolean> subjectUsable = new LinkedHashMap<>();
        for (User user : users.findAllById(subjectIds)) {
            subjectUsable.put(user.getId(), user.getStatus() == UserStatus.ACTIVE
                    && user.getDeletedAt() == null);
        }
        List<GrantPresetAdminViews.BindingView> views = new ArrayList<>(rows.size());
        for (GrantPresetBinding binding : rows) {
            boolean usable = subjectUsable.getOrDefault(binding.getSubjectId(), false);
            boolean removable = guard == null || guard.keepsOwnerAfterRemoval(binding.getRoleId(), usable);
            views.add(new GrantPresetAdminViews.BindingView(binding.getId(), binding.getSubjectType(),
                    binding.getSubjectId(), binding.getRoleId(),
                    roleNames.get(binding.getRoleId()), binding.getGrantedBy(),
                    binding.getGrantedAt(), removable,
                    removable ? null : guard.reasonCode()));
        }
        return views;
    }
    private void lockInstanceMutex() {
        owners.lockSingleton().orElseGet(() -> {
            logger.warn("instance_owner singleton row missing; binding writes proceed without the"
                    + " instance mutex (H2 profile)");
            return owners.save(new InstanceOwner());
        });
    }
    private static String actorId() {
        return TenantContext.getUserId();
    }
    private static UUID actorUuid() {
        String actor = actorId();
        return actor == null ? null : UUID.fromString(actor);
    }
    private record BindingKey(UUID subjectId, UUID roleId) {
    }
}
