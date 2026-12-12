package com.cc01cc.p.xihe.cp.auth.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthLog;
import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.auth.UserAdminView;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import jakarta.persistence.criteria.Predicate;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class UserAdminService {
    private static final Logger logger = LoggerFactory.getLogger(UserAdminService.class);
    private static final String RESOURCE_TYPE = "user";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;
    public record CreatedUser(UserAdminView view, String temporaryPassword) {}
    private final UserRepository users;
    private final InstanceOwnerRepository owners;
    private final GrantPresetBindingRepository bindings;
    private final GrantDefaultService grantDefaultService;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogger audit;
    private final DbLockTimeout dbLockTimeout;
    private final TransactionTemplate auditTransaction;
    private final CapabilityProjectionService capabilityProjection;
    private final UserLifecycleService lifecycle;
    private final MultiuserUsageService multiuserUsage;
    private final CalendarIdentitySupport calendarIdentity;
    public UserAdminService(UserRepository users,
                            InstanceOwnerRepository owners,
                            GrantPresetBindingRepository bindings,
                            GrantDefaultService grantDefaultService,
                            PasswordEncoder passwordEncoder,
                            AuditLogger audit,
                            DbLockTimeout dbLockTimeout,
                            CapabilityProjectionService capabilityProjection,
                            UserLifecycleService lifecycle,
                            MultiuserUsageService multiuserUsage,
                            CalendarIdentitySupport calendarIdentity,
                            PlatformTransactionManager transactionManager) {
        this.users = users;
        this.owners = owners;
        this.bindings = bindings;
        this.grantDefaultService = grantDefaultService;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.dbLockTimeout = dbLockTimeout;
        this.capabilityProjection = capabilityProjection;
        this.lifecycle = lifecycle;
        this.multiuserUsage = multiuserUsage;
        this.calendarIdentity = calendarIdentity;
        this.auditTransaction = new TransactionTemplate(transactionManager);
        this.auditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    @Transactional(readOnly = true)
    public Page<UserAdminView> list(String query, UserStatus status,
                                    boolean includeDeleted, int page, int size) {
        int effectiveSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        Pageable pageable = PageRequest.of(Math.max(page, 0), effectiveSize,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Specification<User> spec = buildFilter(query, status, includeDeleted);
        return users.findAll(spec, pageable).map(this::toView);
    }
    @Transactional(readOnly = true)
    public UserAdminView detail(UUID targetUserId) {
        return toView(users.findById(targetUserId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found")));
    }
    private UserAdminView toView(User user) {
        return UserAdminView.from(user,
                capabilityProjection.capabilitiesFor(user.getId()));
    }
    private Specification<User> buildFilter(String query, UserStatus status,
                                            boolean includeDeleted) {
        return (root, criteriaQuery, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (!includeDeleted) {
                predicates.add(cb.isNull(root.get("deletedAt")));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (query != null && !query.isBlank()) {
                String pattern = "%" + query.trim().toLowerCase(Locale.ROOT) + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("email")), pattern),
                        cb.like(cb.lower(root.get("username")), pattern),
                        cb.like(cb.lower(root.get("name")), pattern)));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }
    @Transactional
    public UserAdminView changeStatus(String actorUserId, UUID targetUserId, UserStatus newStatus) {
        return UserAdminView.from(lifecycle.changeStatus(actorUserId, targetUserId, newStatus));
    }
    @Transactional
    public void softDelete(String actorUserId, UUID targetUserId) {
        lifecycle.softDelete(actorUserId, targetUserId);
    }
    @Transactional
    public String resetPassword(String actorUserId, UUID targetUserId) {
        dbLockTimeout.apply();
        UUID ownerUserId = lockInstanceOwner();
        User target = lockTarget(targetUserId);
        requireNotDeleted(target);
        guard(actorUserId, target, ownerUserId, false);
        String temporaryPassword = generateTemporaryPassword();
        target.setPasswordHash(passwordEncoder.encode(temporaryPassword));
        revokeSessions(target);
        User saved = users.save(target);
        audit.recordInstanceDurableChange(actorUserId, "user_password_reset", RESOURCE_TYPE,
                saved.getId().toString(), "reason=admin_reset");
        logger.info("[LIFECYCLE] service=cp event=user_password_reset target={}", saved.getId());
        return temporaryPassword;
    }
    @Transactional
    public CreatedUser createUser(String actorUserId, String email, String username,
                                  String rawPassword, String name) {
        if (email == null || email.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "email is required");
        }
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        if (users.existsByEmail(normalizedEmail)) {
            throw new CpApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "Email already registered");
        }
        multiuserUsage.requireUserCreateAllowed();
        String resolvedUsername = resolveUsername(username, normalizedEmail);
        String temporaryPassword = (rawPassword == null || rawPassword.isBlank())
                ? generateTemporaryPassword() : null;
        String effectivePassword = temporaryPassword != null ? temporaryPassword : rawPassword;
        User user = new User(normalizedEmail, passwordEncoder.encode(effectivePassword),
                name != null && !name.isBlank() ? name.trim() : normalizedEmail.split("@")[0],
                resolvedUsername);
        User saved = users.save(user);
        grantDefaultService.ensureUserDefault(saved);
        calendarIdentity.ensurePrincipalDefault("human", saved.getId());
        audit.recordInstanceDurableChange(actorUserId, "user_created", RESOURCE_TYPE,
                saved.getId().toString(),
                "email=" + AuthLog.maskEmail(saved.getEmail()) + " tier=USER source=admin");
        logger.info("[LIFECYCLE] service=cp event=user_created target={} tier=USER source=admin",
                saved.getId());
        return new CreatedUser(toView(saved), temporaryPassword);
    }
    void revokeSessions(User user) {
        user.bumpTokenVersion();
        user.bumpSessionVersion();
    }
    private void guard(String actorUserId, User target, UUID ownerUserId, boolean removesAdmin) {
        if (target.getId().toString().equals(actorUserId)) {
            deny(actorUserId, target, "SELF", HttpStatus.CONFLICT, "SELF_OPERATION_FORBIDDEN",
                    "Administrators cannot perform this action on their own account");
        }
        if (ownerUserId != null && target.getId().equals(ownerUserId)) {
            deny(actorUserId, target, "OWNER", HttpStatus.CONFLICT, "INSTANCE_OWNER_PROTECTED",
                    "The instance owner cannot be disabled or deleted; transfer ownership first");
        }
        if (removesAdmin && grantDefaultService.holdsInstanceAdminCapability(target.getId())
                && grantDefaultService.countActiveInstanceAdmins() <= (target.isUsable() ? 1 : 0)) {
            deny(actorUserId, target, "LATEST_ADMIN", HttpStatus.CONFLICT, "LAST_ADMIN",
                    "The instance must keep at least one usable ADMIN");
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
        String targetId = target.getId().toString();
        auditTransaction.executeWithoutResult(txStatus -> audit.recordInstanceDurableChange(
                actorUserId, "user_admin_action_denied", RESOURCE_TYPE, targetId,
                "reason=" + reason));
        logger.warn("[LIFECYCLE] service=cp event=user_admin_action_denied target={} reason={}",
                targetId, reason);
        throw new CpApiException(status, code, detail);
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
    private String resolveUsername(String requested, String email) {
        if (requested != null && !requested.isBlank()) {
            if (!NameFormat.isValidUsername(requested)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "USERNAME_INVALID",
                        "Username must be 1-32 characters of letters (any case), Chinese characters "
                                + "or digits, must not start with a digit, and must not contain "
                                + "spaces or symbols");
            }
            if (users.existsByUsername(requested)) {
                throw new CpApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN",
                        "Username already taken");
            }
            return requested;
        }
        String base = User.defaultUsernameFromEmail(email);
        String candidate = base;
        int n = 1;
        while (users.existsByUsername(candidate)) {
            n++;
            String suffix = Integer.toString(n);
            candidate = base.length() + suffix.length() > 32
                    ? base.substring(0, 32 - suffix.length()) + suffix
                    : base + suffix;
        }
        return candidate;
    }
    private static String generateTemporaryPassword() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
