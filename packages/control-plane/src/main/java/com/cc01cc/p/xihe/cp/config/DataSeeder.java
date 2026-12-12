package com.cc01cc.p.xihe.cp.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

@Component
public class DataSeeder implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);
    private static final int PASSWORD_BYTES = 24;
    private static final SecureRandom RANDOM = new SecureRandom();
    static final UUID ROOT_ORG_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e1");
    private static final String HUMAN = "human";
    private static final String ADMIN_PASSWORD =
            resolveSeededPassword(
                    () -> System.getenv("XIHE_DEV_ADMIN_PASSWORD"),
                    () -> System.getProperty("XIHE_DEV_ADMIN_PASSWORD"),
                    DataSeeder::generatePassword);
    private static final boolean ADMIN_PASSWORD_GENERATED = !isPasswordConfigured(
            () -> System.getenv("XIHE_DEV_ADMIN_PASSWORD"),
            () -> System.getProperty("XIHE_DEV_ADMIN_PASSWORD"));
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final GrantDefaultService grantDefaultService;
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService instanceOwnershipService;
    private final com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog systemGrantPresetCatalog;
    private final OrgUnitReadRepository orgUnits;
    private final OrgUnitMemberRepository orgUnitMembers;
    private final boolean postgres;
    private final boolean seedAdmin;
    private final FirstRunContentSeeder contentSeeder;
    private final CalendarIdentitySupport calendars;
    public DataSeeder(UserRepository userRepository, PasswordEncoder passwordEncoder,
                      GrantDefaultService grantDefaultService,
                      com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService instanceOwnershipService,
                      com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog systemGrantPresetCatalog,
                      OrgUnitReadRepository orgUnits, OrgUnitMemberRepository orgUnitMembers,
                      FirstRunContentSeeder contentSeeder, CalendarIdentitySupport calendars,
                      @Value("${spring.datasource.url:}") String datasourceUrl,
                      @Value("${cp.bootstrap.seed-admin:false}") boolean seedAdmin) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.grantDefaultService = grantDefaultService;
        this.instanceOwnershipService = instanceOwnershipService;
        this.systemGrantPresetCatalog = systemGrantPresetCatalog;
        this.orgUnits = orgUnits;
        this.orgUnitMembers = orgUnitMembers;
        this.postgres = datasourceUrl != null
                && (datasourceUrl.startsWith("jdbc:postgresql:")
                || datasourceUrl.startsWith("jdbc:tc:postgresql:"));
        this.seedAdmin = seedAdmin;
        this.contentSeeder = contentSeeder;
        this.calendars = calendars;
    }
    static String seededAdminPassword() {
        return ADMIN_PASSWORD;
    }
    @Override
    @Transactional
    public void run(String... args) {
        systemGrantPresetCatalog.ensureSeeded();
        if (!seedAdmin) {
            log.info("Skipped the seeded admin: cp.bootstrap.seed-admin=false (set"
                    + " XIHE_SEED_ADMIN=true, plus XIHE_DEV_ADMIN_PASSWORD, to create"
                    + " admin@xihe.local on the next start; see DEV-002 §首跑建号)."
                    + " The instance stays uninitialized so /onboarding can create the first account.");
            return;
        }
        User admin = userRepository.findByEmail("admin@xihe.local").orElse(null);
        if (admin == null) {
            FirstRunAccountService.LauncherCredentials launcher = launcherCredentials();
            String email = launcher != null && launcher.email() != null && !launcher.email().isBlank()
                    ? launcher.email()
                    : "admin@xihe.local";
            String username = launcher != null && launcher.password() != null
                    && launcher.password().equals(ADMIN_PASSWORD)
                    && launcher.username() != null && !launcher.username().isBlank()
                    ? launcher.username()
                    : User.defaultUsernameFromEmail(email);
            admin = new User(email, passwordEncoder.encode(ADMIN_PASSWORD), "Admin", username);
            admin = userRepository.save(admin);
            log.info("Seeded default admin user: {}", email);
            logSeededPasswordDisclosure(true);
        } else {
            logSeededPasswordDisclosure(false);
        }
        instanceOwnershipService.ensureAssigned(admin, admin.getId().toString());
        grantDefaultService.ensureInstanceSuperAdmin(admin);
        placeHumanInRootUnit(admin);
        calendars.ensurePrincipalDefault("human", admin.getId());
        contentSeeder.seed(admin);
    }
    private static FirstRunAccountService.LauncherCredentials launcherCredentials() {
        return FirstRunAccountService
                .readLauncherCredentials(FirstRunAccountService.credentialsDir(FirstRunLocalAccess::envValue))
                .orElse(null);
    }
    public void placeHumanInRootUnit(User admin) {
        if (!postgres) {
            return;
        }
        if (orgUnits.findUnit(ROOT_ORG_UNIT_ID).isEmpty()) {
            log.warn("Org-unit root seed missing: V167 did not run on this database,"
                    + " so the first human stays unplaced (org members page will be empty)");
            return;
        }
        orgUnitMembers.place(HUMAN, admin.getId(), ROOT_ORG_UNIT_ID);
    }
    void logSeededPasswordDisclosure(boolean created) {
        if (!ADMIN_PASSWORD_GENERATED) {
            log.info("Seeded admin password: from XIHE_DEV_ADMIN_PASSWORD (env or .env chain);"
                    + " the value is not logged.");
            return;
        }
        if (created) {
            log.warn("Seeded admin password was GENERATED for this boot (XIHE_DEV_ADMIN_PASSWORD was"
                    + " not set); the value is not logged and this class does not persist it. Run"
                    + " `mise run reset-admin` to set a known one (it resolves the single-source"
                    + " chain and writes .local/dev/admin-password), or set"
                    + " XIHE_DEV_ADMIN_PASSWORD to pin it across restarts.");
            return;
        }
        log.warn("admin@xihe.local already existed, so this boot's GENERATED password was not applied"
                + " and that row's password is unknown to this process (it is not logged either)."
                + " Set a known one with `mise run reset-admin` (XIHE_RESET_ADMIN_PASSWORD).");
    }
    static boolean isPasswordConfigured(java.util.function.Supplier<String> env,
                                       java.util.function.Supplier<String> property) {
        String configured = env.get();
        if (configured == null || configured.isBlank()) {
            configured = property.get();
        }
        return configured != null && !configured.isBlank();
    }
    private static String generatePassword() {
        byte[] bytes = new byte[PASSWORD_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    static String resolveSeededPassword(java.util.function.Supplier<String> env,
                                        java.util.function.Supplier<String> property,
                                        java.util.function.Supplier<String> random) {
        String configured = env.get();
        if (configured == null || configured.isBlank()) {
            configured = property.get();
        }
        return configured == null || configured.isBlank() ? random.get() : configured;
    }
}
