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

@Service
public class AuthService {
    private static final Logger logger = LoggerFactory.getLogger(AuthService.class);
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final GrantDefaultService grantDefaultService;
    private final InstanceOwnershipService instanceOwnershipService;
    private final CapabilityProjectionService capabilityProjection;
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
        this.dummyPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }
    @Transactional
    public User registerUser(RegisterRequest request) {
        String email = blankToNull(request.getEmail());
        if (email != null && userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("Email already registered");
        }
        String username = resolveUsername(request.getUsername(), email);
        multiuserUsage.requireUserCreateAllowed();
        boolean firstAccount = !hasAnyUser();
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
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
    private String resolveUsername(String requested, String email) {
        if (requested != null && !requested.isBlank()) {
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
        if (!user.isUsable()) {
            logger.info("Login rejected: id={} status={} deleted={}", user.getId(),
                    user.getStatus(), user.getDeletedAt() != null);
            throw new InvalidCredentialsException("Invalid email or password");
        }
        logger.info("User logged in: id={} email={}", user.getId(), AuthLog.maskEmail(user.getEmail()));
        return user;
    }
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
            logger.info("Refresh rejected: id={} claim={} current={}", user.getId(),
                    claimVersion, user.getSessionVersion());
            throw new IllegalArgumentException("Refresh token has been revoked");
        }
        return user;
    }
    public AuthResponse issueTokens(User user, String workspaceId) {
        String accessToken = jwtTokenProvider.createAccessToken(
                user.getId().toString(), user.getEmail(), user.getTokenVersion());
        String refreshToken = jwtTokenProvider.createRefreshToken(
                user.getId().toString(), user.getSessionVersion());
        return new AuthResponse(accessToken, refreshToken, 900,
                UserResponse.from(user, capabilityProjection.capabilitiesFor(user.getId())), workspaceId);
    }
    @Transactional
    public void lockAndConfirmUserExists(String userId) {
        userRepository.findByIdForUpdate(UUID.fromString(userId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
    }
    public boolean userExists(UUID userId) {
        return userRepository.existsById(userId);
    }
    public boolean hasAnyUser() {
        return userRepository.count() > 0;
    }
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
