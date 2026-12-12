package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class PresetGrantMaterializer {
    private static final Logger logger = LoggerFactory.getLogger(PresetGrantMaterializer.class);
    public static final String SOURCE_ASSIGNED = GrantSources.ASSIGNED;
    private static final String READ_STATE_READ = "read";
    private static final UUID UNATTRIBUTED_ORIGIN = new UUID(0L, -1L);
    public record Result(int created, int deleted, int scopes) {
        public boolean changed() {
            return created > 0 || deleted > 0;
        }
    }
    private final GrantPresetBindingRepository bindingRepository;
    private final GrantPresetAtomRepository permissionRepository;
    private final GrantPresetRepository presetRepository;
    private final AuthorizationGrantRepository grantRepository;
    private final UserRepository userRepository;
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final AuthzContext authzContext;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    public PresetGrantMaterializer(GrantPresetBindingRepository bindingRepository,
                                 GrantPresetAtomRepository permissionRepository,
                                 GrantPresetRepository presetRepository,
                                 AuthorizationGrantRepository grantRepository,
                                 UserRepository userRepository,
                                 WorkspaceAgentRepository workspaceAgentRepository,
                                 GrantIntersectionEvaluator evaluator,
                                 AuthzContext authzContext,
                                 AuditLogger auditLogger,
                                 ObjectMapper objectMapper) {
        this.bindingRepository = bindingRepository;
        this.permissionRepository = permissionRepository;
        this.presetRepository = presetRepository;
        this.grantRepository = grantRepository;
        this.userRepository = userRepository;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.evaluator = evaluator;
        this.authzContext = authzContext;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public Result materializeSubject(String subjectType, UUID subjectId, UUID actorUserId,
                                     String auditWorkspaceId) {
        if (subjectType == null || subjectId == null) {
            throw new IllegalArgumentException("subjectType and subjectId are required");
        }
        List<GrantPresetBinding> bindings = bindingRepository
                .findBySubjectTypeAndSubjectId(subjectType, subjectId);
        Result result = reconcile(subjectType, subjectId,
                desiredByScopeAndOrigin(bindings), actorUserId, auditWorkspaceId);
        syncBaselineBindingSnapshots(subjectType, subjectId);
        if (AuthzContext.SUBJECT_USER.equals(subjectType)) {
            invalidateNowAndAfterCompletion(subjectId);
        }
        return result;
    }
    public Map<AccessScope, Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>>>
            desiredByScopeAndOrigin(List<GrantPresetBinding> bindings) {
        Set<UUID> roleIds = new LinkedHashSet<>();
        Map<AccessScope, Map<UUID, Set<UUID>>> grouped = new LinkedHashMap<>();
        for (GrantPresetBinding binding : bindings) {
            AccessScope scope = bindingScope(binding);
            roleIds.add(binding.getRoleId());
            grouped.computeIfAbsent(scope, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(binding.getRoleId(), ignored -> new LinkedHashSet<>())
                    .add(binding.getRoleId());
        }
        return desiredOf(roleIds, grouped);
    }
    public Map<AccessScope, Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>>>
            desiredPresetSet(UUID presetId) {
        if (presetId == null) {
            throw new IllegalArgumentException("presetId is required");
        }
        Set<UUID> roleIds = new LinkedHashSet<>();
        Map<AccessScope, Map<UUID, Set<UUID>>> grouped = new LinkedHashMap<>();
        for (GrantPresetBinding binding : bindingRepository.findByRoleId(presetId)) {
            roleIds.add(presetId);
            grouped.computeIfAbsent(bindingScope(binding), ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(presetId, ignored -> new LinkedHashSet<>())
                    .add(presetId);
        }
        return desiredOf(roleIds, grouped);
    }
    @Transactional
    public int replayPresetToAll(UUID presetId, UUID actorUserId, String auditWorkspaceId) {
        if (presetId == null) {
            throw new IllegalArgumentException("presetId is required");
        }
        return materializePreset(presetId, actorUserId, auditWorkspaceId);
    }
    private Map<AccessScope, Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>>>
            desiredOf(Set<UUID> roleIds, Map<AccessScope, Map<UUID, Set<UUID>>> grouped) {
        Map<UUID, List<GrantPresetAtom>> permissionsByRole = new HashMap<>();
        if (!roleIds.isEmpty()) {
            for (GrantPresetAtom permission : permissionRepository.findByIdRoleIdIn(roleIds)) {
                permissionsByRole.computeIfAbsent(permission.roleId(), ignored -> new ArrayList<>())
                        .add(permission);
            }
        }
        Map<AccessScope, Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>>> desired =
                new LinkedHashMap<>();
        for (Map.Entry<AccessScope, Map<UUID, Set<UUID>>> entry : grouped.entrySet()) {
            Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>> byAtom =
                    new LinkedHashMap<>();
            for (Map.Entry<UUID, Set<UUID>> group : entry.getValue().entrySet()) {
                for (GrantPresetAtom permission
                        : permissionsByRole.getOrDefault(group.getKey(), List.of())) {
                    GrantIntersectionEvaluator.PermissionAtom atom =
                            materializableAtom(permission, entry.getKey());
                    if (atom == null) {
                        continue;
                    }
                    for (UUID groupId : group.getValue()) {
                        byAtom.computeIfAbsent(atom, ignored -> new LinkedHashSet<>())
                                .add(groupId);
                    }
                }
            }
            if (!byAtom.isEmpty()) {
                desired.put(entry.getKey(), byAtom);
            }
        }
        return desired;
    }
    @Transactional
    public Result materializeSubjectWithEpochBump(String subjectType, UUID subjectId,
                                                  UUID actorUserId, String auditWorkspaceId) {
        Result result = materializeSubject(subjectType, subjectId, actorUserId, auditWorkspaceId);
        if (AuthzContext.SUBJECT_USER.equals(subjectType)) {
            bumpUserEpoch(subjectId);
        }
        return result;
    }
    @Transactional
    public Result materializeSubjectAndBumpIfChanged(String subjectType, UUID subjectId,
                                                     UUID actorUserId, String auditWorkspaceId) {
        Result result = materializeSubject(subjectType, subjectId, actorUserId, auditWorkspaceId);
        if (result.changed() && AuthzContext.SUBJECT_USER.equals(subjectType)) {
            bumpUserEpoch(subjectId);
        }
        return result;
    }
    @Transactional
    public int materializePreset(UUID roleId, UUID actorUserId, String auditWorkspaceId) {
        if (roleId == null) {
            throw new IllegalArgumentException("roleId is required");
        }
        int materialized = 0;
        Set<String> seen = new HashSet<>();
        List<UUID> changedUserSubjects = new ArrayList<>();
        for (GrantPresetBinding binding : bindingRepository.findByRoleId(roleId)) {
            String key = binding.getSubjectType() + "|" + binding.getSubjectId();
            if (!seen.add(key)) {
                continue;
            }
            Result result = materializeSubject(binding.getSubjectType(), binding.getSubjectId(),
                    actorUserId, auditWorkspaceId);
            if (result.changed() && AuthzContext.SUBJECT_USER.equals(binding.getSubjectType())) {
                changedUserSubjects.add(binding.getSubjectId());
            }
            materialized++;
        }
        bumpUserEpochs(changedUserSubjects);
        return materialized;
    }
    private void bumpUserEpochs(Collection<UUID> subjectIds) {
        if (subjectIds == null || subjectIds.isEmpty()) {
            return;
        }
        List<UUID> ordered = new ArrayList<>(new LinkedHashSet<>(subjectIds));
        ordered.sort(UUID::compareTo);
        for (UUID subjectId : ordered) {
            bumpUserEpoch(subjectId);
        }
    }
    private void bumpUserEpoch(UUID subjectId) {
        userRepository.findByIdForUpdate(subjectId).ifPresent(user -> {
            user.bumpTokenVersion();
            userRepository.save(user);
            logger.info("[POLICY] event=preset_materialization_epoch_bump userId={} tokenVersion={}",
                    subjectId, user.getTokenVersion());
        });
    }
    private void invalidateNowAndAfterCompletion(UUID subjectId) {
        authzContext.invalidate(subjectId);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                authzContext.invalidate(subjectId);
            }
        });
    }
    @Transactional
    public int clearSubject(String subjectType, UUID subjectId) {
        List<AuthorizationGrant> existing = grantRepository
                .findBySubjectTypeAndSubjectIdAndSource(subjectType, subjectId, SOURCE_ASSIGNED);
        if (!existing.isEmpty()) {
            grantRepository.deleteAll(existing);
        }
        syncBaselineBindingSnapshots(subjectType, subjectId);
        if (AuthzContext.SUBJECT_USER.equals(subjectType)) {
            invalidateNowAndAfterCompletion(subjectId);
        }
        return existing.size();
    }
    private Result reconcile(String subjectType, UUID subjectId,
                             Map<AccessScope,
                                 Map<GrantIntersectionEvaluator.PermissionAtom,
                                    Set<UUID>>> desired,
                             UUID actorUserId, String auditWorkspaceId) {
        Map<AccessScope, Map<Map.Entry<GrantIntersectionEvaluator.PermissionAtom, UUID>,
                AuthorizationGrant>> existing = new HashMap<>();
        List<AuthorizationGrant> malformed = new ArrayList<>();
        for (AuthorizationGrant grant : grantRepository.findBySubjectTypeAndSubjectIdAndSource(
                subjectType, subjectId, SOURCE_ASSIGNED)) {
            AccessScope scope = grantScope(grant);
            Set<GrantIntersectionEvaluator.PermissionAtom> atoms =
                    evaluator.parseStored(grant.getPermissions());
            if (atoms.size() != 1) {
                malformed.add(grant);
                continue;
            }
            Map.Entry<GrantIntersectionEvaluator.PermissionAtom, UUID> key = Map.entry(
                    atoms.iterator().next(),
                    grant.getOriginPresetId() == null ? UNATTRIBUTED_ORIGIN
                            : grant.getOriginPresetId());
            existing.computeIfAbsent(scope, ignored -> new HashMap<>())
                    .put(key, grant);
        }
        List<AuthorizationGrant> toDelete = new ArrayList<>(malformed);
        List<AuthorizationGrant> toCreate = new ArrayList<>();
        Set<AccessScope> scopes = new LinkedHashSet<>();
        scopes.addAll(desired.keySet());
        scopes.addAll(existing.keySet());
        for (AccessScope scope : scopes) {
            Map<Map.Entry<GrantIntersectionEvaluator.PermissionAtom, UUID>, AuthorizationGrant> current =
                    existing.getOrDefault(scope, Map.of());
            Map<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>> wanted =
                    desired.getOrDefault(scope, Map.of());
            for (Map.Entry<Map.Entry<GrantIntersectionEvaluator.PermissionAtom, UUID>,
                    AuthorizationGrant> row
                    : current.entrySet()) {
                if (!UNATTRIBUTED_ORIGIN.equals(row.getKey().getValue())
                        && !wanted.getOrDefault(row.getKey().getKey(), Set.of())
                                .contains(row.getKey().getValue())) {
                    toDelete.add(row.getValue());
                }
            }
            for (Map.Entry<GrantIntersectionEvaluator.PermissionAtom, Set<UUID>> entry
                    : wanted.entrySet()) {
                for (UUID originGroupId : entry.getValue()) {
                    if (current.containsKey(Map.entry(entry.getKey(), originGroupId))) {
                        continue;
                    }
                    toCreate.add(newGrant(subjectType, subjectId, scope, entry.getKey(),
                            originGroupId, actorUserId));
                }
            }
        }
        if (!toDelete.isEmpty()) {
            grantRepository.deleteAll(toDelete);
            grantRepository.flush();
        }
        if (!toCreate.isEmpty()) {
            Set<UUID> originIds = new LinkedHashSet<>();
            for (AuthorizationGrant grant : toCreate) {
                if (grant.getOriginPresetId() != null) {
                    originIds.add(grant.getOriginPresetId());
                }
            }
            Map<UUID, String> roleNames = new HashMap<>();
            for (GrantPreset preset : presetRepository.findAllById(originIds)) {
                roleNames.put(preset.getId(), preset.getName());
            }
            for (AuthorizationGrant grant : toCreate) {
                if (grant.getOriginPresetId() != null) {
                    grant.setRoleName(roleNames.get(grant.getOriginPresetId()));
                }
            }
            grantRepository.saveAll(toCreate);
        }
        Result result = new Result(toCreate.size(), toDelete.size(), scopes.size());
        if (result.changed()) {
            auditLogger.recordDurableChange(
                    actorUserId == null ? null : actorUserId.toString(), auditWorkspaceId,
                    "authorization_preset_grant_materialized", "grant", subjectId.toString(),
                    "subjectType=" + subjectType + " created=" + result.created()
                            + " deleted=" + result.deleted() + " scopes=" + result.scopes());
            logger.info("[POLICY] event=preset_grant_materialized subjectType={} subjectId={}"
                            + " created={} deleted={} scopes={}",
                    subjectType, subjectId, result.created(), result.deleted(), result.scopes());
        }
        return result;
    }
    private GrantIntersectionEvaluator.PermissionAtom materializableAtom(
            GrantPresetAtom permission, AccessScope scope) {
        String actionClass = permission.actionClass();
        if (AtomNames.isCapabilityFamily(actionClass)) {
            return null;
        }
        if (!PermissionAtomCatalog.isActionAtom(actionClass)) {
            throw new IllegalStateException("Unknown permission atom in grant_preset_atoms: " + actionClass);
        }
        PermissionAtomCatalog.requireScopeCompatible(actionClass, scope.type());
        String resourcePattern = permission.resourcePattern();
        String resource = ToolFaceRegistry.isCredentialActionClass(actionClass)
                ? resourcePattern
                : (resourcePattern == null || PermissionAtomCatalog.WILDCARD.equals(resourcePattern)
                        ? null
                        : resourcePattern);
        return new GrantIntersectionEvaluator.PermissionAtom(actionClass, resource);
    }
    private AuthorizationGrant newGrant(String subjectType, UUID subjectId, AccessScope scope,
                                        GrantIntersectionEvaluator.PermissionAtom atom,
                                        UUID originPresetId, UUID actorUserId) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(subjectType);
        grant.setSubjectId(subjectId);
        if (actorUserId != null) {
            grant.setGranterType(AuthzContext.SUBJECT_USER);
            grant.setGranterId(actorUserId);
        }
        grant.setSource(SOURCE_ASSIGNED);
        grant.setOriginPresetId(originPresetId == UNATTRIBUTED_ORIGIN ? null : originPresetId);
        grant.setScopeType(scope.type());
        grant.setScopeId(scope.isInstance() ? null : scope.id());
        grant.setReadState(READ_STATE_READ);
        grant.setPermissions(atomArray(atom));
        return grant;
    }
    private ArrayNode atomArray(GrantIntersectionEvaluator.PermissionAtom atom) {
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode node = objectMapper.createObjectNode();
        node.put("actionClass", atom.actionClass());
        if (!PermissionAtomCatalog.WILDCARD.equals(atom.resource())) {
            node.put("resource", atom.resource());
        }
        permissions.add(node);
        return permissions;
    }
    private void syncBaselineBindingSnapshots(String subjectType, UUID subjectId) {
        if (!GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(subjectType)) {
            return;
        }
        for (WorkspaceAgent binding : workspaceAgentRepository.findByIdPrincipalId(subjectId)) {
            if (!WorkspaceAgent.CAP_SOURCE_BASELINE.equals(binding.getCapSource())) {
                continue;
            }
            UUID workspaceId = binding.getId().getWorkspaceId();
            Set<GrantIntersectionEvaluator.PermissionAtom> derived = evaluator.union(
                    grantRepository.findScopedGrants(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                            subjectId,
                            List.of(GrantSources.ASSIGNED, GrantSources.CREDENTIAL_BINDING),
                            workspaceId));
            if (derived.equals(evaluator.parse(binding.getPermissionsSnapshot()))) {
                continue;
            }
            binding.setPermissionsSnapshot(toPermissionsJson(derived));
            workspaceAgentRepository.save(binding);
        }
    }
    private ArrayNode toPermissionsJson(Set<GrantIntersectionEvaluator.PermissionAtom> atoms) {
        ArrayNode result = objectMapper.createArrayNode();
        atoms.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .forEach(atom -> {
                    ObjectNode node = objectMapper.createObjectNode();
                    node.put("actionClass", atom.actionClass());
                    if (!PermissionAtomCatalog.WILDCARD.equals(atom.resource())) {
                        node.put("resource", atom.resource());
                    }
                    result.add(node);
                });
        return result;
    }
    private static AccessScope bindingScope(GrantPresetBinding binding) {
        if (AccessScope.INSTANCE.equals(binding.getScopeType())) {
            return AccessScope.instance();
        }
        if (AccessScope.WORKSPACE.equals(binding.getScopeType()) && binding.getScopeId() != null) {
            return AccessScope.workspace(binding.getScopeId());
        }
        throw new IllegalStateException("grant_preset_bindings row has an invalid scope: " + binding.getId());
    }
    private static AccessScope grantScope(AuthorizationGrant grant) {
        if (AccessScope.INSTANCE.equals(grant.getScopeType())) {
            return AccessScope.instance();
        }
        if (AccessScope.WORKSPACE.equals(grant.getScopeType()) && grant.getScopeId() != null) {
            return AccessScope.workspace(grant.getScopeId());
        }
        throw new IllegalStateException("grants row has an invalid scope: " + grant.getId());
    }
    static AccessScope scopeOfBinding(GrantPresetBinding binding) {
        return bindingScope(binding);
    }
    static AccessScope scopeOfGrant(AuthorizationGrant grant) {
        return grantScope(grant);
    }
}
