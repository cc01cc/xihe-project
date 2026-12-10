package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * D-1535 (task-5, formerly task-149): the one-time disclosure of the first-run administrator
 * credential, and its in-place rewrite.
 *
 * <p><b>Carrier is the launcher's owner-only credential file.</b> The packaged launcher already
 * persists the generated administrator password in its protected secrets directory so a machine
 * agent can log in; this service reads that delivery surface instead of minting a second secret.
 * The process-memory branch remains for host/development launches that do not install the file.</p>
 *
 * <p><b>Three paths must be told apart</b> (the same split {@link DataSeeder} documents):</p>
 * <ul>
 *   <li><b>A</b> {@code cp.bootstrap.seed-admin=false} (product default): no seeded account, so this
 *       face answers 403 — the first account is created by {@code /onboarding} with a password the
 *       user just chose, and there is nothing to disclose;</li>
 *   <li><b>B</b> seeded + no {@code XIHE_DEV_ADMIN_PASSWORD}: the value was generated for this boot
 *       and is returned exactly once;</li>
 *   <li><b>C</b> seeded + configured password: an operator secret. The response carries
 *       {@code state=operator-provided} and {@code secret=null}; the value is never echoed
 *       (D-1535 ②). Rotation goes through the existing admin reset face.</li>
 * </ul>
 *
 * <p><b>Why the hash is checked.</b> {@code DataSeeder} generates a value even when the row already
 * exists, and in that case the generated value was never written to the row. Comparing
 * {@code passwordEncoder.matches(generated, storedHash)} is the decisive test for "this boot's value
 * is the live credential": it needs no extra bookkeeping and it fails closed on the restart case.
 * The check is a bcrypt comparison of two in-process strings; nothing about either value is logged.</p>
 *
 * <p><b>Single-shot per boot.</b> The phase latch is per process: OPEN → DISCLOSED (first successful
 * disclosure) or → REWRITTEN. A second disclosure answers 410
 * {@code FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED} and a second rewrite answers 409
 * {@code FIRST_RUN_ACCOUNT_ALREADY_REWRITTEN}; both are checked before any row is read, so the
 * "already initialized" marker cannot be turned into an existence oracle.</p>
 */
@Component
public class FirstRunAccountService {

    private static final Logger log = LoggerFactory.getLogger(FirstRunAccountService.class);

    static final String SEEDED_ADMIN_EMAIL = "admin@xihe.local";
    static final String STATE_GENERATED = "generated-secret";
    static final String STATE_OPERATOR = "operator-provided";
    public static final String CODE_NOT_AVAILABLE = "FIRST_RUN_ACCOUNT_NOT_AVAILABLE";
    static final String CODE_ALREADY_DISCLOSED = "FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED";
    static final String CODE_ALREADY_REWRITTEN = "FIRST_RUN_ACCOUNT_ALREADY_REWRITTEN";

    private static final String PASSWORD_ENV_KEY = "XIHE_DEV_ADMIN_PASSWORD";
    /** Same bounds as registration ({@code RegisterRequest.password}: {@code @Size(min = 8, max = 128)}). */
    private static final int PASSWORD_MIN = 8;
    private static final int PASSWORD_MAX = 128;

    private enum Phase { OPEN, DISCLOSED, ACKNOWLEDGED, REWRITTEN }

    static final String ADMIN_CREDENTIALS_FILE = "admin-credentials.json";
    static final String FIRST_RUN_PENDING_FILE = "first-run.pending";
    static final String FIRST_RUN_ACKNOWLEDGED_FILE = "first-run.acknowledged";
    private static final ObjectMapper JSON = new ObjectMapper();

    record LauncherCredentials(
            int version,
            String email,
            String username,
            String password,
            String loginUrl,
            String generatedAt) {
    }

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final boolean seedAdmin;
    private final Function<String, String> env;
    private final Supplier<String> property;
    private final Path credentialsDir;
    private final CalendarIdentitySupport calendarIdentity;
    /**
     * Rewrite closes the first-run window and signs the rewritten administrator in. The issuer is a
     * seam so assembly tests can observe the response shape without constructing the whole auth
     * graph; the Spring path is {@link #issueLoginSession} over the same {@link AuthService} and
     * {@link WorkspaceService} that {@code /auth/login} uses.
     */
    private final Function<User, Map<String, Object>> loginSession;
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.OPEN);
    private final Instant issuedAt = Instant.now();

    /**
     * Spring's entry point. The {@code @Autowired} is required because the env/property seam below adds
     * a second constructor: with more than one candidate, Spring falls back to "no-arg or explicit
     * annotation" and a class with two plain constructors fails to instantiate. Same shape as
     * {@code LoginAttemptService}.
     */
    @Autowired
    public FirstRunAccountService(UserRepository users, PasswordEncoder passwordEncoder,
                                  @Value("${cp.bootstrap.seed-admin:false}") boolean seedAdmin,
                                  CalendarIdentitySupport calendarIdentity,
                                  AuthService authService,
                                  WorkspaceService workspaceService) {
        this(users, passwordEncoder, seedAdmin, FirstRunLocalAccess::envValue,
                () -> System.getProperty(PASSWORD_ENV_KEY),
                credentialsDir(FirstRunLocalAccess::envValue), calendarIdentity,
                user -> issueLoginSession(authService, workspaceService, user));
    }

    /** Test seam: the two suppliers are the same pair {@link DataSeeder#isPasswordConfigured} consumes. */
    FirstRunAccountService(UserRepository users, PasswordEncoder passwordEncoder, boolean seedAdmin,
                           Function<String, String> env, Supplier<String> property) {
        this(users, passwordEncoder, seedAdmin, env, property, credentialsDir(env));
    }

    FirstRunAccountService(UserRepository users, PasswordEncoder passwordEncoder, boolean seedAdmin,
                           Function<String, String> env, Supplier<String> property,
                           Path credentialsDir) {
        this(users, passwordEncoder, seedAdmin, env, property, credentialsDir, null);
    }

    FirstRunAccountService(UserRepository users, PasswordEncoder passwordEncoder, boolean seedAdmin,
                           Function<String, String> env, Supplier<String> property,
                           Path credentialsDir, CalendarIdentitySupport calendarIdentity) {
        this(users, passwordEncoder, seedAdmin, env, property, credentialsDir, calendarIdentity,
                null);
    }

    FirstRunAccountService(UserRepository users, PasswordEncoder passwordEncoder, boolean seedAdmin,
                           Function<String, String> env, Supplier<String> property,
                           Path credentialsDir, CalendarIdentitySupport calendarIdentity,
                           Function<User, Map<String, Object>> loginSession) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.seedAdmin = seedAdmin;
        this.env = env;
        this.property = property;
        this.credentialsDir = credentialsDir;
        this.calendarIdentity = calendarIdentity;
        this.loginSession = loginSession;
    }

    /**
     * The launcher sets {@code XIHE_WORKSPACE_HOST_ROOT=<data>/workspaces}. Both processes can
     * therefore derive {@code <data-root>/secrets} without adding an environment variable.
     */
    static Path credentialsDir(Function<String, String> env) {
        String hostRoot = env.apply("XIHE_WORKSPACE_HOST_ROOT");
        if (hostRoot != null && !hostRoot.isBlank()) {
            Path workspaces = Path.of(hostRoot).toAbsolutePath().normalize();
            Path data = workspaces.getParent();
            Path root = data == null ? null : data.getParent();
            if (root != null) {
                return root.resolve("secrets");
            }
        }
        String localAppData = env.apply("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()
                && Path.of(localAppData).isAbsolute()) {
            return Path.of(localAppData).resolve("Xihe").resolve("secrets");
        }
        return null;
    }

    static Optional<LauncherCredentials> readLauncherCredentials(Path dir) {
        if (dir == null) {
            return Optional.empty();
        }
        Path file = dir.resolve(ADMIN_CREDENTIALS_FILE);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(file.toFile(), LauncherCredentials.class));
        } catch (tools.jackson.core.JacksonException unreadable) {
            log.warn("first-run credentials file is unreadable: {}", file);
            return Optional.empty();
        }
    }

    /**
     * First call returns the payload; every later call answers 410 with no secret. Synchronized so two
     * concurrent requests cannot both observe {@code OPEN} and both get a 200 (the loser answers 410).
     */
    @Transactional(readOnly = true)
    public synchronized Map<String, Object> disclose() {
        if (phase.get() != Phase.OPEN) {
            throw alreadyDisclosed();
        }
        User admin = requireSingleSeededAccount();
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("email", admin.getEmail());
        account.put("username", admin.getUsername());
        body.put("account", account);
        Optional<LauncherCredentials> launcher = readLauncherCredentials(credentialsDir);
        if (launcher.isPresent()) {
            String generated = launcher.get().password();
            if (!passwordEncoder.matches(generated, admin.getPasswordHash())) {
                throw notAvailable("the launcher credential file is not the stored credential;"
                        + " recover the account with `mise run reset-admin`");
            }
            Map<String, Object> secret = new LinkedHashMap<>();
            secret.put("value", generated);
            secret.put("issuedAt", issuedAt);
            body.put("state", STATE_GENERATED);
            body.put("secret", secret);
            body.put("source", null);
        } else if (DataSeeder.isPasswordConfigured(() -> env.apply(PASSWORD_ENV_KEY), property)) {
            body.put("state", STATE_OPERATOR);
            body.put("secret", null);
            body.put("source", "env");
        } else {
            String generated = DataSeeder.seededAdminPassword();
            if (!passwordEncoder.matches(generated, admin.getPasswordHash())) {
                // A restart (or a manual reset) already moved the stored credential away from this
                // boot's generated value. Printing it would be a false credential.
                throw notAvailable("this boot's generated password is not the stored credential;"
                        + " recover the account with `mise run reset-admin`");
            }
            Map<String, Object> secret = new LinkedHashMap<>();
            secret.put("value", generated);
            secret.put("issuedAt", issuedAt);
            body.put("state", STATE_GENERATED);
            body.put("secret", secret);
            body.put("source", null);
        }
        phase.set(Phase.DISCLOSED);
        log.info("[LIFECYCLE] service=cp event=first_run_account_disclosed target={} state={}",
                admin.getId(), body.get("state"));
        return body;
    }

    /** Whether the packaged first-run page is still waiting for the user to confirm the credential. */
    public boolean pending() {
        if (!seedAdmin || credentialsDir == null) {
            return false;
        }
        Path pending = credentialsDir.resolve(FIRST_RUN_PENDING_FILE);
        Path acknowledged = credentialsDir.resolve(FIRST_RUN_ACKNOWLEDGED_FILE);
        if (!Files.isRegularFile(pending) || Files.exists(acknowledged)) {
            return false;
        }
        try {
            User admin = requireSingleSeededAccount();
            Optional<LauncherCredentials> launcher = readLauncherCredentials(credentialsDir);
            return launcher.isEmpty()
                    || passwordEncoder.matches(launcher.get().password(), admin.getPasswordHash());
        } catch (CpApiException unavailable) {
            return false;
        }
    }

    /**
     * Ends the first-run disclosure window without changing the password. The credential file stays
     * in place for local automation; a separate acknowledged marker records the user's decision.
     */
    @Transactional(readOnly = true)
    public synchronized boolean acknowledge() {
        if (credentialsDir == null) {
            return false;
        }
        Path pending = credentialsDir.resolve(FIRST_RUN_PENDING_FILE);
        Path acknowledged = credentialsDir.resolve(FIRST_RUN_ACKNOWLEDGED_FILE);
        if (Files.exists(acknowledged)) {
            phase.set(Phase.ACKNOWLEDGED);
            return true;
        }
        if (!Files.isRegularFile(pending) || !seedAdmin) {
            return false;
        }
        requireSingleSeededAccount();
        try {
            Files.move(pending, acknowledged, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "FIRST_RUN_ACKNOWLEDGE_FAILED",
                    "The first-run acknowledgement marker could not be recorded");
        }
        phase.set(Phase.ACKNOWLEDGED);
        return true;
    }

    /**
     * Rewrites the seeded account in place. The old password stops working because only the hash is
     * replaced, and both token epochs are bumped in the same transaction — the same dual-revocation
     * primitive {@code UserAdminService.resetPassword} uses, so a token minted for the disclosed
     * credential dies on its next request instead of living out its TTL.
     */
    @Transactional
    public synchronized Map<String, Object> rewrite(String username, String rawPassword) {
        if (phase.get() == Phase.REWRITTEN) {
            throw new CpApiException(HttpStatus.CONFLICT, CODE_ALREADY_REWRITTEN,
                    "The first-run account was already rewritten for this boot");
        }
        User admin = requireSingleSeededAccount();
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "password is required");
        }
        if (rawPassword.length() < PASSWORD_MIN || rawPassword.length() > PASSWORD_MAX) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "password must be between " + PASSWORD_MIN + " and " + PASSWORD_MAX
                            + " characters");
        }
        String resolvedUsername = admin.getUsername();
        if (username != null && !username.isBlank()) {
            resolvedUsername = NameFormat.require(username, "username", NameFormat.USERNAME_MAX_LENGTH);
            if (!resolvedUsername.equals(admin.getUsername())
                    && users.existsByUsername(resolvedUsername)) {
                throw new CpApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN",
                        "Username already taken");
            }
        }
        admin.setUsername(resolvedUsername);
        admin.setPasswordHash(passwordEncoder.encode(rawPassword));
        admin.bumpTokenVersion();
        admin.bumpSessionVersion();
        User saved = users.save(admin);
        if (calendarIdentity != null) {
            calendarIdentity.ensurePrincipalDefault("human", saved.getId());
        }
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("email", saved.getEmail());
        account.put("username", saved.getUsername());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", account);
        body.put("secretRevoked", true);
        if (loginSession != null) {
            // Same token pair + user projection as POST /auth/login. Never log the values: the
            // response is the only carrier, and the caller receives it over the loopback face.
            body.putAll(loginSession.apply(saved));
        }
        updateLauncherCredentials(saved.getUsername(), rawPassword);
        phase.set(Phase.REWRITTEN);
        acknowledgeMarker();
        log.info("[LIFECYCLE] service=cp event=first_run_account_rewritten target={}", saved.getId());
        return body;
    }

    /**
     * PLAN-0614: the sign-in response carries the account's first active workspace. Sharing this
     * exact resolver with {@code /auth/login} is what makes the rewrite response structurally
     * identical rather than merely similar.
     */
    static Map<String, Object> issueLoginSession(AuthService authService,
                                                 WorkspaceService workspaceService,
                                                 User user) {
        String workspaceId = workspaceService == null ? null
                : workspaceService.firstActiveWorkspace(user.getId().toString())
                        .map(workspace -> workspace.getId().toString())
                        .orElse(null);
        AuthResponse tokens = authService.issueTokens(user, workspaceId);
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("accessToken", tokens.getAccessToken());
        session.put("refreshToken", tokens.getRefreshToken());
        session.put("expiresIn", tokens.getExpiresIn());
        session.put("tokenType", tokens.getTokenType());
        session.put("user", tokens.getUser());
        session.put("workspaceId", tokens.getWorkspaceId());
        return session;
    }

    /**
     * The single-user-count gate (D-1535 ③): disclosure is only meaningful while the seeded admin is
     * the instance's only account. A second account means the first run is over.
     */
    private User requireSingleSeededAccount() {
        if (!seedAdmin) {
            throw notAvailable("cp.bootstrap.seed-admin is off; the first account is created through"
                    + " /onboarding and there is no generated credential to disclose");
        }
        long accounts = users.count();
        if (accounts != 1) {
            throw notAvailable("the instance holds " + accounts
                    + " accounts; first-run disclosure needs exactly the seeded one");
        }
        Optional<LauncherCredentials> launcher = readLauncherCredentials(credentialsDir);
        if (launcher.isPresent()) {
            Optional<User> byUsername = users.findByUsername(launcher.get().username());
            if (byUsername.isPresent() && byUsername.get().isUsable()) {
                return byUsername.get();
            }
            if (launcher.get().email() != null && !launcher.get().email().isBlank()) {
                Optional<User> byEmail = users.findByEmail(launcher.get().email());
                if (byEmail.isPresent() && byEmail.get().isUsable()) {
                    return byEmail.get();
                }
            }
        }
        return users.findByEmail(SEEDED_ADMIN_EMAIL)
                .filter(User::isUsable)
                .orElseThrow(() -> notAvailable("the seeded admin account is absent or not usable"));
    }

    private void updateLauncherCredentials(String username, String password) {
        if (credentialsDir == null) {
            return;
        }
        Path file = credentialsDir.resolve(ADMIN_CREDENTIALS_FILE);
        Optional<LauncherCredentials> existing = readLauncherCredentials(credentialsDir);
        if (existing.isEmpty()) {
            return;
        }
        LauncherCredentials current = existing.get();
        LauncherCredentials updated = new LauncherCredentials(
                current.version(), current.email(), username, password,
                current.loginUrl(), current.generatedAt());
        try {
            Files.writeString(file, JSON.writeValueAsString(updated) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException failure) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "FIRST_RUN_CREDENTIAL_WRITE_FAILED",
                    "The first-run credential file could not be updated");
        }
    }

    private void acknowledgeMarker() {
        if (credentialsDir == null) {
            return;
        }
        Path pending = credentialsDir.resolve(FIRST_RUN_PENDING_FILE);
        Path acknowledged = credentialsDir.resolve(FIRST_RUN_ACKNOWLEDGED_FILE);
        if (!Files.isRegularFile(pending)) {
            return;
        }
        try {
            Files.move(pending, acknowledged, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            log.warn("first-run: could not record acknowledgement marker {}", pending);
        }
    }

    private static CpApiException notAvailable(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, CODE_NOT_AVAILABLE, detail);
    }

    private static CpApiException alreadyDisclosed() {
        return new CpApiException(HttpStatus.GONE, CODE_ALREADY_DISCLOSED,
                "The first-run credential was already disclosed for this boot; it is never repeated");
    }
}
