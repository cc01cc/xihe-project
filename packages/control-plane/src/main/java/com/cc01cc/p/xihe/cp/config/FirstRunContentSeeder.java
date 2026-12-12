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

@Component
public class FirstRunContentSeeder {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeeder.class);
    public static final String FIRST_RUN_AGENT_BINDING_FAILED_CODE = "FIRST_RUN_AGENT_BINDING_FAILED";
    static final String PROVIDER_REQUIRED_DETAIL =
            "Choose a provider and a model declared by the provider catalog, then retry.";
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
    static final String MODE_AUTO = "auto";
    static final String MODE_TRUE = "true";
    static final String MODE_FALSE = "false";
    static final String AGENT_MEMBER_KIND = "agent_principal";
    static final String LEAD_NAME = "Lead";
    static final List<String> WORKER_NAMES = List.of("WorkerA", "WorkerB");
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
    static final String LEAD_PERSONA_RESOURCE = "agent-personas/lead.md";
    static final String WORKER_A_PERSONA_RESOURCE = "agent-personas/worker-a.md";
    static final String WORKER_B_PERSONA_RESOURCE = "agent-personas/worker-b.md";
    static final UUID WS_RUNNER_ID = SystemGrantPresetCatalog.WS_RUNNER_ID;
    static final String AUDIT_EXEC_SEED = "agent_principal_role_bind";
    static final String AUDIT_RESOURCE_ROLE_BINDING = "role_binding";
    static final UUID LEADERS_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e2");
    static final UUID EXECUTION_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e3");
    static final UUID CENTRAL_UNIT_ID = UUID.fromString("00000000-0000-4000-8000-0000000000e4");
    record SeedConnection(String providerId, String label) {
    }
    static final List<SeedConnection> SEED_CONNECTIONS = List.of(
            new SeedConnection("deepseek", "DeepSeek"),
            new SeedConnection("opencode-go", "OpenCode Go"));
    static final String CONNECTION_KEY = "default";
    static final String MODEL_INTENT_PENDING = "seed-content: model intent 待绑定"
            + " -- the provider catalog declares no model id for this provider"
            + " (modelDiscovery=remote-models); bind one in the provider face after the runtime answers";
    static final String WORKSPACE_NAME = "Default workspace";
    static final String WORKSPACE_DESCRIPTION = "Seeded on first start so the first session has somewhere to run.";
    static final String WORKSPACE_IDEMPOTENCY_KEY = "first-run-seed-default-workspace";
    static final String WORKSPACE_STORAGE_MODE = "direct_attach";
    static final String WORKSPACE_EXECUTION_MODE = null;
    static final String H2_SKIP_MESSAGE = "seed-content: skipped on this non-PostgreSQL (H2) database -- DSD-1513 judge 4"
            + " allows the explicit return, so the H2 lane does not run the content seed;"
            + " the seeded workspace, connection and org units are PostgreSQL-lane facts";
    static final String SKIPPED_NON_EMPTY = "seed-content skipped (non-empty instance)";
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
    private final ProviderCatalogService providerCatalog;
    private final ConfigService configService;
    private final GrantPresetBindingRepository presetBindings;
    private final GrantPresetRepository presets;
    private final PresetGrantMaterializer grantMaterializer;
    private final AuditLogger audit;
    private final FirstRunSkillSeeder skillSeeder;
    private final boolean postgres;
    private final String seedContent;
    private final String seedWorkspaceRoot;
    private final List<String> lastRunWarnings = new ArrayList<>();
    private final Map<String, GroupStatus> groupStatuses = new LinkedHashMap<>();
    private boolean statusLoaded;
    private boolean seedInitialized;
    private boolean persistRegistered;
    private boolean lastModelIntentPending;
    record GroupStatus(String state, String lastError, Instant finishedAt) {
        static GroupStatus pending() {
            return new GroupStatus(STATUS_PENDING, null, null);
        }
        boolean terminal() {
            return STATUS_COMPLETE.equals(state) || STATUS_SKIPPED.equals(state);
        }
    }
    enum JournalRepair { NONE, ALL, SKILLS }
    private record DbTruth(boolean anyContent, boolean subjectsPresent,
                           boolean starterSkillsPresent, JournalRepair repair) {}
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
    public List<String> lastRunWarnings() {
        return List.copyOf(lastRunWarnings);
    }
    public boolean lastModelIntentPending() {
        return lastModelIntentPending;
    }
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
    public synchronized boolean needsRetry() {
        loadStatus();
        return SEED_GROUPS.stream()
                .map(group -> groupStatuses.getOrDefault(group, GroupStatus.pending()))
                .anyMatch(status -> !status.terminal());
    }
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
    private boolean hasSeededContent() {
        return workspaces.count() > 0 || providerConnections.count() > 0 || agentPrincipals.count() > 0;
    }
    private DbTruth readDbTruth(String creatorUserId) {
        boolean anyContent = hasSeededContent();
        boolean subjectsPresent = seededSubjectsPresent(creatorUserId);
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
    private ProviderConnection seedConnections() {
        String ownerId;
        try {
            ownerId = instanceIdentity.ownerId();
        } catch (IllegalStateException notSeededYet) {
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
    private ProviderConnection seedConnection(SeedConnection spec, String ownerId) {
        Optional<ProviderConnection> existing = providerConnections
                .findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ProviderConnection.OWNER_INSTANCE, ownerId, spec.providerId(), CONNECTION_KEY);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!providerCatalog.requiresCredential(spec.providerId())) {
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
            capability = workspaceService.preflightDirectAttach(WORKSPACE_STORAGE_MODE, root,
                    WORKSPACE_EXECUTION_MODE);
        } catch (CpApiException notReady) {
            if (!"RUNTIME_UNAVAILABLE".equals(notReady.getCode())) {
                throw notReady;
            }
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
    private static List<String> seedSubjectNames() {
        List<String> names = new ArrayList<>();
        names.add(LEAD_NAME);
        names.addAll(WORKER_NAMES);
        return List.copyOf(names);
    }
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
    public int applyModelIntentToSeededSubjects(User owner, String providerId) {
        SeededModelBindingPlan plan = planSeededModelIntent(owner, providerId);
        if (plan.intent().pendingBinding()) {
            return 0;
        }
        return applyModelRepairs(owner, plan);
    }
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
        return Path.of(resolveWorkspaceRoot()).resolve(STATUS_FILE);
    }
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
