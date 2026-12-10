package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacelessDefaultRoster;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.skill.FirstRunSkillSeeder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.env.Environment;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * DSD-1513 / task-148: the first-run <b>content</b> seed — one default Workspace, two instance
 * provider connections (task-944: DeepSeek + OpenCode Go, both credential-free until an operator
 * binds a key) and three Agent subjects (Lead / WorkerA / WorkerB).
 *
 * <h2>Two product-path callers (task-18)</h2>
 * <p>{@link DataSeeder} runs it right after the <em>seeded</em> admin exists
 * ({@code cp.bootstrap.seed-admin=true}, the packaged launcher's lane), and
 * {@link FirstRunContentSeedTrigger} runs it from the real first-install flow — the onboarding
 * {@code POST /api/v1/auth/register} that creates the first account when the seed-admin switch is off
 * (the shipped default). Both callers are idempotent through the keys below and both are gated by
 * {@code cp.bootstrap.seed-content}.</p>
 *
 * <h2>Model intent (task-18 J4)</h2>
 * <p>The subjects' model intent comes from the provider catalog
 * ({@link FirstRunSeedModelIntent}); when the catalog declares no model id for the provider it is
 * left empty and reported as "待绑定" — never a literal name nothing can resolve.</p>
 *
 * <h2>Table split (DSD-1520 D1, unchanged)</h2>
 * <p>{@code org_units} rows are static and therefore live in {@code V181} SQL; everything this class
 * writes needs the runtime (the admin's id, the instance identity, the provider catalog, the
 * workspace root on disk) and therefore lives here. The two halves write disjoint tables — this is
 * not a double write of the same rows.</p>
 *
 * <h2>Idempotency keys (second start must insert nothing)</h2>
 * <ul>
 *   <li><b>Workspace</b> — {@code workspaces.create_idempotency_key = "first-run-seed-default-workspace"}. The
 *       lookup {@code findByCreateIdempotencyKeyAndDeletedAtIsNull} runs first, and
 *       {@link WorkspaceService#createWorkspace} is itself idempotent on that key, so a restart (or a
 *       crash between insert and commit) converges instead of duplicating.</li>
 *   <li><b>Provider connections</b> — the natural unique key
 *       {@code (owner_type=INSTANCE, owner_id=<instance identity>, provider_id=<deepseek|opencode-go>, connection_key="default")},
 *       which is also the uniqueness the provider face enforces ({@code KeyConflictException}).
 *       Existing databases keep whatever connections they already have: the seed never deletes or
 *       rewrites a row (task-944: dropping the old Ollama default is a fresh-install fact only).</li>
 *   <li><b>Agent subjects</b> — the subject name is not unique in the schema, so the key is
 *       "created by the seed admin and carries one of the three seed names"; the lookup is
 *       {@code findByCreatedByUserId(admin)} plus a name compare. A found row is reused for
 *       placement repair, but it is never renamed and a present membership is never moved.</li>
 * </ul>
 * <p>The emptiness gate ({@code cp.bootstrap.seed-content=auto}) short-circuits before any write on
 * an instance that already has content, so the keys above are the second line of defence rather than
 * the only one.</p>
 *
 * <h2>Degradation points</h2>
 * <p>All of them sit <i>before</i> the corresponding write and only warn: this method runs inside
 * {@link DataSeeder}'s transaction, so catching a failure after a write would already have marked
 * that transaction rollback-only and turn the whole boot into an {@code UnexpectedRollbackException}.
 * Anything not listed here fails fast on purpose.</p>
 */
@Component
public class FirstRunContentSeeder {

    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeeder.class);
    /** task-1727: first-run Agent binding is incomplete, not a provider failure. */
    public static final String FIRST_RUN_AGENT_BINDING_FAILED_CODE = "FIRST_RUN_AGENT_BINDING_FAILED";
    /** task-1854: stable, actionable copy; provider and principal diagnostics stay in logs. */
    static final String PROVIDER_REQUIRED_DETAIL =
            "Choose a provider and a model declared by the provider catalog, then retry.";

    /** Independently retryable first-run units. Order is the dependency order. */
    static final String GROUP_CONNECTIONS = "connections";
    static final String GROUP_SUBJECTS = "subjects";
    static final String GROUP_GRANTS = "grants";
    static final String GROUP_DEFAULT_AGENT_SET = "defaultAgentSet";
    static final String GROUP_WORKSPACE = "workspace";
    static final String GROUP_SKILLS = "skills";
    static final List<String> SEED_GROUPS = List.of(
            GROUP_CONNECTIONS, GROUP_SUBJECTS, GROUP_GRANTS,
            GROUP_DEFAULT_AGENT_SET, GROUP_WORKSPACE, GROUP_SKILLS);

    static final String STATUS_COMPLETE = "complete";
    static final String STATUS_PENDING = "pending";
    static final String STATUS_SKIPPED = "skipped";
    static final String STATUS_FAILED = "failed";

    private static final String STATUS_FILE = ".first-run-seed-status.properties";

    /** {@code cp.bootstrap.seed-content}: {@code auto} (product default) | {@code true} | {@code false}. */
    static final String MODE_AUTO = "auto";
    static final String MODE_TRUE = "true";
    static final String MODE_FALSE = "false";

    /** {@code org_unit_members.member_kind} for an Agent subject (the other legal value is "human"). */
    static final String AGENT_MEMBER_KIND = "agent_principal";

    static final String LEAD_NAME = "Lead";
    static final List<String> WORKER_NAMES = List.of("WorkerA", "WorkerB");

    /**
     * task-2181: the four system guards are default <b>provided</b> members, not per-session
     * default participants. They are created from the V276/V280 templates as
     * {@code origin=SYSTEM_PRESET} + {@code preset_id}; nothing here binds, enables or subscribes.
     */
    record GuardSeed(String name, UUID templateId, UUID presetId) {
    }

    static final List<GuardSeed> GUARD_SEEDS = List.of(
            new GuardSeed("DecisionGuard",
                    UUID.fromString("00000000-0000-4000-8000-0000000000c1"),
                    UUID.fromString("00000000-0000-4000-8000-0000000000b1")),
            new GuardSeed("ContextGuard",
                    UUID.fromString("00000000-0000-4000-8000-0000000000c2"),
                    UUID.fromString("00000000-0000-4000-8000-0000000000b2")),
            new GuardSeed("ToolGuard",
                    UUID.fromString("00000000-0000-4000-8000-0000000000c3"),
                    UUID.fromString("00000000-0000-4000-8000-0000000000b3")),
            new GuardSeed("SkillGuard",
                    UUID.fromString("00000000-0000-4000-8000-0000000000c4"),
                    UUID.fromString("00000000-0000-4000-8000-0000000000b4")));

    /** task-1675: the persona bodies are seed resources, not Java string literals. */
    static final String LEAD_PERSONA_RESOURCE = "agent-personas/lead.md";
    static final String WORKER_A_PERSONA_RESOURCE = "agent-personas/worker-a.md";
    static final String WORKER_B_PERSONA_RESOURCE = "agent-personas/worker-b.md";

    /**
     * task-994 (user ruling 2026-11-24, option A): a fresh install grants instance-scope
     * {@code WS_RUNNER} to the <b>Lead</b> subject only. Execution is a two-level authorization —
     * instance reach ({@code WS_RUNNER}) plus the workspace cap — so without this binding a
     * freshly seeded Lead can never run a command (task-987 / DSD-1500). Workers keep the
     * minimum surface: they are deliberately <b>not</b> granted exec.
     */
    static final UUID WS_RUNNER_ID = SystemGrantPresetCatalog.WS_RUNNER_ID;

    /** Audit action of the seeded exec grant (same vocabulary the runtime binding API writes). */
    static final String AUDIT_EXEC_SEED = "agent_principal_role_bind";
    static final String AUDIT_RESOURCE_ROLE_BINDING = "role_binding";

    /** The three sentinel ids {@code V181} inserts; the placement below must not invent its own. */
    static final UUID LEADERS_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e2");
    static final UUID EXECUTION_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e3");
    /** task-1909/V275 seeds the central group; task-2200 places guards there and nowhere else. */
    static final UUID CENTRAL_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e4");

    /**
     * task-944: the two instance-layer defaults a fresh install ships with. Both are OpenAI
     * compatible and are seeded <b>without a credential</b> (the operator binds one later), which is
     * why the rows are written {@code UNVERIFIED} instead of {@code VERIFYING}/{@code READY}.
     *
     * <p>{@code connection_key} stays {@code default} for both: the natural unique key is
     * {@code (owner, provider_id, connection_key)}, so two providers can share the key without
     * colliding.</p>
     */
    record SeedConnection(String providerId, String label) {
    }

    static final List<SeedConnection> SEED_CONNECTIONS = List.of(
            new SeedConnection("deepseek", "DeepSeek"),
            new SeedConnection("opencode-go", "OpenCode Go"));

    static final String CONNECTION_KEY = "default";

    /**
     * task-18 J4: the greppable "待绑定" marker. It is a log/diagnostic fact, not a
     * {@link #lastRunWarnings()} entry: that list is the degradation contract the backfill test
     * asserts, and "the catalog declares no model id" is a state, not a failure.
     */
    static final String MODEL_INTENT_PENDING = "seed-content: model intent 待绑定"
            + " -- the provider catalog declares no model id for this provider"
            + " (modelDiscovery=remote-models); bind one in the provider face after the runtime answers";

    static final String WORKSPACE_NAME = "Default workspace";
    static final String WORKSPACE_DESCRIPTION = "Seeded on first start so the first session has somewhere to run.";
    static final String WORKSPACE_IDEMPOTENCY_KEY = "first-run-seed-default-workspace";
    static final String WORKSPACE_STORAGE_MODE = "direct_attach";
    /**
     * Deliberately {@code null}: the execution mode is whatever the existing creation path derives for
     * {@code direct_attach} ({@link WorkspaceService}'s own default), so this file never names a
     * backend. Two reasons stand: (a) the backend literals are pinned to the workspace environment
     * surface by {@code policy/SessionTierResolutionTest} — a fourth appearance point is a redesign,
     * not a convenience add; (b) DEV-031 §5 reserves bare host execution for an explicit user choice,
     * which a first-run seed is by definition not.
     */
    static final String WORKSPACE_EXECUTION_MODE = null;

    /** The log line the H2 lane is judged by (DSD-1513 judge 4: an explicit return is allowed). */
    static final String H2_SKIP_MESSAGE = "seed-content: skipped on this non-PostgreSQL (H2) database -- DSD-1513 judge 4"
            + " allows the explicit return, so the H2 lane does not run the content seed;"
            + " the seeded workspace, connection and org units are PostgreSQL-lane facts";

    static final String SKIPPED_NON_EMPTY = "seed-content skipped (non-empty instance)";

    /**
     * task-932 (D-1922), task-1477: the instance-layer key holding the <b>default agent set</b>. It
     * is the same domain/key pair both new-session roster paths read: the workspace-less path seeds
     * it directly, and the workspace-bound path intersects it with workspace admission before
     * snapshotting. It is deliberately not a third vocabulary — here the AGENT entries mean "the
     * agents a NEW workspace is bound to", and the write is materialized per workspace, never read
     * through at decision time.
     */
    static final String DEFAULT_SET_DOMAIN = WorkspacelessDefaultRoster.DOMAIN;
    static final String DEFAULT_SET_KEY = WorkspacelessDefaultRoster.KEY;

    private final WorkspaceService workspaceService;
    private final WorkspaceRepository workspaces;
    private final ProviderConnectionService providerConnectionService;
    private final ProviderConnectionRepository providerConnections;
    private final AgentPrincipalService agentPrincipalService;
    private final AgentTemplateService agentTemplateService;
    private final AgentPrincipalRepository agentPrincipals;
    private final OrgUnitReadRepository orgUnits;
    private final OrgUnitMemberRepository orgUnitMembers;
    private final InstanceIdentityService instanceIdentity;
    private final InstanceOwnershipService instanceOwnership;
    private final Environment environment;
    /** task-18 J4: the only source of the subjects' model intent (never a literal model name). */
    private final ProviderCatalogService providerCatalog;
    /** task-932: the writer of the instance-level default agent set. */
    private final ConfigService configService;
    /** task-994: instance-scope exec grant (Lead only) and its materialization. */
    private final GrantPresetBindingRepository presetBindings;
    private final GrantPresetRepository presets;
    private final PresetGrantMaterializer grantMaterializer;
    private final AuditLogger audit;
    private final FirstRunSkillSeeder skillSeeder;

    private final boolean postgres;
    private final String seedContent;
    private final String seedWorkspaceRoot;

    /** Warnings of the last run, for the first-run page (task-149); never null, never unmodifiable. */
    private final List<String> lastRunWarnings = new ArrayList<>();

    /** Per-group journal. DB rows remain the content truth; this only makes retries explicit. */
    private final Map<String, GroupStatus> groupStatuses = new LinkedHashMap<>();
    private boolean statusLoaded;
    private boolean seedInitialized;
    private boolean persistRegistered;

    /** task-18 J4: the last run left the subjects unbound ("待绑定") because the catalog had no model id. */
    private boolean lastModelIntentPending;

    record GroupStatus(String state, String lastError, Instant finishedAt) {
        static GroupStatus pending() {
            return new GroupStatus(STATUS_PENDING, null, null);
        }

        boolean terminal() {
            return STATUS_COMPLETE.equals(state) || STATUS_SKIPPED.equals(state);
        }
    }

    /**
     * What the journal divergence repair must re-run. The status file is a retry journal,
     * never the content truth: a database that lost the seeded subjects must not keep
     * answering "all groups are already terminal".
     */
    enum JournalRepair { NONE, ALL, SKILLS }

    private record DbTruth(boolean anyContent, boolean subjectsPresent,
                           boolean starterSkillsPresent, JournalRepair repair) {}

    /**
     * Pure decision (unit-tested): the seeded subjects are the anchor. If they are gone, the
     * database is not the one the journal describes, so every group is re-run (each group is
     * create-keyed and therefore idempotent). A missing starter-skill set alone re-runs only
     * the skills group. An operator who deleted a workspace or unbound the exec grant is not
     * fought here: those groups stay terminal on purpose.
     */
    static JournalRepair journalRepair(boolean anyContent, boolean subjectsPresent,
                                       boolean starterSkillsPresent) {
        if (!anyContent || !subjectsPresent) {
            return JournalRepair.ALL;
        }
        if (!starterSkillsPresent) {
            return JournalRepair.SKILLS;
        }
        return JournalRepair.NONE;
    }

    public FirstRunContentSeeder(WorkspaceService workspaceService,
                                 WorkspaceRepository workspaces,
                                 ProviderConnectionService providerConnectionService,
                                 ProviderConnectionRepository providerConnections,
                                 AgentPrincipalService agentPrincipalService,
                                 AgentTemplateService agentTemplateService,
                                 AgentPrincipalRepository agentPrincipals,
                                 OrgUnitReadRepository orgUnits,
                                 OrgUnitMemberRepository orgUnitMembers,
                                 InstanceIdentityService instanceIdentity,
                                 InstanceOwnershipService instanceOwnership,
                                 Environment environment,
                                 @Value("${spring.datasource.url:}") String datasourceUrl,
                                 @Value("${cp.bootstrap.seed-content:auto}") String seedContent,
                                 @Value("${cp.bootstrap.seed-workspace-root:}") String seedWorkspaceRoot,
                                 ProviderCatalogService providerCatalog,
                                 ConfigService configService,
                                 GrantPresetBindingRepository presetBindings,
                                 GrantPresetRepository presets,
                                 PresetGrantMaterializer grantMaterializer,
                                 AuditLogger audit,
                                 FirstRunSkillSeeder skillSeeder) {
        this.workspaceService = workspaceService;
        this.workspaces = workspaces;
        this.providerConnectionService = providerConnectionService;
        this.providerConnections = providerConnections;
        this.agentPrincipalService = agentPrincipalService;
        this.agentTemplateService = agentTemplateService;
        this.agentPrincipals = agentPrincipals;
        this.orgUnits = orgUnits;
        this.orgUnitMembers = orgUnitMembers;
        this.instanceIdentity = instanceIdentity;
        this.instanceOwnership = instanceOwnership;
        this.environment = environment;
        this.providerCatalog = providerCatalog;
        // Same predicate as DataSeeder: the org-unit tables and the org half of the seed only exist
        // on PostgreSQL, and the H2 lane runs with Flyway off (see AbstractWireMockTest's javadoc).
        this.postgres = datasourceUrl != null
                && (datasourceUrl.startsWith("jdbc:postgresql:") || datasourceUrl.startsWith("jdbc:tc:postgresql:"));
        this.seedContent = seedContent;
        this.seedWorkspaceRoot = seedWorkspaceRoot;
        this.configService = configService;
        this.presetBindings = presetBindings;
        this.presets = presets;
        this.grantMaterializer = grantMaterializer;
        this.audit = audit;
        this.skillSeeder = skillSeeder;
    }

    /** Warnings of the most recent {@link #seed(User)} call; empty when everything landed. */
    public List<String> lastRunWarnings() {
        return List.copyOf(lastRunWarnings);
    }

    /**
     * task-18 J4: {@code true} when the most recent run left the three subjects' model intent unbound
     * ("待绑定") because the provider catalog declared no model id. The DB reading is the same fact
     * ({@code default_model_provider}/{@code default_model_name} both {@code null}).
     */
    public boolean lastModelIntentPending() {
        return lastModelIntentPending;
    }

    /**
     * The status face for {@code GET /api/v1/auth/seed-status}. Group state is persisted below the
     * default workspace root, not inferred from "any row exists": the whole P0 was caused by one
     * global non-empty check turning every later group into a permanent no-op.
     */
    public synchronized Map<String, Object> statusSnapshot() {
        loadStatus();
        Map<String, Object> groups = new LinkedHashMap<>();
        for (String group : SEED_GROUPS) {
            GroupStatus status = groupStatuses.getOrDefault(group, GroupStatus.pending());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", status.state());
            row.put("lastError", status.lastError());
            row.put("finishedAt", status.finishedAt() == null ? null : status.finishedAt().toString());
            groups.put(group, row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> db = dbTruthSnapshot();
        result.put("initialized", seedInitialized);
        result.put("pending", needsRetry() || !"none".equals(db.get("journalRepair")));
        result.put("groups", groups);
        result.put("db", db);
        result.put("warnings", List.copyOf(lastRunWarnings));
        return result;
    }

    /**
     * Journal-vs-DB divergence, for the first-run page and the review-stack verifier.
     * The owner is the content seed's owner; without one there is nothing to compare.
     */
    private Map<String, Object> dbTruthSnapshot() {
        Map<String, Object> db = new LinkedHashMap<>();
        try {
            UUID owner = instanceOwnership.current().ownerUserId();
            if (owner == null) {
                db.put("checked", false);
                db.put("reason", "no instance owner");
                db.put("journalRepair", "none");
                return db;
            }
            DbTruth truth = readDbTruth(owner.toString());
            db.put("checked", true);
            db.put("anyContent", truth.anyContent());
            db.put("subjectsPresent", truth.subjectsPresent());
            db.put("starterSkillsPresent", truth.starterSkillsPresent());
            db.put("journalRepair", truth.repair().name().toLowerCase(Locale.ROOT));
        } catch (RuntimeException failure) {
            db.put("checked", false);
            db.put("reason", failure.getClass().getSimpleName());
            db.put("journalRepair", "none");
        }
        return db;
    }

    /** True while a group can still be completed without restarting CP. */
    public synchronized boolean needsRetry() {
        loadStatus();
        return SEED_GROUPS.stream()
                .map(group -> groupStatuses.getOrDefault(group, GroupStatus.pending()))
                .anyMatch(status -> !status.terminal());
    }

    /**
     * Retry admission is the journal <b>or</b> a journal-vs-DB divergence. Without the
     * second half, a database reset leaves the endpoint reporting {@code pending=true}
     * while {@link FirstRunContentSeedTrigger} keeps skipping the repair.
     */
    public synchronized boolean needsRepair() {
        loadStatus();
        if (needsRetry()) {
            return true;
        }
        try {
            UUID owner = instanceOwnership.current().ownerUserId();
            return owner != null && readDbTruth(owner.toString()).repair() != JournalRepair.NONE;
        } catch (RuntimeException failure) {
            logger.warn("seed-content: could not compare the journal with the database ({})",
                    failure.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Seeds the content group for {@code admin}, in the caller's transaction. Idempotent: see the
     * class javadoc for the three keys, and reads {@code cp.bootstrap.seed-content} for the gate.
     */
    public synchronized void seed(User admin) {
        loadStatus();
        lastRunWarnings.clear();
        lastModelIntentPending = false;
        if (!postgres) {
            markAll(STATUS_SKIPPED, H2_SKIP_MESSAGE);
            logger.info(H2_SKIP_MESSAGE);
            persistAfterTransaction();
            return;
        }
        String mode = normalizeMode(seedContent);
        if (MODE_FALSE.equals(mode)) {
            markAll(STATUS_SKIPPED, "cp.bootstrap.seed-content=false");
            logger.info("seed-content: disabled by cp.bootstrap.seed-content=false");
            persistAfterTransaction();
            return;
        }
        if (!seedInitialized) {
            if (MODE_AUTO.equals(mode) && hasSeededContent()) {
                markAll(STATUS_SKIPPED, SKIPPED_NON_EMPTY);
                seedInitialized = true;
                logger.info(SKIPPED_NON_EMPTY);
                persistAfterTransaction();
                return;
            }
            markAll(STATUS_PENDING, null);
            seedInitialized = true;
        } else if (MODE_AUTO.equals(mode) && !needsRetry()) {
            DbTruth truth = readDbTruth(admin.getId().toString());
            if (truth.repair() == JournalRepair.NONE) {
                logger.info("seed-content: all groups are already terminal and the database still has the seeded content");
                // Persist this run's empty warning list; otherwise the previous divergence
                // warning would be re-read on every boot and shown as if it were current.
                persistAfterTransaction();
                return;
            }
            warn("seed-content: journal says complete but the database disagrees"
                    + " (anyContent=" + truth.anyContent()
                    + " subjects=" + truth.subjectsPresent()
                    + " starterSkills=" + truth.starterSkillsPresent()
                    + "); re-running " + truth.repair().name().toLowerCase(Locale.ROOT));
            if (truth.repair() == JournalRepair.ALL) {
                markAll(STATUS_PENDING, null);
            } else {
                record(GROUP_SKILLS, STATUS_PENDING, null);
            }
        }
        String previousUser = TenantContext.getUserId();
        TenantContext.setUserId(admin.getId().toString());
        try {
            ProviderConnection connection = groupConnections();
            groupSubjects(admin, connection);
            groupExecGrant(admin);
            // task-932 order matters: the default agent set NAMES the seeded subjects, so it can only be
            // written after they exist, and the seeded workspace must be created after it so that the
            // ordinary workspace-creation path materializes it. The seed deliberately does not write
            // workspace_agents rows itself — one code path, one set of gates (D-1922).
            groupDefaultAgentSet(admin);
            groupWorkspace(admin);
            groupSkills(admin);
        } finally {
            if (previousUser == null) {
                TenantContext.clear();
            } else {
                TenantContext.setUserId(previousUser);
            }
        }
        persistAfterTransaction();
        logger.info("seed-content: grouped seed finished (provider connections={}, subjects={}) warnings={} pending={}",
                SEED_CONNECTIONS.size(),
                WORKER_NAMES.size() + 1, lastRunWarnings.size(), needsRetry());
    }

    /**
     * {@code auto} = seed only an empty instance; {@code true} = also fill the parts a legacy database
     * is missing (each part is keyed, so nothing is duplicated); {@code false} = never seed here.
     */
    private String normalizeMode(String value) {
        if (value == null || value.isBlank()) {
            return MODE_AUTO;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized) || "yes".equals(normalized) || "1".equals(normalized)) {
            return MODE_TRUE;
        }
        if ("false".equals(normalized) || "no".equals(normalized) || "0".equals(normalized) || "off".equals(normalized)) {
            return MODE_FALSE;
        }
        if (!MODE_AUTO.equals(normalized)) {
            warn("seed-content: unknown cp.bootstrap.seed-content value '" + value + "', treated as auto");
        }
        return MODE_AUTO;
    }

    /**
     * First-run claim only. It deliberately does not gate later group retries: once the state file
     * exists, {@link #needsRetry()} decides what runs.
     */
    private boolean hasSeededContent() {
        return workspaces.count() > 0 || providerConnections.count() > 0 || agentPrincipals.count() > 0;
    }

    private DbTruth readDbTruth(String creatorUserId) {
        boolean anyContent = hasSeededContent();
        boolean subjectsPresent = seededSubjectsPresent(creatorUserId);
        // No skill seeder in this build = nothing this class can repair; do not loop forever.
        boolean starterSkillsPresent = skillSeeder == null || skillSeeder.starterSetPresent(creatorUserId);
        return new DbTruth(anyContent, subjectsPresent, starterSkillsPresent,
                journalRepair(anyContent, subjectsPresent, starterSkillsPresent));
    }

    private boolean seededSubjectsPresent(String creatorUserId) {
        Set<String> names = agentPrincipals.findByCreatedByUserId(creatorUserId).stream()
                .filter(principal -> principal.getDisabledAt() == null)
                .map(AgentPrincipal::getName)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return names.containsAll(seedSubjectNames());
    }

    private ProviderConnection groupConnections() {
        if (!shouldRun(GROUP_CONNECTIONS)) {
            return findPrimaryConnection();
        }
        int warningsBefore = lastRunWarnings.size();
        ProviderConnection connection = seedConnections();
        String warning = warningSince(warningsBefore);
        if (connection == null) {
            record(GROUP_CONNECTIONS, STATUS_PENDING, warning);
        } else {
            record(GROUP_CONNECTIONS, STATUS_COMPLETE, warning);
        }
        return connection;
    }

    private void groupSubjects(User admin, ProviderConnection connection) {
        if (!shouldRun(GROUP_SUBJECTS)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        boolean complete = seedSubjects(admin, connection);
        record(GROUP_SUBJECTS, complete ? STATUS_COMPLETE : STATUS_PENDING,
                warningSince(warningsBefore));
    }

    private void groupExecGrant(User admin) {
        if (!shouldRun(GROUP_GRANTS)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        seedExecGrant(admin);
        record(GROUP_GRANTS, STATUS_COMPLETE, warningSince(warningsBefore));
    }

    private void groupDefaultAgentSet(User admin) {
        if (!shouldRun(GROUP_DEFAULT_AGENT_SET)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        seedDefaultAgentSet(admin);
        seedDefaultAgentPrincipalId(admin);
        String warning = warningSince(warningsBefore);
        record(GROUP_DEFAULT_AGENT_SET,
                warning == null ? STATUS_COMPLETE : STATUS_SKIPPED, warning);
    }

    private void groupWorkspace(User admin) {
        if (!shouldRun(GROUP_WORKSPACE)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        Workspace workspace = seedWorkspace(admin);
        String warning = warningSince(warningsBefore);
        record(GROUP_WORKSPACE,
                workspace == null ? STATUS_PENDING : STATUS_COMPLETE, warning);
    }

    private void groupSkills(User admin) {
        if (!shouldRun(GROUP_SKILLS)) {
            return;
        }
        if (skillSeeder == null) {
            record(GROUP_SKILLS, STATUS_SKIPPED,
                    "starter Skill seeder is not installed in this build");
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        FirstRunSkillSeeder.Result result = skillSeeder.seed(admin);
        result.warnings().forEach(this::warn);
        String warning = warningSince(warningsBefore);
        record(GROUP_SKILLS,
                result.bindingsCreated() + result.bindingsExisting() == FirstRunSkillSeeder.STARTER_SKILLS.size()
                        ? STATUS_COMPLETE : STATUS_PENDING,
                warning);
    }

    private ProviderConnection findPrimaryConnection() {
        if (SEED_CONNECTIONS.isEmpty()) {
            return null;
        }
        try {
            String ownerId = instanceIdentity.ownerId();
            SeedConnection first = SEED_CONNECTIONS.getFirst();
            return providerConnections.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                    ProviderConnection.OWNER_INSTANCE, ownerId, first.providerId(), CONNECTION_KEY)
                    .orElse(null);
        } catch (IllegalStateException notSeededYet) {
            return null;
        }
    }

    private boolean shouldRun(String group) {
        return !groupStatuses.getOrDefault(group, GroupStatus.pending()).terminal();
    }

    private void record(String group, String state, String lastError) {
        groupStatuses.put(group, new GroupStatus(state, trimToNull(lastError), Instant.now()));
    }

    private void markAll(String state, String lastError) {
        for (String group : SEED_GROUPS) {
            record(group, state, lastError);
        }
    }

    private String warningSince(int index) {
        if (lastRunWarnings.size() <= index) {
            return null;
        }
        return String.join(" | ", lastRunWarnings.subList(index, lastRunWarnings.size()));
    }

    /**
     * task-944: seed the two instance-scoped defaults (DeepSeek + OpenCode Go), both with an empty
     * credential, and return the first one for the subjects' model intent.
     *
     * <h3>Why the rows are built here instead of through {@link ProviderConnectionService#create}</h3>
     * <p>{@code create()} refuses a keyless connection whenever the catalog entry says
     * {@code credential.required=true} ("Provider requires an API key",
     * {@code ProviderConnectionService.java:224-226}). Both seeded providers need a key eventually,
     * but the product state this card asks for is exactly「凭据为空、显示未配置」, so a seed-only
     * bypass is required. Adding that seam to the service is wider than this card's write scope; the
     * debt is recorded in the task-944 receipt.</p>
     *
     * <p>The field values come from the provider catalog (never literals): api type pair, default
     * base URL and model-discovery mode are all catalog-owned, so a catalog change cannot drift the
     * seed silently. The terminal state is {@code UNVERIFIED} because no real probe ran — a
     * credential-less {@code READY} would be a forged verification state.</p>
     */
    private ProviderConnection seedConnections() {
        String ownerId;
        try {
            ownerId = instanceIdentity.ownerId();
        } catch (IllegalStateException notSeededYet) {
            // The identity runner and DataSeeder are both "runners", so their relative order is not
            // guaranteed. Both paths read XIHE_INSTANCE_ID, so they cannot derive different identities.
            instanceIdentity.ensureSeeded(environment.getProperty("XIHE_INSTANCE_ID"));
            ownerId = instanceIdentity.ownerId();
        }
        if (instanceOwnership.current().ownerUserId() == null) {
            warn("seed-content: skipped the seeded provider connections -- the instance has no owner yet,"
                    + " and an instance-scoped connection cannot be attributed");
            return null;
        }
        ProviderConnection primary = null;
        for (SeedConnection spec : SEED_CONNECTIONS) {
            ProviderConnection connection = seedConnection(spec, ownerId);
            if (primary == null) {
                primary = connection;
            }
        }
        return primary;
    }

    /** One keyed instance connection; returns the existing row untouched when a restart finds it. */
    private ProviderConnection seedConnection(SeedConnection spec, String ownerId) {
        Optional<ProviderConnection> existing = providerConnections
                .findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ProviderConnection.OWNER_INSTANCE, ownerId, spec.providerId(), CONNECTION_KEY);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!providerCatalog.requiresCredential(spec.providerId())) {
            // A provider that does not need a key can go through the ordinary face: same validation
            // (base-URL suffix, label/catalog pair) and the same CREATED audit row.
            ProviderConnection created = providerConnectionService.create(new ProviderConnectionService.ConnectionInput(
                    spec.providerId(), spec.label(), ProviderConnection.OWNER_INSTANCE,
                    null, null, null, null, Boolean.TRUE, CONNECTION_KEY));
            created.setStatus(ProviderConnection.STATUS_UNVERIFIED);
            providerConnections.saveAndFlush(created);
            logger.info("seed-content: seeded the instance provider connection provider={} key={} status={}",
                    spec.providerId(), CONNECTION_KEY, created.getStatus());
            return created;
        }
        ProviderCatalogService.ApiTypeRef type = providerCatalog.defaultApiType(spec.providerId());
        String baseUrl = providerCatalog.defaultBaseUrl(spec.providerId());
        String modelDiscovery = providerCatalog
                .supportedPair(spec.providerId(), type.apiTypeId(), type.version())
                .path("modelDiscovery").asText("remote-models");
        ProviderConnection created = new ProviderConnection();
        created.setId(UUID.randomUUID());
        created.setOwnerType(ProviderConnection.OWNER_INSTANCE);
        created.setOwnerId(ownerId);
        created.setProviderId(spec.providerId());
        created.setConnectionKey(CONNECTION_KEY);
        created.setApiTypeId(type.apiTypeId());
        created.setApiTypeVersion(type.version());
        created.setLabel(spec.label());
        created.setBaseUrl(baseUrl);
        // Explicitly no credential: the operator binds one through the provider face afterwards.
        created.setCredentialId(null);
        created.setEnabled(true);
        created.setModelDiscovery(modelDiscovery);
        created.setStatus(ProviderConnection.STATUS_UNVERIFIED);
        providerConnections.saveAndFlush(created);
        if (!ProviderConnection.STATUS_UNVERIFIED.equals(created.getStatus())) {
            throw new IllegalStateException("the seeded provider connection must stay UNVERIFIED, got "
                    + created.getStatus());
        }
        logger.info("seed-content: seeded the instance provider connection provider={} key={} baseUrl={} status={}",
                spec.providerId(), CONNECTION_KEY, baseUrl, created.getStatus());
        return created;
    }

    /** One default workspace whose root is an absolute host path the runtime can attach to. */
    private Workspace seedWorkspace(User admin) {
        Optional<Workspace> existing = workspaces.findByCreateIdempotencyKeyAndDeletedAtIsNull(WORKSPACE_IDEMPOTENCY_KEY);
        if (existing.isPresent()) {
            return existing.get();
        }
        String root = resolveWorkspaceRoot();
        try {
            Files.createDirectories(Path.of(root));
        } catch (IOException | InvalidPathException | SecurityException failure) {
            warn("seed-content: skipped the seeded workspace -- the workspace root '" + root + "' cannot be"
                    + " created (" + failure.getClass().getSimpleName() + "); set XIHE_SEED_WORKSPACE_ROOT or"
                    + " cp.bootstrap.seed-workspace-root to a writable absolute path");
            return null;
        }
        final java.util.Map<String, Object> capability;
        try {
            // Before the write: the capability probe is the only way to learn whether the runtime can
            // serve direct attach at all, and a rejected probe must leave no workspace row behind.
            // Note this is the *preflight* (502 only when the runtime is unreachable); a reachable
            // runtime that reports available:false returns normally, so that answer is checked below
            // — createWorkspace would turn it into a 503 raised after a write had begun, which inside
            // this transaction surfaces as UnexpectedRollbackException instead of a warning.
            capability = workspaceService.preflightDirectAttach(WORKSPACE_STORAGE_MODE, root,
                    WORKSPACE_EXECUTION_MODE);
        } catch (CpApiException notReady) {
            if (!"RUNTIME_UNAVAILABLE".equals(notReady.getCode())) {
                throw notReady;
            }
            // task-1943: the packaged launcher's order is CP -> Agent -> Runtime, so the CP seed runs
            // before the Runtime is listening. That is a readiness race, not a permanent verdict:
            // keep the workspace group pending so FirstRunContentSeedTrigger.retryIfPending() can
            // complete it from the next first-run request without restarting CP. A reachable Runtime
            // that answers available=false is still handled below and remains a terminal skip.
            warn("seed-content: deferred the seeded workspace -- the runtime is not ready yet"
                    + " (" + notReady.getCode() + "); the workspace group stays pending for the"
                    + " first-run retry");
            return null;
        }
        if (!Boolean.TRUE.equals(capability.get("available"))) {
            Object reason = capability.get("reason");
            warn("seed-content: skipped the seeded workspace -- the runtime answered the direct-attach"
                    + " capability probe with available=false (" + (reason == null ? "no reason reported" : reason)
                    + "); the seed must not create a workspace it cannot serve");
            return null;
        }
        Workspace created = workspaceService.createWorkspace(WORKSPACE_NAME, WORKSPACE_DESCRIPTION,
                admin.getId().toString(), null, null, WORKSPACE_STORAGE_MODE, root,
                WORKSPACE_EXECUTION_MODE, WORKSPACE_IDEMPOTENCY_KEY);
        logger.info("seed-content: seeded the default workspace id={} root={}", created.getId(), root);
        return created;
    }

    /**
     * Three subjects owned by the seed admin, plus their org-unit placement. A subject that already
     * exists is returned by {@link #seedSubject} so this pass can repair a missing placement; a
     * present membership is left untouched because {@link OrgUnitMemberRepository#place} is an
     * upsert and an operator may have moved the subject deliberately.
     */
    private boolean seedSubjects(User admin, ProviderConnection connection) {
        boolean treeReady = orgUnits.findUnit(LEADERS_UNIT_ID).isPresent()
                && orgUnits.findUnit(EXECUTION_UNIT_ID).isPresent()
                && orgUnits.findUnit(CENTRAL_UNIT_ID).isPresent();
        if (!treeReady) {
            warn("seed-content: the organisation half of the seed was skipped -- org units "
                    + LEADERS_UNIT_ID + " / " + EXECUTION_UNIT_ID + " / " + CENTRAL_UNIT_ID
                    + " are missing (V181/V275 has not reached this database); the subjects are"
                    + " created without a unit");
        }
        FirstRunSeedModelIntent.Intent intent = modelIntent(connection);
        if (intent.pendingBinding()) {
            // task-18 J4: leave it empty and say so, instead of writing a model name nothing resolves.
            lastModelIntentPending = true;
            logger.warn(MODEL_INTENT_PENDING);
        }
        List<AgentPrincipal> seeded = new ArrayList<>();
        seeded.add(seedSubject(admin, LEAD_NAME, intent));
        for (String workerName : WORKER_NAMES) {
            seeded.add(seedSubject(admin, workerName, intent));
        }
        boolean guardsComplete = seedGuardPrincipals(admin);
        if (!treeReady) {
            return guardsComplete;
        }
        for (AgentPrincipal subject : seeded) {
            if (subject == null) {
                continue;
            }
            UUID unitId = LEAD_NAME.equals(subject.getName()) ? LEADERS_UNIT_ID : EXECUTION_UNIT_ID;
            if (orgUnitMembers.findUnitOf(AGENT_MEMBER_KIND, subject.getId()).isPresent()) {
                continue;
            }
            orgUnitMembers.place(AGENT_MEMBER_KIND, subject.getId(), unitId);
        }
        for (GuardSeed guard : GUARD_SEEDS) {
            AgentPrincipal subject = guardPrincipal(admin, guard);
            if (subject == null) {
                guardsComplete = false;
                continue;
            }
            if (orgUnitMembers.findUnitOf(AGENT_MEMBER_KIND, subject.getId()).isEmpty()) {
                orgUnitMembers.place(AGENT_MEMBER_KIND, subject.getId(), CENTRAL_UNIT_ID);
            }
        }
        return guardsComplete;
    }

    /**
     * task-2181: the four guard principals are default <b>provided</b> members. The lookup key is
     * the frozen template id plus the preset id, not the creator or the display name: a guard stays
     * the same system asset across boots and administrators. A found row is never updated: disabling,
     * moving or editing it is an operator decision this seed must not undo. A deleted row is recreated
     * because this method is create-keyed.
     *
     * <p>Template resolution happens before any write, so a database that has not reached V280
     * warns and leaves the subjects group pending instead of turning boot into a rollback.</p>
     */
    private boolean seedGuardPrincipals(User admin) {
        String adminId = admin.getId().toString();
        boolean complete = true;
        for (GuardSeed guard : GUARD_SEEDS) {
            if (guardPrincipalPresent(guard)) {
                continue;
            }
            try {
                agentTemplateService.resolveForCreation(adminId, null, guard.templateId().toString());
            } catch (RuntimeException missingTemplate) {
                complete = false;
                warn("seed-content: skipped guard " + guard.name() + " -- template "
                        + guard.templateId() + " is not readable ("
                        + missingTemplate.getClass().getSimpleName() + ")");
                continue;
            }
            AgentPrincipal created = agentPrincipalService.createPrincipalFromTemplate(
                    adminId, guard.name(), guard.templateId().toString(), null, null, null, null,
                    AgentPrincipal.ORIGIN_SYSTEM_PRESET, guard.presetId().toString(), null);
            logger.info("seed-content: seeded guard name={} id={} template={} preset={}",
                    guard.name(), created.getId(), guard.templateId(), guard.presetId());
        }
        return complete;
    }

    private boolean guardPrincipalPresent(GuardSeed guard) {
        return agentPrincipals.findByTemplateId(guard.templateId().toString()).stream()
                .anyMatch(principal -> principal.isSystemPreset()
                        && guard.presetId().toString().equals(principal.getPresetId()));
    }

    private AgentPrincipal guardPrincipal(User admin, GuardSeed guard) {
        return agentPrincipals.findByCreatedByUserId(admin.getId().toString()).stream()
                .filter(principal -> principal.isSystemPreset()
                        && guard.presetId().toString().equals(principal.getPresetId()))
                .findFirst()
                .orElse(null);
    }

    /**
     * task-994: instance-scope {@code WS_RUNNER} for the Lead subject only.
     *
     * <h3>Why a direct row + materializer instead of the binding API</h3>
     * <p>{@code AgentPrincipalPresetBindingService.bind} is the runtime, caller-gated path
     * ({@link com.cc01cc.p.xihe.cp.policy.GrantabilityGuard} needs an authenticated requester).
     * The seed runs before any request exists, so it writes the row the same way
     * {@code AgentPrincipalService.bindInstanceRoles} writes creation-time defaults — one binding
     * row plus an in-transaction materialization — and records a durable audit row under the seed
     * admin. This is not a second authorization rule: the atom set still comes from the preset row
     * ({@code V179} WS_RUNNER = exec + USE_WORKSPACE_RUNTIME).
     *
     * <h3>Deletable on purpose</h3>
     * <p>{@code seed=false}: the instance administrator must be able to turn execution off from
     * the agent detail switch (that is the whole point of task-994 A). A {@code seed=true} row
     * would be refused by {@code ROLE_BINDING_IMMUTABLE}.
     *
     * <h3>Idempotency</h3>
     * <p>Keyed on the existing instance-scope binding of that role for the Lead principal — a
     * second start (or the seeded-admin lane running after the onboarding lane) inserts nothing,
     * and an operator's later unbind stays unbound.
     */
    void seedExecGrant(User admin) {
        AgentPrincipal lead = null;
        for (AgentPrincipal candidate : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
            if (LEAD_NAME.equals(candidate.getName())) {
                lead = candidate;
                break;
            }
        }
        if (lead == null) {
            warn("seed-content: skipped the Lead exec grant -- no subject named '" + LEAD_NAME + "' was found");
            return;
        }
        if (presets.findById(WS_RUNNER_ID).isEmpty()) {
            // Before the write: the materializer reads the preset's atoms, and a missing preset row
            // means V179 has not reached this database. A write here would only leave a binding
            // that materializes nothing.
            warn("seed-content: skipped the Lead exec grant -- preset WS_RUNNER (" + WS_RUNNER_ID
                    + ") is missing; has V179 run on this database?");
            return;
        }
        boolean alreadyBound = presetBindings
                .findBySubjectTypeAndSubjectIdAndScopeType(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(), AccessScope.INSTANCE)
                .stream()
                .anyMatch(row -> WS_RUNNER_ID.equals(row.getRoleId()));
        if (alreadyBound) {
            return;
        }
        GrantPresetBinding row = new GrantPresetBinding(WS_RUNNER_ID,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(), AccessScope.INSTANCE, null,
                admin.getId());
        row.setId(UUID.randomUUID());
        row.setGrantedAt(Instant.now());
        // Deletable: the instance admin's switch owns the row from now on (see javadoc).
        row.setSeed(false);
        GrantPresetBinding saved = presetBindings.saveAndFlush(row);
        grantMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(),
                admin.getId(), null);
        audit.recordInstanceDurableChange(admin.getId().toString(), AUDIT_EXEC_SEED,
                AUDIT_RESOURCE_ROLE_BINDING, saved.getId().toString(),
                "{\"roleId\":\"" + WS_RUNNER_ID + "\",\"bindingId\":\"" + saved.getId()
                        + "\",\"principalId\":\"" + lead.getId() + "\",\"result\":\"bound\",\"source\":\"first-run-seed\"}");
        logger.info("seed-content: granted instance WS_RUNNER exec reach to Lead principalId={} bindingId={}",
                lead.getId(), saved.getId());
    }

    /**
     * task-932 (D-1922 / 根源1): seed the <b>instance-level default agent set</b> — the agents a
     * workspace created from now on is bound to. The value is one {@code AGENT} entry per seeded
     * subject, Lead first, so a fresh install does not start every workspace with zero bindings (the
     * reported symptom was a new session answering 「此工作区尚未绑定智能体」).
     *
     * <p>This is a <b>template</b>, not an assignment: {@code WorkspaceService} copies it into each new
     * workspace's own {@code workspace_agents} rows, and those rows are the only truth afterwards. The
     * seeded Default workspace inherits it through the very same create path — this method deliberately
     * writes no binding row itself, so there is one code path and one set of gates.</p>
     *
     * <h3>Why the two guards sit before the write</h3>
     * <p>An env-locked or administrator-locked key makes {@code ConfigService.putLayer} throw
     * {@code CONFIG_ENV_LOCKED} / {@code CONFIG_KEY_LOCKED}. Inside {@link DataSeeder}'s transaction a
     * caught throw would still leave it marked rollback-only and turn the whole boot into an
     * {@code UnexpectedRollbackException}, so the class rule applies: check before writing and warn,
     * never catch afterwards.</p>
     *
     * <h3>Idempotency</h3>
     * <p>Keyed on "the instance row for this key already exists" — an operator who edited the default
     * set keeps their value, and a second start writes nothing. There is no backfill on purpose:
     * materialization is forward-only (D-1922), and re-deriving the row could not repair an existing
     * workspace either.</p>
     */
    private void seedDefaultAgentSet(User admin) {
        if (configService.envOverridden(DEFAULT_SET_DOMAIN).containsKey(DEFAULT_SET_KEY)) {
            warn("seed-content: skipped the default agent set -- " + DEFAULT_SET_DOMAIN + "." + DEFAULT_SET_KEY
                    + " is env-locked, so the seed must not write an instance row it cannot own");
            return;
        }
        if (configService.isAdminLocked(DEFAULT_SET_DOMAIN, DEFAULT_SET_KEY)) {
            warn("seed-content: skipped the default agent set -- " + DEFAULT_SET_DOMAIN + "." + DEFAULT_SET_KEY
                    + " is administrator-locked");
            return;
        }
        if (!configService.layerEntries("instance", DEFAULT_SET_DOMAIN, null, null)
                .getOrDefault(DEFAULT_SET_KEY, "").isBlank()) {
            return;
        }
        List<String> ids = new ArrayList<>();
        String leadId = null;
        for (String name : defaultRosterNames()) {
            for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
                if (name.equals(subject.getName())) {
                    ids.add(subject.getId().toString());
                    if (LEAD_NAME.equals(name)) {
                        leadId = subject.getId().toString();
                    }
                    break;
                }
            }
        }
        if (ids.isEmpty()) {
            warn("seed-content: skipped the default agent set -- no seeded subject was found to put in it");
            return;
        }
        StringBuilder value = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                value.append(',');
            }
            String role = guardName(ids.get(i), admin) ? "GUARD" : "MEMBER";
            value.append("{\"principalKind\":\"AGENT\",\"role\":\"").append(role)
                    .append("\",\"principalId\":\"").append(ids.get(i)).append('"');
            if (ids.get(i).equals(leadId) && !"GUARD".equals(role)) {
                value.append(",\"deliveryDefaults\":[\"to\"]");
            }
            value.append('}');
        }
        value.append(']');
        configService.putLayer("instance", DEFAULT_SET_DOMAIN,
                Map.of(DEFAULT_SET_KEY, value.toString()), "first-run-seed", null, null);
        logger.info("seed-content: seeded the instance default agent set entries={} domain={}.{}",
                ids.size(), DEFAULT_SET_DOMAIN, DEFAULT_SET_KEY);
    }

    /**
     * task-1669: the default-agent key is a sibling of {@code defaultParticipants}, never a
     * replacement for it. The subjects have just been seeded, so Lead is the only honest default.
     */
    private void seedDefaultAgentPrincipalId(User admin) {
        String key = "defaultAgentPrincipalId";
        if (configService.envOverridden("agent-config").containsKey(key)) {
            warn("seed-content: skipped the default Agent -- agent-config." + key + " is env-locked");
            return;
        }
        if (configService.isAdminLocked("agent-config", key)) {
            warn("seed-content: skipped the default Agent -- agent-config." + key
                    + " is administrator-locked");
            return;
        }
        if (trimToNull(configService.instanceValue("agent-config", key)) != null) {
            return;
        }
        for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
            if (LEAD_NAME.equals(subject.getName())) {
                configService.putLayer("instance", "agent-config",
                        Map.of(key, subject.getId().toString()), "first-run-seed", null, null);
                logger.info("seed-content: seeded defaultAgentPrincipalId principalId={}", subject.getId());
                return;
            }
        }
        warn("seed-content: skipped the default Agent -- the seeded Lead subject was not found");
    }

    /** The default set's order: Lead first, then the workers, exactly as {@link #seedSubjects} creates them. */
    private static List<String> seedSubjectNames() {
        List<String> names = new ArrayList<>();
        names.add(LEAD_NAME);
        names.addAll(WORKER_NAMES);
        return List.copyOf(names);
    }

    /** task-2200: workspace/session default members include the four system guards. */
    private static List<String> defaultRosterNames() {
        List<String> names = new ArrayList<>(seedSubjectNames());
        for (GuardSeed guard : GUARD_SEEDS) {
            names.add(guard.name());
        }
        return List.copyOf(names);
    }

    private boolean guardName(String principalId, User admin) {
        for (GuardSeed guard : GUARD_SEEDS) {
            AgentPrincipal subject = guardPrincipal(admin, guard);
            if (subject != null && subject.getId().toString().equals(principalId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the existing subject owned by the seed admin when the name is already present, otherwise
     *         the newly created subject. Returning the existing row lets placement repair run without
     *         creating a second principal, a second grant, or a second persona revision.
     */
    private AgentPrincipal seedSubject(User admin, String name, FirstRunSeedModelIntent.Intent intent) {
        String adminId = admin.getId().toString();
        for (AgentPrincipal existing : agentPrincipals.findByCreatedByUserId(adminId)) {
            if (name.equals(existing.getName())) {
                return existing;
            }
        }
        String provider = intent.provider();
        String model = intent.model();
        AgentPrincipal created = agentPrincipalService.createPrincipalFromTemplate(adminId, name, null,
                provider, model, null, null, null, null, null);
        created = agentPrincipalService.seedPersona(created.getId(),
                UUID.nameUUIDFromBytes(("first-run-persona:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString(),
                personaFor(name));
        logger.info("seed-content: seeded the subject name={} id={} model={}/{}", name, created.getId(),
                provider, model);
        return created;
    }

    private static String personaFor(String name) {
        String resource = LEAD_NAME.equals(name)
                ? LEAD_PERSONA_RESOURCE
                : "WorkerA".equals(name) ? WORKER_A_PERSONA_RESOURCE : WORKER_B_PERSONA_RESOURCE;
        try {
            return new ClassPathResource(resource)
                    .getContentAsString(StandardCharsets.UTF_8).trim();
        } catch (IOException failure) {
            throw new IllegalStateException("First-run seed persona resource is missing: " + resource,
                    failure);
        }
    }

    /**
     * task-18 J4: take the provider from the seeded connection when there is one (the connection is
     * the narrower scope), otherwise the catalog-declared default provider this seeder would seed —
     * but only the catalog decides whether a model id exists. A pending answer keeps both fields
     * {@code null}: the principal API refuses provider-without-model.
     */
    private FirstRunSeedModelIntent.Intent modelIntent(ProviderConnection connection) {
        String providerId = connection == null
                ? SEED_CONNECTIONS.get(0).providerId()
                : connection.getProviderId();
        try {
            return FirstRunSeedModelIntent.fromCatalog(providerCatalog, providerId);
        } catch (IllegalArgumentException unknownProvider) {
            logger.warn("seed-content: model intent 待绑定 -- provider '{}' is not in the catalog",
                    providerId);
            return FirstRunSeedModelIntent.Intent.pending();
        }
    }

    /**
     * task-1727: the first-run credential step must leave the seeded subjects with a resolvable model
     * intent, not only an effective {@code model-config.profile}. A Session resolves its Agent default
     * before its profile, so a subject whose intent is still pending reports "no provider binding" even
     * though the user just verified DeepSeek.
     *
     * <p>This reuses the same catalog reader the seed used at creation time and the same principal
     * settings write face. It runs only for the subjects created by this seed owner; a subject that
     * already has an intent is left untouched, so a later operator edit is not overwritten.</p>
     */
    public int applyModelIntentToSeededSubjects(User owner, String providerId) {
        SeededModelBindingPlan plan = planSeededModelIntent(owner, providerId);
        if (plan.intent().pendingBinding()) {
            return 0;
        }
        return applyModelRepairs(owner, plan);
    }

    /**
     * task-1854: the HTTP provider step binds the initial model fields before it selects Lead as
     * {@code defaultAgentPrincipalId}. The whole seeded set is validated before the first write:
     * a non-empty model that the catalog cannot resolve is a named failure, never an idempotent
     * "already bound" success.
     */
    public int bindSeededAgentsToProvider(User owner, String providerId) {
        SeededModelBindingPlan plan = planSeededModelIntent(owner, providerId);
        if (plan.intent().pendingBinding()) {
            logger.warn("seed-content: first-run provider has no resolvable model provider={}",
                    providerId);
            throw providerRequired();
        }
        if (!plan.seedSubjectSetComplete()) {
            logger.warn("seed-content: first-run model bind skipped provider={}"
                    + " reason=seed-subject-set-incomplete", providerId);
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    FIRST_RUN_AGENT_BINDING_FAILED_CODE,
                    "The seeded agent subjects do not have a resolvable model intent");
        }
        int updated = applyModelRepairs(owner, plan);
        ensureDefaultAgentBinding(owner);
        return updated;
    }

    private int applyModelRepairs(User owner, SeededModelBindingPlan plan) {
        int updated = 0;
        for (SeededModelBinding binding : plan.repairs()) {
            agentPrincipalService.applyPrincipalSettings(owner.getId().toString(),
                    binding.subject().getId(), binding.repair().toPatch());
            String effectiveProvider = binding.repair().providerPresent()
                    ? binding.repair().provider()
                    : trimToNull(binding.subject().getDefaultModelProvider());
            String effectiveModel = binding.repair().modelPresent()
                    ? binding.repair().model()
                    : trimToNull(binding.subject().getDefaultModelName());
            logger.info("seed-content: repaired seeded Agent model subject={} provider={} model={}",
                    binding.subject().getName(), effectiveProvider, effectiveModel);
            updated++;
        }
        if (updated > 0) {
            logger.info("seed-content: applied model repairs to seeded subjects updated={}", updated);
        }
        return updated;
    }

    private SeededModelBindingPlan planSeededModelIntent(User owner, String providerId) {
        FirstRunSeedModelIntent.Intent intent = FirstRunSeedModelIntent.fromCatalog(
                providerCatalog, providerId);
        List<AgentPrincipal> subjects = agentPrincipals
                .findByCreatedByUserId(owner.getId().toString())
                .stream()
                .filter(subject -> seedSubjectNames().contains(subject.getName()))
                .toList();
        List<SeededModelBinding> repairs = new ArrayList<>();
        for (AgentPrincipal subject : subjects) {
            ModelRepair repair = planModelRepair(subject, intent);
            if (repair != null) {
                repairs.add(new SeededModelBinding(subject, repair));
            }
        }
        return new SeededModelBindingPlan(intent, repairs,
                subjects.size() == seedSubjectNames().size());
    }

    private ModelRepair planModelRepair(AgentPrincipal subject,
                                        FirstRunSeedModelIntent.Intent selected) {
        String provider = trimToNull(subject.getDefaultModelProvider());
        String model = trimToNull(subject.getDefaultModelName());
        if (provider == null && model == null) {
            return selected.pendingBinding()
                    ? null
                    : new ModelRepair(selected.provider(), true, selected.model(), true);
        }
        if (provider != null && model == null) {
            Set<String> catalogIds = catalogModelIds(provider);
            String replacement = catalogIds.stream().findFirst().orElse(null);
            if (replacement == null) {
                logger.warn("seed-content: provider catalog has no model provider={} subject={}",
                        provider, subject.getName());
                throw providerRequired();
            }
            return new ModelRepair(null, false, replacement, true);
        }
        if (provider == null) {
            if (selected.pendingBinding()
                    || !FirstRunSeedModelIntent.modelIds(
                            providerCatalog.require(selected.provider())).contains(model)) {
                logger.warn("seed-content: existing model is not declared by selected provider={}"
                        + " subject={}", selected.provider(), subject.getName());
                throw providerRequired();
            }
            return new ModelRepair(selected.provider(), true, null, false);
        }
        if (!catalogModelIds(provider).contains(model)) {
            logger.warn("seed-content: provider catalog does not declare the existing model"
                    + " provider={} subject={}", provider, subject.getName());
            throw providerRequired();
        }
        return null;
    }

    private Set<String> catalogModelIds(String providerId) {
        if (providerCatalog == null) {
            logger.warn("seed-content: provider catalog is unavailable provider={}", providerId);
            throw providerRequired();
        }
        try {
            return FirstRunSeedModelIntent.modelIds(providerCatalog.require(providerId));
        } catch (IllegalArgumentException unknownProvider) {
            logger.warn("seed-content: provider is not declared in the catalog provider={}",
                    providerId);
            throw providerRequired();
        }
    }

    private static CpApiException providerRequired() {
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "PROVIDER_REQUIRED", PROVIDER_REQUIRED_DETAIL);
    }

    private record SeededModelBinding(AgentPrincipal subject, ModelRepair repair) {
    }

    private record SeededModelBindingPlan(FirstRunSeedModelIntent.Intent intent,
                                          List<SeededModelBinding> repairs,
                                          boolean seedSubjectSetComplete) {
    }

    private record ModelRepair(String provider, boolean providerPresent,
                               String model, boolean modelPresent) {
        AgentPrincipalService.PrincipalSettingsPatch toPatch() {
            return new AgentPrincipalService.PrincipalSettingsPatch(
                    null, false, null, false, null, false,
                    provider, providerPresent, model, modelPresent,
                    null, false, null, false, null);
        }
    }

    /**
     * task-1854: new sessions resolve their responder through {@code agent-config.defaultAgentPrincipalId}.
     * Repair the pointer when the first-run seed left it empty, while preserving an existing operator choice.
     */
    private int ensureDefaultAgentBinding(User owner) {
        String key = "defaultAgentPrincipalId";
        if (configService.envOverridden("agent-config").containsKey(key)
                || configService.isAdminLocked("agent-config", key)) {
            return 0;
        }
        if (trimToNull(configService.instanceValue("agent-config", key)) != null) {
            return 0;
        }
        for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(owner.getId().toString())) {
            if (!LEAD_NAME.equals(subject.getName()) || subject.getDisabledAt() != null) {
                continue;
            }
            configService.putLayer("instance", "agent-config",
                    Map.of(key, subject.getId().toString()), "first-run-seed", null, null);
            logger.info("seed-content: repaired defaultAgentPrincipalId principalId={}", subject.getId());
            return 1;
        }
        logger.warn("seed-content: defaultAgentPrincipalId still empty -- no usable Lead subject");
        return 0;
    }

    private void loadStatus() {
        if (statusLoaded) {
            return;
        }
        statusLoaded = true;
        groupStatuses.clear();
        Path file = statusFile();
        if (!Files.isRegularFile(file)) {
            SEED_GROUPS.forEach(group -> groupStatuses.put(group, GroupStatus.pending()));
            return;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        } catch (IOException | SecurityException failure) {
            logger.warn("seed-content: could not read grouped seed status {} ({})",
                    file, failure.getClass().getSimpleName());
            SEED_GROUPS.forEach(group -> groupStatuses.put(group, GroupStatus.pending()));
            return;
        }
        seedInitialized = Boolean.parseBoolean(properties.getProperty("initialized", "false"));
        for (String group : SEED_GROUPS) {
            String prefix = "group." + group + ".";
            String state = properties.getProperty(prefix + "state", STATUS_PENDING);
            String error = trimToNull(properties.getProperty(prefix + "error"));
            String finishedAt = trimToNull(properties.getProperty(prefix + "finishedAt"));
            Instant instant = null;
            if (finishedAt != null) {
                try {
                    instant = Instant.parse(finishedAt);
                } catch (java.time.format.DateTimeParseException ignored) {
                    instant = null;
                }
            }
            groupStatuses.put(group, new GroupStatus(state, error, instant));
        }
        int warningCount = 0;
        try {
            warningCount = Integer.parseInt(properties.getProperty("warnings.count", "0"));
        } catch (NumberFormatException ignored) {
            warningCount = 0;
        }
        lastRunWarnings.clear();
        for (int i = 0; i < warningCount; i++) {
            String warning = properties.getProperty("warnings." + i);
            if (warning != null) {
                lastRunWarnings.add(warning);
            }
        }
    }

    private void persistAfterTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            if (!persistRegistered) {
                persistRegistered = true;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        persistRegistered = false;
                        persistStatus();
                    }

                    @Override
                    public void afterCompletion(int status) {
                        persistRegistered = false;
                    }
                });
            }
            return;
        }
        persistStatus();
    }

    private void persistStatus() {
        Path file = statusFile();
        Path directory = file.getParent();
        Properties properties = new Properties();
        properties.setProperty("initialized", Boolean.toString(seedInitialized));
        for (String group : SEED_GROUPS) {
            GroupStatus status = groupStatuses.getOrDefault(group, GroupStatus.pending());
            String prefix = "group." + group + ".";
            properties.setProperty(prefix + "state", status.state());
            if (status.lastError() != null) {
                properties.setProperty(prefix + "error", status.lastError());
            }
            if (status.finishedAt() != null) {
                properties.setProperty(prefix + "finishedAt", status.finishedAt().toString());
            }
        }
        properties.setProperty("warnings.count", Integer.toString(lastRunWarnings.size()));
        for (int i = 0; i < lastRunWarnings.size(); i++) {
            properties.setProperty("warnings." + i, lastRunWarnings.get(i));
        }
        try {
            if (directory != null) {
                Files.createDirectories(directory);
            }
            Path temporary = Files.createTempFile(directory, "seed-status-", ".properties");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "Xihe first-run seed group status");
            }
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | InvalidPathException | SecurityException failure) {
            logger.warn("seed-content: could not persist grouped seed status {} ({})",
                    file, failure.getClass().getSimpleName());
        }
    }

    private Path statusFile() {
        // Kept inside the seeded workspace root: the launcher's host root may hold several
        // workspaces, while this journal belongs to the one default workspace this seeder owns.
        return Path.of(resolveWorkspaceRoot()).resolve(STATUS_FILE);
    }

    /**
     * Five levels, highest first: {@code XIHE_SEED_WORKSPACE_ROOT}, {@code cp.bootstrap.seed-workspace-root},
     * {@code XIHE_WORKSPACE_HOST_ROOT/default}, {@code $XIHE_DATA_DIR/workspaces/default},
     * {@code ~/.xihe/workspaces/default}.
     */
    private String resolveWorkspaceRoot() {
        String fromEnv = trimToNull(environment.getProperty("XIHE_SEED_WORKSPACE_ROOT"));
        if (fromEnv != null) {
            return fromEnv;
        }
        String fromProperty = trimToNull(seedWorkspaceRoot);
        if (fromProperty != null) {
            return fromProperty;
        }
        String hostRoot = trimToNull(environment.getProperty("XIHE_WORKSPACE_HOST_ROOT"));
        if (hostRoot != null) {
            return Path.of(hostRoot, "default").toString();
        }
        String dataDir = trimToNull(environment.getProperty("XIHE_DATA_DIR"));
        if (dataDir != null) {
            return Path.of(dataDir, "workspaces", "default").toString();
        }
        return Path.of(System.getProperty("user.home", "."), ".xihe", "workspaces", "default").toString();
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void warn(String message) {
        lastRunWarnings.add(message);
        logger.warn(message);
    }
}
