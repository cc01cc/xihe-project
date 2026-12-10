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

    /**
     * PLAN-0773 M1-6 (task-260): the root unit seeded by {@code V167__plan0773_org_unit_seed_root.sql}.
     * The id is duplicated here on purpose and it must stay equal to the migration's literal: the
     * migration cannot write the membership (no user row exists at migration time), and this class
     * cannot guess a unit id (a "the root" query is ambiguous once a second root exists). One fixed
     * value is the only thing both halves can agree on; {@code V167}'s header explains the choice.
     */
    static final UUID ROOT_ORG_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e1");

    private static final String HUMAN = "human";
    // PLAN-0547: three-tier resolution (OS env > system property > random). The system
    // property tier makes the DotenvLoader .env chain reachable — DotenvLoader.load runs
    // first in CpApplication.main(), before this class initializes inside Spring, and
    // writes .env* file values into system properties (never over OS env).
    private static final String ADMIN_PASSWORD =
            resolveSeededPassword(
                    () -> System.getenv("XIHE_DEV_ADMIN_PASSWORD"),
                    () -> System.getProperty("XIHE_DEV_ADMIN_PASSWORD"),
                    DataSeeder::generatePassword);

    /**
     * task-172 follow-up (Lead ruling 2026-11-15): did {@link #ADMIN_PASSWORD} come from
     * configuration, or was it minted for this boot? Only a <b>generated</b> value may ever be
     * printed — an operator-supplied one is that operator's secret and stays out of the log.
     *
     * <p><b>Why print the generated one at all.</b> With {@code cp.bootstrap.seed-admin=true} and no
     * {@code XIHE_DEV_ADMIN_PASSWORD}, the resolver falls through to {@link #generatePassword} and
     * nobody can learn the password: the account exists, the operator cannot log in, and
     * {@code reset-admin} only UPDATEs (missing row ⇒ exit 3, but here the row exists with an
     * unknown hash). "A seeded account nobody can use" is a worse failure than "no account",
     * because {@code bootstrap-status} reports {@code initialized: true} and the /onboarding path is
     * already closed. So the generated value is disclosed exactly once, at creation, at WARN.
     */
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
    /**
     * Whether the org-unit seed can run at all. {@code org_units} exists only on PostgreSQL: it is
     * an ltree table with no JPA entity, so the H2 profile (schema built from the entities,
     * Flyway disabled) does not have it. Asking before querying keeps a PostgreSQL-only seed from
     * turning every H2 test into a context-startup failure.
     */
    private final boolean postgres;
    /**
     * task-172 (D-1532 ④ / user ruling 39D-2): whether this start should seed the convenience
     * admin. Default **false** — a fresh installation must stay with zero accounts so
     * {@code GET /api/v1/auth/bootstrap-status} reports {@code initialized: false} and the UI
     * enters {@code /onboarding} to create the first account. Until task-172 this class seeded
     * unconditionally, which made {@code initialized} true forever and left the first-run path
     * unreachable.
     */
    private final boolean seedAdmin;
    /**
     * task-148 (DSD-1513): the first-run content group — one default workspace, one instance provider
     * connection and three Agent subjects. It lives in its own component because it needs the running
     * runtime (the direct-attach capability probe), the provider catalog and the org units, and
     * because the onboarding path (task-183) must be able to trigger it without this class.
     */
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
        // PLAN-0610 T1.2: the built-in access-role catalog. V87 seeds it on PostgreSQL; this call
        // makes the same catalog present on a schema built from the entities (H2 profile, Flyway
        // disabled) and is a no-op on an already migrated database.
        systemGrantPresetCatalog.ensureSeeded();
        // task-172 (D-1532 ④): the seeded admin is an **opt-in convenience**, never the
        // first-run path. Seeding it unconditionally made hasAnyUser() true on an empty
        // database, so /onboarding could never be reached. With the switch off the instance
        // stays "uninitialized" on purpose: the first account is created by the onboarding
        // flow, which is also the only way an operator without the env var gets in.
        if (!seedAdmin) {
            log.info("Skipped the seeded admin: cp.bootstrap.seed-admin=false (set"
                    + " XIHE_SEED_ADMIN=true, plus XIHE_DEV_ADMIN_PASSWORD, to create"
                    + " admin@xihe.local on the next start; see DEV-002 §首跑建号)."
                    + " The instance stays uninitialized so /onboarding can create the first account.");
            return;
        }
        // PLAN-0758: with the switch on, a fresh instance gets the seeded dev admin so the
        // onboarding path can start from it (dev/test/demo convenience).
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
        // PLAN-0580: V85's backfill runs before any account exists on a fresh
        // database, so the seeded admin must claim ownership afterwards. The call
        // is idempotent and never overwrites a pointer moved through the API.
        //
        // Order is frozen by spec `authorization.md` §4「实例级写互斥」: the lock
        // order MUST be `instance_owner` -> target `users` row. `ensureUserDefault`
        // locks the `users` row first, so claiming ownership afterwards would take
        // the two locks in the opposite order and form a deadlock pair with
        // the binding write paths, which follow the frozen order. Swapping is
        // safe: `ensureAssigned` only needs the persisted admin row, never the
        // default grant.
        instanceOwnershipService.ensureAssigned(admin, admin.getId().toString());
        // PLAN-0610 T1.9: a fresh instance starts with a SUPER_ADMIN binding (invariant I1), not a
        // plain ADMIN. Idempotent, and it materializes the role atoms in the same transaction.
        grantDefaultService.ensureInstanceSuperAdmin(admin);
        // PLAN-0773 M1-6 (task-260): the second half of the org-unit seed. V167 creates the root
        // unit; this places the seeded admin in it. Both halves are seeds, and a seed is worth
        // nothing if the subject is missing (an empty tree 404s the page that needs it) or if the
        // placement is not re-runnable (a restart must not duplicate or move it).
        placeHumanInRootUnit(admin);
        calendars.ensurePrincipalDefault("human", admin.getId());
        // DSD-1513 (task-148): the content group rides on the seeded admin, so it must stay inside
        // this branch — an instance that is still uninitialised (seed-admin=false, the product
        // default) is seeded by the onboarding path instead (task-183). The call is idempotent and
        // gates itself on cp.bootstrap.seed-content.
        contentSeeder.seed(admin);
    }

    private static FirstRunAccountService.LauncherCredentials launcherCredentials() {
        return FirstRunAccountService
                .readLauncherCredentials(FirstRunAccountService.credentialsDir(FirstRunLocalAccess::envValue))
                .orElse(null);
    }

    /**
     * M1-6: hang the seeded admin on the root unit. Idempotent because
     * {@link OrgUnitMemberRepository#place} is an upsert on {@code (member_kind, member_id)} --
     * a restart rewrites the same row to the same value instead of inserting a second one.
     *
     * <p><b>Why not in the migration.</b> {@code org_unit_members.member_id} references a user that
     * has to exist first, and no migration in this repository has ever inserted a user
     * ({@code User.id} is {@code GenerationType.UUID}, i.e. minted at runtime). A migration that
     * invented an account would be inventing a subject, not seeding one. V85 documents the same
     * split for instance ownership: the schema half runs before any account exists, the account
     * half runs here.</p>
     *
     * <p><b>Why the existence check.</b> {@code org_unit_members.org_unit_id} has a FK to
     * {@code org_units} (V164). If the root row were ever removed by hand, an unconditional place
     * would fail the whole startup transaction on a FK violation and take the admin seed with it.
     * A missing root means "this database was not seeded", which is reported, not crashed on.</p>
     *
     * <p><b>Consequence worth knowing</b> (it is a rule of {@code OrgUnitAccess}, not a side
     * effect invented here): once the admin has a membership row, its
     * scope becomes that unit's subtree instead of the whole tree, so {@code create(name, null)} --
     * which requires {@code scope.wholeTree()} -- is no longer available to it. Units are then
     * created <i>under</i> the root, which is what the tree is for; the instance-level atom still
     * lets a non-member create roots.</p>
     */
    public void placeHumanInRootUnit(User admin) {
        if (!postgres) {
            // H2 profile: org_units is an ltree table with no JPA entity, so it is absent here.
            return;
        }
        if (orgUnits.findUnit(ROOT_ORG_UNIT_ID).isEmpty()) {
            log.warn("Org-unit root seed missing: V167 did not run on this database,"
                    + " so the first human stays unplaced (org members page will be empty)");
            return;
        }
        orgUnitMembers.place(HUMAN, admin.getId(), ROOT_ORG_UNIT_ID);
    }

    /**
     * Report <b>where</b> the seeded admin's password came from — never the value itself.
     *
     * <p>D-1753 ② (task-62): the generated branch used to WARN the value "printed exactly once"
     * into {@code cp.out.log}. That log is a <b>permanent-retention</b> surface, so a one-time
     * disclosure there outlives the 0600 note file it was meant to complement. No branch logs the
     * value any more.</p>
     *
     * <p><b>Consequence, stated rather than hidden:</b> a boot that generates a password now reveals
     * it nowhere, so the recovery path is a command — {@code mise run reset-admin} resolves the
     * single-source chain and writes {@code .local/dev/admin-password} — or pinning
     * {@code XIHE_DEV_ADMIN_PASSWORD}. This class does <b>not</b> write that file (it has no file
     * I/O at all); the write belongs to {@code scripts/lib/dev-admin-password.mjs}. Saying "already
     * persisted" here would be a false signal.</p>
     *
     * <p>Package-visible so {@code DataSeederPasswordResolutionTest} can capture the emitted log
     * events and assert the value is absent.</p>
     *
     * @param created {@code true} when this boot inserted the row; {@code false} when an existing
     *                row was reused, where this boot's value was never applied.
     */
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

    /**
     * PLAN-0547 priority contract, split out so the "was it generated?" question and the value
     * itself cannot drift apart: both consult the same two suppliers in the same order.
     */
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

    /**
     * PLAN-0547: package-visible pure resolver so tests can pin the priority contract
     * (OS env > system property > random) without touching global state.
     */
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

