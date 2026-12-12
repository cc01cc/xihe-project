package com.cc01cc.p.xihe.cp.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;

import java.util.UUID;

/**
 * The base identity/token layer. Workspace resolution belongs to the entry layer
 * ({@link AuthController}); this service only authenticates, persists its own user
 * rows, and issues tokens for a workspaceId supplied by the caller.
 * Contract: {@code spec/security/authentication.md}.
 */
@Service
public class AuthService {

    private static final Logger logger = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final GrantDefaultService grantDefaultService;
    /**
     * The first registration claims the instance owner pointer before the administrator
     * binding is written. {@link InstanceOwnershipService} depends on this service for credential
     * step-up, so the edge is lazy to avoid a constructor cycle.
     */
    private final InstanceOwnershipService instanceOwnershipService;
    /** Capability projection for the auth/user wire shapes. */
    private final CapabilityProjectionService capabilityProjection;
    /** MULTIUSER-001: registration is an account-create door, so the same cap must apply. */
    private final MultiuserUsageService multiuserUsage;
    private final CalendarIdentitySupport calendarIdentity;
    private final String dummyPasswordHash;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       JwtTokenProvider jwtTokenProvider, GrantDefaultService grantDefaultService,
                       @Lazy InstanceOwnershipService instanceOwnershipService,
                       CapabilityProjectionService capabilityProjection,
                       MultiuserUsageService multiuserUsage,
                       CalendarIdentitySupport calendarIdentity) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
        this.grantDefaultService = grantDefaultService;
        this.instanceOwnershipService = instanceOwnershipService;
        this.capabilityProjection = capabilityProjection;
        this.multiuserUsage = multiuserUsage;
        this.calendarIdentity = calendarIdentity;
        // Unknown accounts must cost one BCrypt verification too, so
        // response timing cannot distinguish "no such user" from a wrong password.
        this.dummyPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * Creates the user row and its default grants; returns the persisted user.
     *
     * <p>On a fresh instance the first row also becomes the instance owner and administrator.
     * The username is required and unique (letter-first): a caller-supplied value is validated
     * (400 USERNAME_INVALID / 409 USERNAME_TAKEN), a blank one is derived from the email local
     * part with automatic numeric de-duplication. The character rule comes from
     * {@link NameFormat} alone (letters any case / Chinese characters / digits, no leading digit,
     * no spaces or symbols, ≤32); the error code stays {@code USERNAME_INVALID}.</p>
     *
     * <p>The account is created without a role column; the tier is the USER binding written by
     * {@link GrantDefaultService#ensureUserDefault(User)} below.</p>
     */
    @Transactional
    public User registerUser(RegisterRequest request) {
        // The user-facing email is optional; a blank value is stored as null, never "".
        // The account stays reachable by its unique username.
        String email = blankToNull(request.getEmail());
        if (email != null && userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("Email already registered");
        }

        String username = resolveUsername(request.getUsername(), email);
        multiuserUsage.requireUserCreateAllowed();
        // Decide before the insert — after the save this answer would always be true.
        boolean firstAccount = !hasAnyUser();
        // No email means the name defaults to the resolved username instead of an email local part.
        String name = request.getName() != null
                ? request.getName()
                : (email != null ? email.split("@")[0] : username);
        User user = new User(
                email,
                passwordEncoder.encode(request.getPassword()),
                name,
                username
        );
        user = userRepository.save(user);
        if (firstAccount) {
            // The first account on a fresh instance is the instance administrator. The
            // owner pointer is claimed first so the frozen lock order (instance_owner -> users)
            // holds; the grant core then reuses the same path as the seed-admin branch.
            instanceOwnershipService.ensureAssigned(user, user.getId().toString());
            grantDefaultService.ensureFirstAccountAdmin(user);
        } else {
            grantDefaultService.ensureUserDefault(user);
        }
        calendarIdentity.ensurePrincipalDefault("human", user.getId());

        logger.info("User registered: id={} email={} username={} tier={}", user.getId(),
                AuthLog.maskEmail(user.getEmail()), user.getUsername(),
                firstAccount ? "SUPER_ADMIN(source=first_registration)" : "USER");
        return user;
    }

    /** "" and whitespace collapse to null so a blank email is never stored as a string. */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Explicit usernames are validated; blank ones are derived from the email. */
    private String resolveUsername(String requested, String email) {
        if (requested != null && !requested.isBlank()) {
            // username 与 agent 主体名/昵称同规则：允许英文字母（含大写）、中文汉字、数字，
            // 不得数字开头、不得含空格与符号；列宽 users.username VARCHAR(32) 定 32 上限。
            // 对原始输入判定（不 trim）：静默 trim 会把 " zoe" 当成合法。
            // 错误码保留 USERNAME_INVALID：改码是破坏式 API。
            if (!NameFormat.isValidUsername(requested)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "USERNAME_INVALID",
                        "Username must be 1-32 characters of letters (any case), Chinese characters "
                                + "or digits, must not start with a digit, and must not contain "
                                + "spaces or symbols");
            }
            if (userRepository.existsByUsername(requested)) {
                throw new CpApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN",
                        "Username already taken");
            }
            return requested;
        }

        String base = User.defaultUsernameFromEmail(email);
        String candidate = base;
        int n = 1;
        while (userRepository.existsByUsername(candidate)) {
            n++;
            String suffix = Integer.toString(n);
            candidate = base.length() + suffix.length() > 32
                    ? base.substring(0, 32 - suffix.length()) + suffix
                    : base + suffix;
        }
        return candidate;
    }

    /**
     * Verifies credentials; returns the authenticated user without side effects.
     * Unknown accounts still perform one BCrypt match (dummy hash),
     * and the failure type is credential-only so callers can count it for lockout
     * without catching workspace/token failures by mistake.
     * The identifier matches an email (contains '@') or a username.
     */
    public User authenticate(LoginRequest request) {
        String identifier = request.getIdentifier();
        User user = (identifier != null && identifier.contains("@")
                ? userRepository.findByEmail(identifier)
                : userRepository.findByUsername(identifier))
                .orElse(null);
        if (user == null) {
            passwordEncoder.matches(request.getPassword(), dummyPasswordHash);
            throw new InvalidCredentialsException("Invalid email or password");
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            throw new InvalidCredentialsException("Invalid email or password");
        }

        // A disabled or soft-deleted account cannot log in. The
        // refusal deliberately reuses the credential-failure type so the caller
        // answers the same 401 and counts the same lockout lease — an outsider
        // cannot distinguish "wrong password" from "account disabled" and the
        // admin does not leak account state through this endpoint.
        if (!user.isUsable()) {
            logger.info("Login rejected: id={} status={} deleted={}", user.getId(),
                    user.getStatus(), user.getDeletedAt() != null);
            throw new InvalidCredentialsException("Invalid email or password");
        }

        logger.info("User logged in: id={} email={}", user.getId(), AuthLog.maskEmail(user.getEmail()));
        return user;
    }

    /**
     * Validates the refresh token and resolves its user; no token rotation here.
     *
     * <p>Four checks in this fixed order — signature
     * and expiry, the user row exists, the account is usable
     * ({@code status=ACTIVE} and {@code deleted_at IS NULL}), and finally the
     * token's {@code sv} claim still equals {@code users.session_version}. Every
     * failure uses the same {@link IllegalArgumentException} shape, so
     * the caller keeps answering one indistinguishable 401 and never leaks whether
     * the account exists, is disabled or was deleted.
     */
    public User verifyRefresh(String refreshToken) {
        if (!jwtTokenProvider.validateRefreshToken(refreshToken)) {
            throw new IllegalArgumentException("Invalid or expired refresh token");
        }

        String userId = jwtTokenProvider.getUserIdFromRefreshToken(refreshToken);
        User user;
        try {
            user = userRepository.findById(UUID.fromString(userId))
                    .orElseThrow(() -> new IllegalArgumentException("User not found"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("User not found");
        }

        if (!user.isUsable()) {
            logger.info("Refresh rejected: id={} status={} deleted={}", user.getId(),
                    user.getStatus(), user.getDeletedAt() != null);
            throw new IllegalArgumentException("Account is not active");
        }
        Integer claimVersion = jwtTokenProvider.getSessionVersionFromRefreshToken(refreshToken);
        if (claimVersion == null || claimVersion != user.getSessionVersion()) {
            // Missing `sv` is a pre-epoch token: treat it exactly like a stale one
            // instead of letting it through for the whole 7-day window.
            logger.info("Refresh rejected: id={} claim={} current={}", user.getId(),
                    claimVersion, user.getSessionVersion());
            throw new IllegalArgumentException("Refresh token has been revoked");
        }
        return user;
    }

    /** Pure token issuance for a caller-resolved workspace; no Workspace reads. */
    public AuthResponse issueTokens(User user, String workspaceId) {
        // The access token stamps the current epoch; a role change bumps
        // users.token_version so this token stops authenticating on its next use.
        String accessToken = jwtTokenProvider.createAccessToken(
                user.getId().toString(), user.getEmail(), user.getTokenVersion());
        // The refresh token stamps the refresh epoch; disable/soft-delete/
        // password-reset bump users.session_version and kill it on next use.
        String refreshToken = jwtTokenProvider.createRefreshToken(
                user.getId().toString(), user.getSessionVersion());

        return new AuthResponse(accessToken, refreshToken, 900,
                UserResponse.from(user, capabilityProjection.capabilitiesFor(user.getId())), workspaceId);
    }

    /**
     * The narrow User-row lock operation for the default
     * Workspace bootstrap. Serializes concurrent first-login/register races for
     * the same account; the lock is held until the caller's transaction ends.
     */
    @Transactional
    public void lockAndConfirmUserExists(String userId) {
        userRepository.findByIdForUpdate(UUID.fromString(userId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
    }

    /** Narrow existence probe; callers keep their own error text. */
    public boolean userExists(UUID userId) {
        return userRepository.existsById(userId);
    }

    /** Whether the instance has any user (onboarding bootstrap signal; {@code bootstrap-status}). */
    public boolean hasAnyUser() {
        return userRepository.count() > 0;
    }

    /**
     * The step-up primitive —
     * re-verifies the caller's login password against the stored hash without
     * issuing tokens or writing login audit. Callers own throttling and audit.
     */
    public boolean verifyPassword(UUID userId, String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank()) {
            return false;
        }
        return userRepository.findById(userId)
                .map(user -> passwordEncoder.matches(rawPassword, user.getPasswordHash()))
                .orElse(false);
    }

    public UserResponse getCurrentUser(String userId) {
        User user = userRepository.findById(UUID.fromString(userId))
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        return UserResponse.from(user, capabilityProjection.capabilitiesFor(user.getId()));
    }
}
