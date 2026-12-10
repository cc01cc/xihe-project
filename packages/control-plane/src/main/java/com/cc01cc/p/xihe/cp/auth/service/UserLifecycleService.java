package com.cc01cc.p.xihe.cp.auth.service;


import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentLifecycleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * MULTIUSER-001: the single writer of human account lifecycle state.
 *
 * <p>Every "disable or soft-delete the account" path must come through this service. Before this
 * seam there were two: {@code UserAdminService} (self → instance owner → last admin) and
 * {@code OrgUnitMemberService.remove} (deactivate the subject without any of those checks). The
 * org-tree door could therefore disable the instance owner or the last administrator, and a
 * soft-deleted account could keep a {@code WS_OWNER} binding. The guards live here once; the
 * surfaces only decide who may call.</p>
 */
@Service
public class UserLifecycleService {

    private static final Logger logger = LoggerFactory.getLogger(UserLifecycleService.class);
    private static final String RESOURCE_TYPE = "user";
    private static final Set<String> WORKSPACE_ROLE_NAMES = Set.of(
            SystemGrantPresetCatalog.WS_OWNER);
    private static final String AGENT_OWNER_MUST_TRANSFER = "AGENT_OWNER_MUST_TRANSFER";
    private static final String WORKSPACE_OWNER_MUST_TRANSFER = "WORKSPACE_OWNER_MUST_TRANSFER";

    private final UserRepository users;
    private final AgentPrincipalRepository principals;
    private final InstanceOwnerRepository owners;
    private final WorkspaceAgentRepository workspaceAgents;
    private final GrantPresetRepository roles;
    private final GrantPresetBindingRepository bindings;
    private final GrantDefaultService grantDefaults;
    private final AuditLogger audit;
    private final DbLockTimeout dbLockTimeout;
    private final TransactionTemplate auditTransaction;
    private final AgentLifecycleService agentLifecycle;

    public UserLifecycleService(UserRepository users,
                                AgentPrincipalRepository principals,
                                InstanceOwnerRepository owners,
                                GrantPresetRepository roles,
                                GrantPresetBindingRepository bindings,
                                WorkspaceAgentRepository workspaceAgents,
                                GrantDefaultService grantDefaults,
                                AuditLogger audit,
                                DbLockTimeout dbLockTimeout,
                                AgentLifecycleService agentLifecycle,
                                PlatformTransactionManager transactionManager) {
        this.users = users;
        this.principals = principals;
        this.owners = owners;
        this.roles = roles;
        this.bindings = bindings;
        this.workspaceAgents = workspaceAgents;
        this.grantDefaults = grantDefaults;
        this.audit = audit;
        this.dbLockTimeout = dbLockTimeout;
        this.agentLifecycle = agentLifecycle;
        this.auditTransaction = new TransactionTemplate(transactionManager);
        this.auditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * A990/PLAN-0581's lifecycle write: disable or soft-delete one human.
     *
     * <p>Frozen order: instance lock → target row lock → guards → owned-agent disable → column
     * write → dual-channel revocation → bindings removal (delete only) → durable audit.</p>
     */
    @Transactional
    public User softDelete(String actorUserId, UUID targetUserId) {
        dbLockTimeout.apply();
        UUID ownerUserId = lockInstanceOwner();
        User target = lockTarget(targetUserId);
        if (target.getDeletedAt() != null) {
            return target;
        }
        guard(actorUserId, target, ownerUserId, true, true);
        disablePersonalAgentsAfterGuard(target.getId(), ownerUserId, actorUserId);
        target.setDeletedAt(Instant.now());
        target.setStatus(UserStatus.DISABLED);
        revokeSessions(target);
        User saved = users.save(target);
        int bindingsRemoved = bindings.deleteBySubject(AuthzContext.SUBJECT_USER, saved.getId());
        audit.recordInstanceDurableChange(actorUserId, "user_soft_deleted", RESOURCE_TYPE,
                saved.getId().toString(),
                "from=ACTIVE to=DISABLED bindings_removed=" + bindingsRemoved);
        logger.info("[LIFECYCLE] service=cp event=user_soft_deleted target={} bindingsRemoved={}",
                saved.getId(), bindingsRemoved);
        return saved;
    }

    /**
     * Disable (or re-enable) one human without deleting. Same guard chain, plus the workspace-owner
     * check: a soft-deleted workspace owner cannot log in, so leaving the binding behind would
     * strand the workspace on an unusable account.
     */
    @Transactional
    public User changeStatus(String actorUserId, UUID targetUserId, UserStatus newStatus) {
        if (newStatus == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "status must be ACTIVE or DISABLED");
        }
        dbLockTimeout.apply();
        UUID ownerUserId = lockInstanceOwner();
        User target = lockTarget(targetUserId);
        requireNotDeleted(target);
        if (target.getStatus() == newStatus) {
            return target;
        }
        if (newStatus == UserStatus.DISABLED) {
            guard(actorUserId, target, ownerUserId, true, true);
            disablePersonalAgentsAfterGuard(target.getId(), ownerUserId, actorUserId);
            target.setStatus(UserStatus.DISABLED);
            revokeSessions(target);
            User saved = users.save(target);
            audit.recordInstanceDurableChange(actorUserId, "user_status_changed", RESOURCE_TYPE,
                    saved.getId().toString(), "from=ACTIVE to=DISABLED");
            logger.info("[LIFECYCLE] service=cp event=user_status_changed target={} from=ACTIVE"
                    + " to=DISABLED", saved.getId());
            return saved;
        }
        target.setStatus(UserStatus.ACTIVE);
        User saved = users.save(target);
        audit.recordInstanceDurableChange(actorUserId, "user_status_changed", RESOURCE_TYPE,
                saved.getId().toString(), "from=DISABLED to=ACTIVE");
        logger.info("[LIFECYCLE] service=cp event=user_status_changed target={} from=DISABLED"
                + " to=ACTIVE", saved.getId());
        return saved;
    }

    /**
     * The single entry used by {@code OrgUnitMemberService.remove}: same guards, same transaction,
     * same audit event as the org door has always written.
     *
     * @return true when the subject was already deactivated (legacy row whose membership outlived
     *     the account), false when this call performed the transition
     */
    @Transactional
    public boolean deactivateForOrgRemoval(String actorUserId, UUID memberId) {
        dbLockTimeout.apply();
        UUID ownerUserId = lockInstanceOwner();
        User target = lockTarget(memberId);
        if (target.getDeletedAt() != null) {
            return true;
        }
        guard(actorUserId, target, ownerUserId, true, true);
        disablePersonalAgentsAfterGuard(target.getId(), ownerUserId, actorUserId);
        target.setDeletedAt(Instant.now());
        target.setStatus(UserStatus.DISABLED);
        revokeSessions(target);
        User saved = users.save(target);
        int bindingsRemoved = bindings.deleteBySubject(AuthzContext.SUBJECT_USER, saved.getId());
        logger.info("[LIFECYCLE] service=cp event=org_membership_deactivated target={}"
                + " bindingsRemoved={}", saved.getId(), bindingsRemoved);
        return false;
    }

    /**
     * Re-check the full guard chain for any future lifecycle door. Public so a new surface cannot
     * "forget" to call it; the two writes above also call it inside their own transaction.
     */
    public void requireLifecycleAllowed(String actorUserId, UUID targetUserId, boolean removesAdmin,
                                        boolean requireNoWorkspaceOwnership) {
        UUID ownerUserId = lockInstanceOwner();
        User target = lockTarget(targetUserId);
        guard(actorUserId, target, ownerUserId, removesAdmin, requireNoWorkspaceOwnership);
    }

    private void guard(String actorUserId, User target, UUID ownerUserId, boolean removesAdmin,
                       boolean requireNoWorkspaceOwnership) {
        if (target.getId().toString().equals(actorUserId)) {
            deny(actorUserId, target, "SELF", HttpStatus.CONFLICT, "SELF_OPERATION_FORBIDDEN",
                    "Administrators cannot perform this action on their own account");
        }
        if (ownerUserId != null && target.getId().equals(ownerUserId)) {
            deny(actorUserId, target, "OWNER", HttpStatus.CONFLICT, "INSTANCE_OWNER_PROTECTED",
                    "The instance owner cannot be disabled or deleted; transfer ownership first");
        }
        if (removesAdmin && grantDefaults.holdsInstanceAdminCapability(target.getId())
                && grantDefaults.countActiveInstanceAdmins() <= (target.isUsable() ? 1 : 0)) {
            deny(actorUserId, target, "LATEST_ADMIN", HttpStatus.CONFLICT, "LAST_ADMIN",
                    "The instance must keep at least one usable ADMIN");
        }
        if (requireNoWorkspaceOwnership) {
            List<UUID> owned = ownedWorkspaceIds(target.getId());
            if (!owned.isEmpty()) {
                deny(actorUserId, target, "WORKSPACE_OWNER",
                        HttpStatus.CONFLICT, WORKSPACE_OWNER_MUST_TRANSFER,
                        "Transfer workspace ownership before disabling or deleting this account: "
                                + owned,
                        Map.of("workspaceIds", owned));
            }
        }
        requireNoOwnedAgents(actorUserId, target);
    }

    private void requireNoOwnedAgents(String actorUserId, User target) {
        List<AgentPrincipal> ownedAgents = principals.findByAgentOwnerUserId(target.getId())
                .stream()
                .filter(principal -> !isDisableablePersonalAgent(principal, target.getId()))
                .toList();
        if (ownedAgents.isEmpty()) {
            return;
        }
        List<UUID> ids = ownedAgents.stream()
                .map(AgentPrincipal::getId)
                .toList();
        deny(actorUserId, target, "AGENT_OWNER", HttpStatus.CONFLICT,
                AGENT_OWNER_MUST_TRANSFER,
                "Transfer Agent ownership before disabling or deleting this account: " + ids,
                Map.of("agentPrincipalIds", ids));
    }

    private List<UUID> ownedWorkspaceIds(UUID userId) {
        return roles.findByNameIn(WORKSPACE_ROLE_NAMES).stream()
                .flatMap(role -> bindings
                        .findBySubjectTypeAndSubjectIdAndScopeType(
                                AuthzContext.SUBJECT_USER, userId, "workspace")
                        .stream()
                        .filter(binding -> role.getId().equals(binding.getRoleId()))
                        .map(binding -> binding.getScopeId()))
                .distinct()
                .toList();
    }

    /**
     * 1853: personal Agents are the ones this account created and that are not bound to a
     * workspace; workspace-scoped and system-preset Agents keep their workspace ownership and are
     * only covered by the owner-transfer guard above. The owner is re-pointed before the disable
     * because V247's trigger requires an ACTIVE human owner on every agent_principals write.
     *
     * <p>Every disable goes through {@link AgentLifecycleService#disableForAccountCascade} so the
     * account door cannot bypass the single Agent lifecycle writer: run tokens are revoked,
     * non-terminal runs are cancelled, scheduled/wake rows are cancelled, participants are
     * disabled, SSE is notified and durable audit is written. The cascade stays in this human
     * transaction (the target user row is already locked) and the audit actor is the retiring
     * account, because the cascade is its lifecycle consequence.</p>
     */
    private int disablePersonalAgentsAfterGuard(UUID userId, UUID instanceOwnerId,
                                                 String actorUserId) {
        UUID fallbackOwner = instanceOwnerId;
        if (fallbackOwner == null || fallbackOwner.equals(userId)) {
            fallbackOwner = parseUuidOrNull(actorUserId);
        }
        if (fallbackOwner == null || fallbackOwner.equals(userId)
                || users.findUsableHumanById(fallbackOwner).isEmpty()) {
            fallbackOwner = null;
        }
        int disabled = 0;
        List<AgentPrincipal> candidates = principals.findByCreatedByUserId(userId.toString());
        for (AgentPrincipal principal : candidates) {
            if (principal.getDisabledAt() != null
                    || !isDisableablePersonalAgent(principal, userId)) {
                continue;
            }
            if (fallbackOwner == null) {
                throw new CpApiException(HttpStatus.CONFLICT, AGENT_OWNER_MUST_TRANSFER,
                        "A personal Agent needs an ACTIVE replacement human before the account "
                                + "can be disabled");
            }
            if (agentLifecycle.disableForAccountCascade(userId, principal.getId(), fallbackOwner)) {
                disabled++;
            }
        }
        return disabled;
    }

    /**
     * A principal may be disabled without an ownership transfer only when the target account is
     * its creator, its current owner, it is not a system preset, and it has no workspace binding.
     * Everything else must transfer the Owner first.
     */
    private boolean isDisableablePersonalAgent(AgentPrincipal principal, UUID ownerUserId) {
        return ownerUserId.toString().equals(principal.getCreatedByUserId())
                && ownerUserId.equals(principal.getAgentOwnerUserId())
                && !AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())
                && workspaceAgents.findByIdPrincipalId(principal.getId()).isEmpty();
    }

    private static UUID parseUuidOrNull(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException malformed) {
            return null;
        }
    }

    private void requireNotDeleted(User target) {
        if (target.getDeletedAt() != null) {
            logger.info("[LIFECYCLE] service=cp event=user_admin_action_denied target={}"
                    + " reason=USER_DELETED", target.getId());
            throw new CpApiException(HttpStatus.CONFLICT, "USER_DELETED",
                    "A soft-deleted account cannot be modified (deletion is irreversible in v1)");
        }
    }

    private void deny(String actorUserId, User target, String reason, HttpStatus status,
                      String code, String detail) {
        deny(actorUserId, target, reason, status, code, detail, Map.of());
    }

    private void deny(String actorUserId, User target, String reason, HttpStatus status,
                      String code, String detail, Map<String, Object> extra) {
        String targetId = target.getId().toString();
        auditTransaction.executeWithoutResult(txStatus -> audit.recordDurableChange(
                actorUserId, null, "user_admin_action_denied", RESOURCE_TYPE, targetId,
                "reason=" + reason));
        logger.warn("[LIFECYCLE] service=cp event=user_admin_action_denied target={} reason={}",
                targetId, reason);
        throw new CpApiException(status, code, detail).withExtra(extra);
    }

    private UUID lockInstanceOwner() {
        return owners.lockSingleton()
                .map(InstanceOwner::getOwnerUserId)
                .orElse(null);
    }

    private User lockTarget(UUID targetUserId) {
        return users.findByIdForUpdate(targetUserId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
    }

    private static void revokeSessions(User user) {
        user.bumpTokenVersion();
        user.bumpSessionVersion();
    }
}
