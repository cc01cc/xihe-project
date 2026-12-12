package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthUserLockService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionLockService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class GrantDefaultService {
    private static final Logger logger = LoggerFactory.getLogger(GrantDefaultService.class);
    public static final String SOURCE_AGENT_DEFAULT = "agent_default";
    public static final String AUDIT_INSTANCE_ADMIN_BOOTSTRAPPED = "instance_admin_bootstrapped";
    private static final String AUDIT_SUPER_ADMIN_BINDING_SEEDED =
            "authorization_super_admin_binding_seeded";
    private static final String SUBJECT_USER = "user";
    private static final String SUBJECT_AGENT = "agent";
    private static final String READ_STATE_READ = "read";
    private final AuthorizationGrantRepository grantRepository;
    private final GrantPresetRepository roleRepository;
    private final GrantPresetBindingRepository bindingRepository;
    private final InstanceOwnerRepository instanceOwnerRepository;
    private final PresetGrantMaterializer materializer;
    private final AuthUserLockService userLock;
    private final SessionLockService sessionLock;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    private final DbLockTimeout dbLockTimeout;
    public GrantDefaultService(AuthorizationGrantRepository grantRepository,
                               GrantPresetRepository roleRepository,
                               GrantPresetBindingRepository bindingRepository,
                               InstanceOwnerRepository instanceOwnerRepository,
                               PresetGrantMaterializer materializer,
                               AuthUserLockService userLock,
                               SessionLockService sessionLock,
                               AuditLogger auditLogger,
                               ObjectMapper objectMapper,
                               DbLockTimeout dbLockTimeout) {
        this.grantRepository = grantRepository;
        this.roleRepository = roleRepository;
        this.bindingRepository = bindingRepository;
        this.instanceOwnerRepository = instanceOwnerRepository;
        this.materializer = materializer;
        this.userLock = userLock;
        this.sessionLock = sessionLock;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.dbLockTimeout = dbLockTimeout;
    }
    @Transactional
    public void ensureUserDefault(User user) {
        requirePersistedUser(user);
        dbLockTimeout.apply();
        User lockedUser = userLock.lockAndFind(user.getId())
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        ensureInstanceTierBinding(lockedUser);
        materializer.materializeSubject(SUBJECT_USER, lockedUser.getId(), lockedUser.getId(), null);
    }
    @Transactional
    public void ensureInstanceTierBinding(User user) {
        requirePersistedUser(user);
        Map<String, GrantPreset> tierRoles = roleRepository
                .findByNameIn(SystemGrantPresetCatalog.INSTANCE_TIER_PRESETS).stream()
                .collect(Collectors.toMap(GrantPreset::getName, Function.identity()));
        List<GrantPresetBinding> tierBindings = tierBindings(user.getId(), tierRoles);
        if (!tierBindings.isEmpty()) {
            if (tierBindings.size() > 1) {
                bindingRepository.deleteAll(tierBindings.subList(1, tierBindings.size()));
            }
            return;
        }
        GrantPreset defaultTier = tierRoles.get(SystemGrantPresetCatalog.USER);
        if (defaultTier == null) {
            throw new IllegalStateException("System role catalog is incomplete: "
                    + SystemGrantPresetCatalog.USER + " is missing (V87 must have been applied)");
        }
        bindingRepository.save(new GrantPresetBinding(defaultTier.getId(), SUBJECT_USER, user.getId(),
                AccessScope.INSTANCE, null, user.getId()));
    }
    @Transactional
    public void ensureInstanceSuperAdmin(User user) {
        ensureInstanceSuperAdmin(user, AUDIT_SUPER_ADMIN_BINDING_SEEDED,
                "role=" + SystemGrantPresetCatalog.SUPER_ADMIN + " scope=instance");
    }
    @Transactional
    public void ensureFirstAccountAdmin(User user) {
        requirePersistedUser(user);
        ensureInstanceSuperAdmin(user, AUDIT_INSTANCE_ADMIN_BOOTSTRAPPED,
                "source=first_registration role=" + SystemGrantPresetCatalog.SUPER_ADMIN
                        + " scope=instance");
        ensureInstanceTierBinding(user);
        materializer.materializeSubject(SUBJECT_USER, user.getId(), user.getId(), null);
    }
    @Transactional
    public void ensureInstanceSuperAdmin(User user, String auditAction, String auditDetail) {
        requirePersistedUser(user);
        dbLockTimeout.apply();
        User lockedUser = userLock.lockAndFind(user.getId())
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        GrantPreset superAdmin = roleRepository.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow(() -> new IllegalStateException(
                        "System role SUPER_ADMIN is missing (V87 must have been applied)"));
        Map<String, GrantPreset> tierRoles = roleRepository
                .findByNameIn(SystemGrantPresetCatalog.INSTANCE_TIER_PRESETS).stream()
                .collect(Collectors.toMap(GrantPreset::getName, Function.identity()));
        List<GrantPresetBinding> tierBindings = tierBindings(lockedUser.getId(), tierRoles);
        boolean alreadySuperAdmin = tierBindings.stream()
                .anyMatch(binding -> superAdmin.getId().equals(binding.getRoleId()));
        if (alreadySuperAdmin) {
            materializer.materializeSubject(SUBJECT_USER, lockedUser.getId(), lockedUser.getId(), null);
            return;
        }
        if (!lockedUser.isUsable()) {
            logger.info("[POLICY] event=super_admin_binding_seed_skipped reason=account_not_active userId={}"
                    + " status={} deleted={}", lockedUser.getId(), lockedUser.getStatus(),
                    lockedUser.getDeletedAt() != null);
            return;
        }
        long usableSuperAdmins = bindingRepository.countActiveUserBindingsForRole(
                superAdmin.getId(), UserStatus.ACTIVE);
        if (usableSuperAdmins > 0) {
            logger.info("[POLICY] event=super_admin_binding_seed_skipped"
                            + " reason=instance_has_active_super_admin userId={} holders={}",
                    lockedUser.getId(), usableSuperAdmins);
            return;
        }
        if (!isInstanceOwnerOrUnowned(lockedUser.getId())) {
            logger.info("[POLICY] event=super_admin_binding_seed_skipped reason=not_instance_owner userId={}",
                    lockedUser.getId());
            return;
        }
        bindingRepository.deleteAll(tierBindings);
        bindingRepository.save(new GrantPresetBinding(superAdmin.getId(), SUBJECT_USER,
                lockedUser.getId(), AccessScope.INSTANCE, null, lockedUser.getId()));
        auditLogger.recordInstanceDurableChange(lockedUser.getId().toString(),
                auditAction, "user", lockedUser.getId().toString(), auditDetail);
        logger.info("[POLICY] event=super_admin_binding_seeded userId={}", lockedUser.getId());
        materializer.materializeSubject(SUBJECT_USER, lockedUser.getId(), lockedUser.getId(), null);
    }
    @Transactional(readOnly = true)
    public boolean holdsInstanceAdminCapability(UUID subjectId) {
        if (subjectId == null) {
            return false;
        }
        Set<UUID> adminTierRoleIds = adminTierRoleIds();
        if (adminTierRoleIds.isEmpty()) {
            return false;
        }
        return bindingRepository
                .findBySubjectTypeAndSubjectIdAndScopeType(SUBJECT_USER, subjectId,
                        AccessScope.INSTANCE)
                .stream()
                .anyMatch(binding -> adminTierRoleIds.contains(binding.getRoleId()));
    }
    @Transactional
    public void transferInstanceSuperAdmin(UUID fromUserId, UUID toUserId, UUID actorUserId) {
        if (fromUserId == null || toUserId == null) {
            throw new IllegalArgumentException("The outgoing and incoming owner ids are required");
        }
        applyInstanceTierHandover(fromUserId, toUserId, actorUserId);
    }
    @Transactional
    public void assignInstanceSuperAdminWhenUnowned(UUID toUserId, UUID actorUserId) {
        if (toUserId == null) {
            throw new IllegalArgumentException("The incoming owner id is required");
        }
        applyInstanceTierHandover(null, toUserId, actorUserId);
    }
    private void applyInstanceTierHandover(UUID fromUserId, UUID toUserId, UUID actorUserId) {
        dbLockTimeout.apply();
        List<UUID> orderedSubjects = new ArrayList<>(fromUserId == null
                ? new LinkedHashSet<>(List.of(toUserId))
                : new LinkedHashSet<>(List.of(fromUserId, toUserId)));
        orderedSubjects.sort(UUID::compareTo);
        for (UUID subjectId : orderedSubjects) {
            userLock.lockAndFind(subjectId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found: " + subjectId));
        }
        GrantPreset superAdmin = roleRepository.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow(() -> new IllegalStateException(
                        "System role SUPER_ADMIN is missing (V87 must have been applied)"));
        GrantPreset admin = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow(() -> new IllegalStateException(
                        "System role ADMIN is missing (V87 must have been applied)"));
        boolean handover = fromUserId != null && !fromUserId.equals(toUserId);
        Set<UUID> tierRoleIds = roleRepository
                .findByNameIn(SystemGrantPresetCatalog.INSTANCE_TIER_PRESETS)
                .stream()
                .map(GrantPreset::getId)
                .collect(Collectors.toSet());
        if (handover) {
            replaceInstanceTierBinding(fromUserId, admin, tierRoleIds, actorUserId);
        }
        replaceInstanceTierBinding(toUserId, superAdmin, tierRoleIds, actorUserId);
        if (fromUserId != null) {
            materializer.materializeSubjectWithEpochBump(SUBJECT_USER, fromUserId, actorUserId, null);
        }
        if (handover || fromUserId == null) {
            materializer.materializeSubjectWithEpochBump(SUBJECT_USER, toUserId, actorUserId, null);
        }
        String fromDetail = fromUserId == null ? "<none>" : fromUserId.toString();
        if (fromUserId == null) {
            auditLogger.recordInstanceDurableChange(actorUserId == null ? null : actorUserId.toString(),
                    "authorization_instance_super_admin_assigned", "user", toUserId.toString(),
                    "role=" + SystemGrantPresetCatalog.SUPER_ADMIN + " scope=instance from=<none> to="
                            + toUserId);
        } else {
            auditLogger.recordInstanceDurableChange(actorUserId == null ? null : actorUserId.toString(),
                    "authorization_instance_super_admin_transferred", "user", toUserId.toString(),
                    "role=" + SystemGrantPresetCatalog.SUPER_ADMIN + " scope=instance from=" + fromUserId
                            + " to=" + toUserId);
        }
        long activeSuperAdmins = bindingRepository.countActiveUserBindingsForRole(
                superAdmin.getId(), UserStatus.ACTIVE);
        if (!ScopeOwnerGuard.meetsMinimum(activeSuperAdmins)) {
            throw new CpApiException(HttpStatus.CONFLICT, "LAST_SUPER_ADMIN",
                    "The instance must keep at least one usable SUPER_ADMIN");
        }
        if (fromUserId == null) {
            logger.info("[POLICY] event=instance_super_admin_assigned from={} to={} activeHolders={}",
                    fromDetail, toUserId, activeSuperAdmins);
        } else {
            logger.info("[POLICY] event=instance_super_admin_transferred from={} to={} activeHolders={}",
                    fromUserId, toUserId, activeSuperAdmins);
        }
    }
    private void replaceInstanceTierBinding(UUID subjectId, GrantPreset role, Set<UUID> tierRoleIds,
                                            UUID actorUserId) {
        List<GrantPresetBinding> existing = bindingRepository
                .findBySubjectTypeAndSubjectIdAndScopeType(SUBJECT_USER, subjectId,
                        AccessScope.INSTANCE)
                .stream()
                .filter(binding -> tierRoleIds.contains(binding.getRoleId()))
                .toList();
        bindingRepository.deleteAll(existing);
        bindingRepository.flush();
        bindingRepository.save(new GrantPresetBinding(role.getId(), SUBJECT_USER, subjectId,
                AccessScope.INSTANCE, null, actorUserId));
    }
    private boolean isInstanceOwnerOrUnowned(UUID userId) {
        return instanceOwnerRepository.findById(InstanceOwner.SINGLETON_ID)
                .map(owner -> owner.getOwnerUserId() == null || owner.getOwnerUserId().equals(userId))
                .orElse(true);
    }
    private List<GrantPresetBinding> tierBindings(UUID userId, Map<String, GrantPreset> tierRoles) {
        return bindingRepository
                .findBySubjectTypeAndSubjectIdAndScopeType(SUBJECT_USER, userId,
                        AccessScope.INSTANCE)
                .stream()
                .filter(binding -> tierRoles.values().stream()
                        .anyMatch(role -> role.getId().equals(binding.getRoleId())))
                .toList();
    }
    private static boolean isSuperAdmin(GrantPresetBinding binding, Map<String, GrantPreset> tierRoles) {
        GrantPreset superAdmin = tierRoles.get(SystemGrantPresetCatalog.SUPER_ADMIN);
        return superAdmin != null && superAdmin.getId().equals(binding.getRoleId());
    }
    @Transactional
    public void ensureAgentSessionDefault(Session session) {
        if (session == null || session.getId() == null || session.getUserId() == null) {
            throw new IllegalArgumentException("A persisted root Session is required for default grants");
        }
        dbLockTimeout.apply();
        Session lockedSession = sessionLock.lockAndFind(session.getId())
                .orElseThrow(() -> new IllegalArgumentException("Session not found"));
        if (lockedSession.getKind() != null) {
            throw new IllegalArgumentException("Derived Sessions require an explicit narrowed grant snapshot");
        }
        UUID userId = UUID.fromString(lockedSession.getUserId());
        User user = userLock.lockAndFind(userId)
                .orElseThrow(() -> new IllegalArgumentException("Session owner not found"));
        if (grantRepository.existsBySubjectTypeAndSubjectIdAndSource(SUBJECT_AGENT,
                lockedSession.getId(), SOURCE_AGENT_DEFAULT)) {
            return;
        }
        ArrayNode permissions = instancePresetAtoms(user.getId());
        if (permissions.isEmpty()) {
            ensureInstanceTierBinding(user);
            materializer.materializeSubject(SUBJECT_USER, user.getId(), user.getId(), null);
            permissions = instancePresetAtoms(user.getId());
        }
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(SUBJECT_AGENT);
        grant.setSubjectId(lockedSession.getId());
        grant.setPermissions(permissions);
        grant.setSource(SOURCE_AGENT_DEFAULT);
        grant.setScopeType(AccessScope.INSTANCE);
        grant.setReadState(READ_STATE_READ);
        AuthorizationGrant saved = grantRepository.save(grant);
        auditLogger.recordDurableChange(user.getId().toString(), lockedSession.getWorkspaceId(),
                "authorization_agent_default_grant_created", "grant", saved.getId().toString(),
                "source=" + SOURCE_AGENT_DEFAULT + " subjectType=" + SUBJECT_AGENT
                        + " sessionId=" + lockedSession.getId());
        logger.info("[POLICY] event=agent_default_grant_created sessionId={} atoms={}",
                lockedSession.getId(), permissions.size());
    }
    @Transactional
    public void deleteSessionAgentGrants(UUID sessionId) {
        grantRepository.deleteBySubjectTypeAndSubjectId(SUBJECT_AGENT, sessionId);
    }
    @Transactional
    public void createAgentPrincipalGrant(UUID principalId, UUID granterId, String source,
                                          String roleName, String templateName,
                                          JsonNode permissions) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
        grant.setSubjectId(principalId);
        grant.setGranterType(GrantPrincipalPathResolver.USER);
        grant.setGranterId(granterId);
        grant.setSource(SOURCE_AGENT_DEFAULT.equals(source) || "default".equals(source)
                ? SOURCE_AGENT_DEFAULT
                : source);
        grant.setRoleName(roleName);
        grant.setTemplateName(templateName);
        grant.setScopeType(AccessScope.INSTANCE);
        grant.setReadState(READ_STATE_READ);
        grant.setPermissions(permissions);
        grantRepository.saveAndFlush(grant);
    }
    private ArrayNode instancePresetAtoms(UUID userId) {
        ArrayNode permissions = objectMapper.createArrayNode();
        List<AuthorizationGrant> rows = grantRepository.findScopedGrants(SUBJECT_USER, userId,
                List.of(GrantSources.ASSIGNED), null);
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (AuthorizationGrant row : rows) {
            for (JsonNode atom : row.getPermissions()) {
                ObjectNode copy = objectMapper.createObjectNode();
                copy.put("actionClass", atom.get("actionClass").asText());
                JsonNode resource = atom.get("resource");
                if (resource != null && !PermissionAtomCatalog.WILDCARD.equals(resource.asText())) {
                    copy.put("resource", resource.asText());
                }
                if (seen.add(copy.toString())) {
                    permissions.add(copy);
                }
            }
        }
        return permissions;
    }
    private static void requirePersistedUser(User user) {
        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("A persisted user is required for default grants");
        }
    }
    @Transactional(readOnly = true)
    public long countActiveInstanceAdmins() {
        Set<UUID> adminTierRoleIds = adminTierRoleIds();
        if (adminTierRoleIds.isEmpty()) {
            return 0;
        }
        return bindingRepository.countActiveUsersWithInstanceRoles(adminTierRoleIds,
                UserStatus.ACTIVE);
    }
    private Set<UUID> adminTierRoleIds() {
        return roleRepository
                .findByNameIn(List.of(SystemGrantPresetCatalog.SUPER_ADMIN,
                        SystemGrantPresetCatalog.ADMIN))
                .stream()
                .map(GrantPreset::getId)
                .collect(Collectors.toSet());
    }
}
