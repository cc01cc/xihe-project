package com.cc01cc.p.xihe.cp.auth.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.LoginAttemptService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InstanceOwnershipService {
    private static final Logger logger = LoggerFactory.getLogger(InstanceOwnershipService.class);
    private static final String RESOURCE_TYPE = "instance_owner";
    public record OwnerState(UUID ownerUserId, Instant assignedAt) {
        public boolean belongsTo(String userId) {
            return ownerUserId != null && userId != null && ownerUserId.toString().equals(userId);
        }
    }
    private final InstanceOwnerRepository owners;
    private final UserRepository users;
    private final GrantDefaultService grantDefaultService;
    private final AuditLogger audit;
    private final DbLockTimeout dbLockTimeout;
    private final AuthService authService;
    private final LoginAttemptService loginAttemptService;
    public InstanceOwnershipService(InstanceOwnerRepository owners,
                                    UserRepository users,
                                    GrantDefaultService grantDefaultService,
                                    AuditLogger audit,
                                    DbLockTimeout dbLockTimeout,
                                    AuthService authService,
                                    LoginAttemptService loginAttemptService) {
        this.owners = owners;
        this.users = users;
        this.grantDefaultService = grantDefaultService;
        this.audit = audit;
        this.dbLockTimeout = dbLockTimeout;
        this.authService = authService;
        this.loginAttemptService = loginAttemptService;
    }
    @Transactional(readOnly = true)
    public OwnerState current() {
        return owners.findById(InstanceOwner.SINGLETON_ID)
                .map(owner -> new OwnerState(owner.getOwnerUserId(), owner.getAssignedAt()))
                .orElseGet(() -> new OwnerState(null, null));
    }
    @Transactional(readOnly = true)
    public boolean isCurrentOwner(String userId) {
        return current().belongsTo(userId);
    }
    @Transactional
    public OwnerState transfer(String actorUserId, UUID targetUserId, String rawPassword, String clientIp) {
        return transfer(actorUserId, targetUserId, rawPassword, clientIp, null);
    }
    @Transactional
    public OwnerState transfer(String actorUserId, UUID targetUserId, String rawPassword,
                               String clientIp, String reason) {
        dbLockTimeout.apply();
        InstanceOwner owner = lockSingleton();
        UUID previousOwner = owner.getOwnerUserId();
        OwnerState state = new OwnerState(previousOwner, owner.getAssignedAt());
        boolean emergency = previousOwner == null || isUnusableOwner(previousOwner);
        if (emergency) {
            if (reason == null || reason.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "reason is required when the instance has no usable owner");
            }
        } else if (!state.belongsTo(actorUserId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "NOT_INSTANCE_OWNER",
                    "Only the current instance owner can transfer ownership");
        }
        User target = users.findByIdForUpdate(targetUserId)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        if (target.getDeletedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "USER_DELETED",
                    "A soft-deleted account cannot become the instance owner");
        }
        if (target.getStatus() != UserStatus.ACTIVE) {
            throw new CpApiException(HttpStatus.CONFLICT, "OWNER_TARGET_UNAVAILABLE",
                    "The instance owner must be an active account");
        }
        if (!grantDefaultService.holdsInstanceAdminCapability(target.getId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "OWNER_TARGET_NOT_ADMIN",
                    "The instance owner must be an ADMIN");
        }
        reauthenticateOwner(actorUserId, rawPassword, clientIp);
        UUID actorId = UUID.fromString(actorUserId);
        if (emergency) {
            if (previousOwner == null) {
                grantDefaultService.assignInstanceSuperAdminWhenUnowned(target.getId(), actorId);
            } else {
                grantDefaultService.transferInstanceSuperAdmin(previousOwner, target.getId(), actorId);
            }
            owner.assignTo(target.getId(), actorId);
            owners.save(owner);
            String fromDetail = previousOwner == null ? "<none>" : previousOwner.toString();
            audit.recordInstanceDurableChange(actorUserId, "instance_owner_emergency_transferred",
                    RESOURCE_TYPE, target.getId().toString(),
                    "from=" + fromDetail + " to=" + target.getId() + " reason=" + reason.trim());
            logger.info("[LIFECYCLE] service=cp event=instance_owner_emergency_transferred"
                            + " from={} to={} reason={}", fromDetail, target.getId(), reason.trim());
        } else {
            grantDefaultService.transferInstanceSuperAdmin(previousOwner, target.getId(), actorId);
            owner.assignTo(target.getId(), actorId);
            owners.save(owner);
            audit.recordInstanceDurableChange(actorUserId, "instance_owner_transferred", RESOURCE_TYPE,
                    target.getId().toString(),
                    "from=" + previousOwner + " to=" + target.getId());
            logger.info("[LIFECYCLE] service=cp event=instance_owner_transferred from={} to={}",
                    previousOwner, target.getId());
        }
        return new OwnerState(owner.getOwnerUserId(), owner.getAssignedAt());
    }
    private boolean isUnusableOwner(UUID ownerUserId) {
        return users.findById(ownerUserId)
                .map(user -> user.getStatus() != UserStatus.ACTIVE || user.getDeletedAt() != null)
                .orElse(true);
    }
    @Transactional
    public void ensureAssigned(User user, String actorUserId) {
        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("A persisted user is required to assign the instance owner");
        }
        dbLockTimeout.apply();
        InstanceOwner owner = lockSingleton();
        if (owner.getOwnerUserId() != null) {
            return;
        }
        owner.assignTo(user.getId(), null);
        owners.save(owner);
        audit.recordInstanceDurableChange(actorUserId, "instance_owner_assigned", RESOURCE_TYPE,
                user.getId().toString(), "reason=bootstrap");
        logger.info("[LIFECYCLE] service=cp event=instance_owner_assigned owner={} reason=bootstrap",
                user.getId());
    }
    private InstanceOwner lockSingleton() {
        Optional<InstanceOwner> locked = owners.lockSingleton();
        if (locked.isPresent()) {
            return locked.get();
        }
        logger.warn("instance_owner singleton row missing; instance-level lock is not enforceable");
        InstanceOwner created = new InstanceOwner();
        return owners.save(created);
    }
    private void reauthenticateOwner(String actorUserId, String rawPassword, String clientIp) {
        String identifier = users.findById(UUID.fromString(actorUserId))
                .map(User::getEmail)
                .orElse(actorUserId);
        LoginAttemptService.Lease lease = loginAttemptService.beginLogin(identifier, clientIp);
        boolean slot = false;
        boolean verified = false;
        try {
            if (!loginAttemptService.tryAcquireBcryptSlot()) {
                throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "AUTH_RATE_LIMITED",
                        "Too many concurrent credential checks; retry later");
            }
            slot = true;
            verified = authService.verifyPassword(UUID.fromString(actorUserId), rawPassword);
            if (!verified) {
                loginAttemptService.recordCredentialFailure(lease);
                logger.warn("[LIFECYCLE] service=cp event=instance_owner_transfer_denied reason=invalid_credentials");
                throw new CpApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS",
                        "Password verification failed");
            }
            loginAttemptService.recordSuccess(lease);
        } finally {
            if (slot) {
                loginAttemptService.releaseBcryptSlot();
            }
            loginAttemptService.release(lease);
        }
    }
}
