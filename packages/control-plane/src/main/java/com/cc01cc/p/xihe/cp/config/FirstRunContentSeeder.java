package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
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
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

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
    static final String STATUS_FILE = ".first-run-seed-status.properties";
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
    private FirstRunSeedJournal seedJournal;
    private FirstRunSeedContentWriter seedContentWriter;
    private FirstRunSeedModelBinder modelBinder;
    private final boolean postgres;
    private final String seedContent;
    private final String seedWorkspaceRoot;
    final List<String> lastRunWarnings = new ArrayList<>();
    final Map<String, GroupStatus> groupStatuses = new LinkedHashMap<>();
    boolean statusLoaded;
    boolean seedInitialized;
    boolean persistRegistered;
    boolean lastModelIntentPending;
    record GroupStatus(String state, String lastError, Instant finishedAt) {
        static GroupStatus pending() {
            return new GroupStatus(STATUS_PENDING, null, null);
        }
        boolean terminal() {
            return STATUS_COMPLETE.equals(state) || STATUS_SKIPPED.equals(state);
        }
    }
    enum JournalRepair { NONE, ALL, SKILLS }
    record DbTruth(boolean anyContent, boolean subjectsPresent,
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
        this.seedJournal = new FirstRunSeedJournal(
                this,
                workspaces,
                providerConnections,
                agentPrincipals,
                instanceOwnership,
                environment,
                skillSeeder,
                seedWorkspaceRoot);
        this.seedContentWriter = new FirstRunSeedContentWriter(
                this,
                seedJournal,
                workspaceService,
                workspaces,
                providerConnectionService,
                providerConnections,
                agentPrincipalService,
                agentTemplateService,
                agentPrincipals,
                orgUnits,
                orgUnitMembers,
                instanceIdentity,
                instanceOwnership,
                environment,
                providerCatalog,
                configService,
                presetBindings,
                presets,
                grantMaterializer,
                audit);
        this.modelBinder = new FirstRunSeedModelBinder(
                this,
                agentPrincipalService,
                agentPrincipals,
                providerCatalog,
                configService);
    }
    public List<String> lastRunWarnings() {
        return seedJournal.lastRunWarnings();
    }
    public boolean lastModelIntentPending() {
        return seedJournal.lastModelIntentPending();
    }
    public synchronized Map<String, Object> statusSnapshot() {
        return seedJournal.statusSnapshot();
    }
    public synchronized boolean needsRetry() {
        return seedJournal.needsRetry();
    }
    public synchronized boolean needsRepair() {
        return seedJournal.needsRepair();
    }
    public synchronized void seed(User admin) {
        seedJournal.loadStatus();
        lastRunWarnings.clear();
        lastModelIntentPending = false;
        if (!postgres) {
            seedJournal.markAll(STATUS_SKIPPED, H2_SKIP_MESSAGE);
            logger.info(H2_SKIP_MESSAGE);
            seedJournal.persistAfterTransaction();
            return;
        }
        String mode = seedJournal.normalizeMode(seedContent);
        if (MODE_FALSE.equals(mode)) {
            seedJournal.markAll(STATUS_SKIPPED, "cp.bootstrap.seed-content=false");
            logger.info("seed-content: disabled by cp.bootstrap.seed-content=false");
            seedJournal.persistAfterTransaction();
            return;
        }
        if (!seedInitialized) {
            if (MODE_AUTO.equals(mode) && seedJournal.hasSeededContent()) {
                seedJournal.markAll(STATUS_SKIPPED, SKIPPED_NON_EMPTY);
                seedInitialized = true;
                logger.info(SKIPPED_NON_EMPTY);
                seedJournal.persistAfterTransaction();
                return;
            }
            seedJournal.markAll(STATUS_PENDING, null);
            seedInitialized = true;
        } else if (MODE_AUTO.equals(mode) && !seedJournal.needsRetry()) {
            DbTruth truth = seedJournal.readDbTruth(admin.getId().toString());
            if (truth.repair() == JournalRepair.NONE) {
                logger.info("seed-content: all groups are already terminal and the database still has the seeded content");
                seedJournal.persistAfterTransaction();
                return;
            }
            warn("seed-content: journal says complete but the database disagrees"
                    + " (anyContent=" + truth.anyContent()
                    + " subjects=" + truth.subjectsPresent()
                    + " starterSkills=" + truth.starterSkillsPresent()
                    + "); re-running " + truth.repair().name().toLowerCase(Locale.ROOT));
            if (truth.repair() == JournalRepair.ALL) {
                seedJournal.markAll(STATUS_PENDING, null);
            } else {
                seedJournal.record(GROUP_SKILLS, STATUS_PENDING, null);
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
        seedJournal.persistAfterTransaction();
        logger.info("seed-content: grouped seed finished (provider connections={}, subjects={}) warnings={} pending={}",
                SEED_CONNECTIONS.size(),
                WORKER_NAMES.size() + 1, lastRunWarnings.size(), seedJournal.needsRetry());
    }
    private ProviderConnection groupConnections() {
        if (!seedJournal.shouldRun(GROUP_CONNECTIONS)) {
            return findPrimaryConnection();
        }
        int warningsBefore = lastRunWarnings.size();
        ProviderConnection connection = seedContentWriter.seedConnections();
        String warning = seedJournal.warningSince(warningsBefore);
        if (connection == null) {
            seedJournal.record(GROUP_CONNECTIONS, STATUS_PENDING, warning);
        } else {
            seedJournal.record(GROUP_CONNECTIONS, STATUS_COMPLETE, warning);
        }
        return connection;
    }
    private void groupSubjects(User admin, ProviderConnection connection) {
        if (!seedJournal.shouldRun(GROUP_SUBJECTS)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        boolean complete = seedContentWriter.seedSubjects(admin, connection);
        seedJournal.record(GROUP_SUBJECTS, complete ? STATUS_COMPLETE : STATUS_PENDING,
                seedJournal.warningSince(warningsBefore));
    }
    void seedExecGrant(User admin) {
        seedContentWriter.seedExecGrant(admin);
    }
    void seedDefaultAgentSet(User admin) {
        seedContentWriter.seedDefaultAgentSet(admin);
    }
    private void groupExecGrant(User admin) {
        if (!seedJournal.shouldRun(GROUP_GRANTS)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        seedContentWriter.seedExecGrant(admin);
        seedJournal.record(GROUP_GRANTS, STATUS_COMPLETE, seedJournal.warningSince(warningsBefore));
    }
    private void groupDefaultAgentSet(User admin) {
        if (!seedJournal.shouldRun(GROUP_DEFAULT_AGENT_SET)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        seedContentWriter.seedDefaultAgentSet(admin);
        seedContentWriter.seedDefaultAgentPrincipalId(admin);
        String warning = seedJournal.warningSince(warningsBefore);
        seedJournal.record(GROUP_DEFAULT_AGENT_SET,
                warning == null ? STATUS_COMPLETE : STATUS_SKIPPED, warning);
    }
    private void groupWorkspace(User admin) {
        if (!seedJournal.shouldRun(GROUP_WORKSPACE)) {
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        Workspace workspace = seedContentWriter.seedWorkspace(admin);
        String warning = seedJournal.warningSince(warningsBefore);
        seedJournal.record(GROUP_WORKSPACE,
                workspace == null ? STATUS_PENDING : STATUS_COMPLETE, warning);
    }
    private void groupSkills(User admin) {
        if (!seedJournal.shouldRun(GROUP_SKILLS)) {
            return;
        }
        if (skillSeeder == null) {
            seedJournal.record(GROUP_SKILLS, STATUS_SKIPPED,
                    "starter Skill seeder is not installed in this build");
            return;
        }
        int warningsBefore = lastRunWarnings.size();
        FirstRunSkillSeeder.Result result = skillSeeder.seed(admin);
        result.warnings().forEach(this::warn);
        String warning = seedJournal.warningSince(warningsBefore);
        seedJournal.record(GROUP_SKILLS,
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
    public int applyModelIntentToSeededSubjects(User owner, String providerId) {
        return modelBinder.applyModelIntentToSeededSubjects(owner, providerId);
    }
    public int bindSeededAgentsToProvider(User owner, String providerId) {
        return modelBinder.bindSeededAgentsToProvider(owner, providerId);
    }
    void warn(String message) {
        lastRunWarnings.add(message);
        logger.warn(message);
    }
}
