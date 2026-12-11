package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-148 / DSD-1513: the first-run <b>content</b> seed on a real PostgreSQL database — one default
 * workspace, the declared instance-layer connection set, three Agent subjects and their org-unit
 * placement — plus the idempotency reading the card demands: the second start inserts nothing.
 *
 * <p>task-963: the connection assertions are derived from
 * {@link FirstRunContentSeeder#SEED_CONNECTIONS} (the product's declared first-run default set) and
 * cross-checked against the provider catalog, never written as a literal provider-name array; the
 * retired single-Ollama default is pinned as an <b>absence</b> instead.</p>
 *
 * <p>The class builds {@link FirstRunContentSeeder} by hand instead of flipping
 * {@code cp.bootstrap.seed-content} for the context: the gate is a constructor argument, so a hand-built
 * instance can run {@code true} (exercise every write), then {@code true} again (exercise every
 * idempotency key), then {@code auto} (exercise the emptiness gate) inside one test method — no test
 * method ordering, no per-method database reset.</p>
 *
 * <p>Counts are read with {@code count(*)} on the five tables the card names, and the applied Flyway
 * head is read from {@code flyway_schema_history} both times: "second start inserts nothing" has to be
 * a database reading, not a log line.</p>
 */
class FirstRunContentSeedIntegrationTest extends AbstractIntegrationTest {

    /** The runtime the seed probes; it answers {@code available:true} for a {@code windows-mxc} attach. */
    private static final FirstRunSeedProbeStub PROBE = FirstRunSeedProbeStub.reportingAvailability(true, "windows-mxc");

    @DynamicPropertySource
    static void runtimeProbeUrl(DynamicPropertyRegistry registry) {
        registry.add("cp.mcp.runtime-url", PROBE::baseUrl);
    }

    @AfterAll
    static void stopProbe() {
        PROBE.stop();
    }

    @Autowired
    private UserRepository users;
    @Autowired
    private WorkspaceRepository workspaces;
    @Autowired
    private WorkspaceService workspaceService;
    @Autowired
    private ProviderConnectionService providerConnectionService;
    @Autowired
    private ProviderConnectionRepository providerConnections;
    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private AgentTemplateService agentTemplateService;
    @Autowired
    private AgentPrincipalRepository agentPrincipals;
    @Autowired
    private OrgUnitReadRepository orgUnits;
    @Autowired
    private OrgUnitMemberRepository orgUnitMembers;
    @Autowired
    private InstanceIdentityService instanceIdentity;
    @Autowired
    private InstanceOwnershipService instanceOwnership;
    @Autowired
    private Environment environment;
    @Autowired
    private ProviderCatalogService providerCatalog;
    /** task-932: the seeder now writes the instance default agent set through the real config face. */
    @Autowired
    private com.cc01cc.p.xihe.cp.config.ConfigService configService;
    /** task-994: the instance exec grant writes one binding row and materializes it in transaction. */
    @Autowired
    private GrantPresetBindingRepository presetBindings;
    @Autowired
    private GrantPresetRepository presets;
    @Autowired
    private PresetGrantMaterializer grantMaterializer;
    @Autowired
    private AuditLogger audit;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private SessionService sessions;

    /** The workspace root the seed must create; a plain absolute path, never the operator's data dir. */
    @TempDir
    Path workspaceRoot;

    @Test
    void aFirstStartSeedsEverythingAndASecondStartInsertsNothing() {
        User admin = users.findByEmail("admin@xihe.local")
                .orElseThrow(() -> new AssertionError("the seeded admin must exist: this lane runs"
                        + " cp.bootstrap.seed-admin=true"));
        String adminId = admin.getId().toString();

        // The emptiness gate is only honest if the instance really is empty for the three groups the
        // seeder owns; the org tree itself is a V181 fact and the admin already sits in its root.
        assertEquals(0, count("workspaces"), "the seeded admin branch must not pre-create a workspace");
        assertEquals(0, count("provider_connections"), "no provider connection before the content seed");
        assertEquals(0, count("agent_principals"), "no agent subject before the content seed");
        // task-1909/V275 added the fourth organization root; the content seed still owns zero
        // org units, so this remains the migration baseline the emptiness gate compares against.
        assertEquals(4, count("org_units"), "V181 + V275 leave exactly the four-unit tree");
        assertEquals(1, count("org_unit_members"), "only the seeded admin is placed before the content seed");
        // Wave 2 squashed 281 migrations into V1/V2/V3. The org tree is part of the V2 seed now,
        // so "the baseline has been applied" is the honest precondition; pinning a pre-squash
        // version would go stale on every future baseline regeneration.
        assertTrue(appliedMigrationHead() >= 1,
                "the baseline schema+seed must already be applied in this lane (head="
                        + appliedMigrationHead() + ")");
        int roleBindingsBefore = count("grant_preset_bindings");
        dumpReadings("baseline-before-content-seed");

        int headBeforeContentSeed = appliedMigrationHead();
        FirstRunContentSeeder first = seeder(FirstRunContentSeeder.MODE_TRUE);
        first.seed(admin);
        assertEquals(List.of(), first.lastRunWarnings(), "a first start on a healthy instance warns about nothing");

        assertEquals(1, count("workspaces"), "exactly one default workspace");
        // task-963: the expected set comes from the seeder's declared default set, so the next
        // default-set adjustment does not redden this class (the old "1 connection / ollama" literals
        // did exactly that after task-944).
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "the first run creates exactly the declared instance-layer default set");
        assertEquals(seedProviderIds(), instanceProviderIds(),
                "the instance-layer connection set equals the declared first-run default set");
        assertEquals(Set.of("deepseek", "opencode-go"), seedProviderIds(),
                "the shipped first-run set is DeepSeek plus OpenCode Go, both under the default key");
        assertEquals(0, countWhere("provider_connections", "connection_key <> 'default'"),
                "every seeded instance connection uses the default connection key");
        assertTrue(providerCatalog.providerIds().containsAll(seedProviderIds()),
                "the seed set may only name providers the catalog declares; seed=" + seedProviderIds());
        assertEquals(0, countWhere("provider_connections", "provider_id = 'ollama'"),
                "a fresh install must not seed the retired single Ollama default");
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"), "Lead + WorkerA + WorkerB");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "one principal per guard template");
        // task-994: a fresh install grants instance-scope WS_RUNNER (exec reach) to the Lead only.
        // This is the DB reading behind the "default surface stays minimal" ruling — Workers must
        // not be executable by default, and the row must be deletable (is_seed=false).
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM grant_preset_bindings b"
                + " JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'agent_principal' AND b.scope_type = 'instance'"
                + " AND r.name = 'WS_RUNNER'", Integer.class),
                "exactly one instance exec grant after the first run");
        assertEquals(List.of("Lead"), jdbc.queryForList("SELECT p.name FROM grant_preset_bindings b"
                + " JOIN grant_presets r ON r.id = b.role_id"
                + " JOIN agent_principals p ON p.id = b.subject_id"
                + " WHERE b.subject_type = 'agent_principal' AND b.scope_type = 'instance'"
                + " AND r.name = 'WS_RUNNER' ORDER BY 1", String.class),
                "the Lead is the only seeded subject with exec reach");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM grant_preset_bindings b"
                + " JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'agent_principal' AND b.scope_type = 'instance'"
                + " AND r.name = 'WS_RUNNER' AND b.is_seed = TRUE", Integer.class),
                "the exec grant must be reversible: the instance-admin switch owns it, so is_seed=false");
        assertEquals(4, count("org_units"), "the content seed adds no org unit beyond the V275 baseline");
        assertEquals(8, count("org_unit_members"),
                "the admin, three subjects and four guards are all placed");
        assertEquals(headBeforeContentSeed, appliedMigrationHead(),
                "the content seed writes rows, never migrations");

        Workspace workspace = workspaces
                .findByCreateIdempotencyKeyAndDeletedAtIsNull(FirstRunContentSeeder.WORKSPACE_IDEMPOTENCY_KEY)
                .orElseThrow(() -> new AssertionError("the default workspace must carry the seed key"));
        assertEquals(FirstRunContentSeeder.WORKSPACE_NAME, workspace.getName());
        assertEquals(FirstRunContentSeeder.WORKSPACE_STORAGE_MODE, workspace.getStorageMode());
        assertEquals("windows-mxc", workspace.getExecutionMode(),
                "the seed names no backend: WorkspaceService derives the direct_attach default");
        assertEquals(PathKey.lexical(workspaceRoot.toString()), workspace.getHostPath(),
                "the stored host path is the lexical canonical form of the resolved root");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'user' AND b.subject_id = ?::uuid"
                + " AND b.scope_type = 'workspace' AND b.scope_id = ?::uuid AND r.name = 'WS_OWNER'",
                Integer.class, adminId, workspace.getId().toString()),
                "the seeded admin owns the seeded workspace");

        // task-963: every declared entry must land with catalog-derived fields — a row may not name a
        // provider, base URL, or API type pair the catalog does not declare.
        for (FirstRunContentSeeder.SeedConnection spec : FirstRunContentSeeder.SEED_CONNECTIONS) {
            ProviderConnection connection = providerConnections
                    .findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(ProviderConnection.OWNER_INSTANCE,
                            instanceIdentity.ownerId(), spec.providerId(), FirstRunContentSeeder.CONNECTION_KEY)
                    .orElseThrow(() -> new AssertionError("the declared connection " + spec.providerId()
                            + " must be seeded"));
            assertEquals(ProviderConnection.OWNER_INSTANCE, connection.getOwnerType());
            assertEquals(instanceIdentity.ownerId(), connection.getOwnerId(), "scoped to the instance identity");
            assertEquals(spec.label(), connection.getLabel(), "the label comes from the declared seed entry");
            assertEquals(ProviderConnection.STATUS_UNVERIFIED, connection.getStatus(),
                    "the seed leaves an explicit terminal state instead of the create() in-flight VERIFYING");
            assertNull(connection.getCredentialId(),
                    "a credential-less seeded connection must stay " + ProviderConnection.STATUS_UNVERIFIED
                            + "; a forged READY would need one");
            assertEquals(providerCatalog.defaultBaseUrl(spec.providerId()), connection.getBaseUrl(),
                    "the base URL is catalog-derived, never a seed literal");
            ProviderCatalogService.ApiTypeRef type = providerCatalog.defaultApiType(spec.providerId());
            assertEquals(type.apiTypeId(), connection.getApiTypeId(), "the API type pair is catalog-derived");
            assertEquals(type.version(), connection.getApiTypeVersion(), "the API type pair is catalog-derived");
            assertEquals(providerCatalog.supportedPair(spec.providerId(), type.apiTypeId(), type.version())
                            .path("modelDiscovery").asText("remote-models"), connection.getModelDiscovery(),
                    "model discovery is catalog-derived, never a seed literal");
        }

        List<AgentPrincipal> subjects = agentPrincipals.findByCreatedByUserId(adminId).stream()
                .filter(subject -> AgentPrincipal.ORIGIN_USER.equals(subject.getOrigin()))
                .toList();
        assertEquals(Set.of(FirstRunContentSeeder.LEAD_NAME, "WorkerA", "WorkerB"),
                subjects.stream().map(AgentPrincipal::getName).collect(Collectors.toSet()));
        assertGuardSeeds(adminId);
        Map<String, AgentPrincipal> byName = subjects.stream()
                .collect(Collectors.toMap(AgentPrincipal::getName, subject -> subject));
        Map<String, AgentPrincipal> guardsByName = agentPrincipals.findByCreatedByUserId(adminId).stream()
                .filter(subject -> AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(subject.getOrigin()))
                .collect(Collectors.toMap(AgentPrincipal::getName, subject -> subject));
        for (AgentPrincipal subject : subjects) {
            // task-1670: the DeepSeek catalog entry now declares its machine-readable default, so the
            // first-run subjects must land with that provider/model pair instead of staying 待绑定.
            assertEquals("deepseek", subject.getDefaultModelProvider(),
                    "the first seeded provider is DeepSeek");
            assertEquals("deepseek-flash", subject.getDefaultModelName(),
                    "the catalog defaultModel is the first-run model id");
        }
        // Keep the expectation tied to the catalog rather than to a literal provider list: the first
        // connection is the provider whose defaultModel the three subjects inherit.
        String intentProvider = FirstRunContentSeeder.SEED_CONNECTIONS.get(0).providerId();
        assertEquals("deepseek-flash",
                FirstRunSeedModelIntent.resolve(intentProvider, providerCatalog.require(intentProvider)).model(),
                "the seed resolves the catalog-declared default model for " + intentProvider);
        assertFalse(first.lastModelIntentPending(),
                "a catalog default must clear the 待绑定 state");
        assertEquals(FirstRunContentSeeder.LEADERS_UNIT_ID,
                orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, byName.get("Lead").getId())
                        .orElseThrow(() -> new AssertionError("Lead must sit in the leaders unit")));
        for (String worker : List.of("WorkerA", "WorkerB")) {
            assertEquals(FirstRunContentSeeder.EXECUTION_UNIT_ID,
                    orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, byName.get(worker).getId())
                            .orElseThrow(() -> new AssertionError(worker + " must sit in the execution unit")));
        }
        int roleBindingsAfterFirst = count("grant_preset_bindings");
        assertTrue(roleBindingsAfterFirst > roleBindingsBefore, "materialising subjects writes role bindings");
        assertEquals(7, count("agent_principals"),
                "task-2200: a fresh seed must expose three USER subjects plus four guard Agents");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "task-2200: decision/context/tool/skill guards are created from their templates");
        assertEquals(8, count("org_unit_members"),
                "task-2200: three subjects, four guards and the admin are all org-unit members");
        for (String guardName : List.of("DecisionGuard", "ContextGuard", "ToolGuard", "SkillGuard")) {
            assertEquals(FirstRunContentSeeder.CENTRAL_UNIT_ID,
                    orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND,
                                    guardsByName.get(guardName).getId())
                            .orElseThrow(() -> new AssertionError(
                                    guardName + " must sit in the central unit")));
        }

        // task-932 (D-1922 / 根源1): the default agent SET is materialized onto the seeded workspace
        // through the ordinary create path (not written by the seed itself), so a fresh install no
        // longer answers「此工作区尚未绑定智能体」 the first time a session is created there.
        assertEquals(7, count("workspace_agents"),
                "the seeded workspace carries Lead, both workers and the four guards");
        assertEquals(4, jdbc.queryForObject(
                        "SELECT count(*) FROM workspace_agents w"
                                + " JOIN agent_principals p ON p.id = w.principal_id"
                                + " WHERE w.workspace_id = ?::uuid AND p.origin = 'SYSTEM_PRESET'",
                        Integer.class, workspace.getId().toString()),
                "all four preset guards must be materialized as default workspace agents");
        assertEquals(List.of("ContextGuard", "DecisionGuard", "Lead", "SkillGuard", "ToolGuard",
                        "WorkerA", "WorkerB"),
                jdbc.queryForList("SELECT p.name FROM workspace_agents w"
                                + " JOIN agent_principals p ON p.id = w.principal_id"
                                + " WHERE w.workspace_id = ?::uuid AND w.cap_source = 'baseline'"
                                + " ORDER BY p.name", String.class, workspace.getId().toString()),
                "every default member is materialized as a baseline binding");
        String seededDefaultSet = configService.layerEntries("instance", "agent-config", null, null)
                .get("defaultParticipants");
        assertNotNull(seededDefaultSet, "the instance default agent set must be seeded");
        assertTrue(seededDefaultSet.contains(byName.get("Lead").getId().toString())
                        && seededDefaultSet.contains(byName.get("WorkerA").getId().toString())
                        && seededDefaultSet.contains(byName.get("WorkerB").getId().toString())
                        && seededDefaultSet.contains("\"role\":\"GUARD\""),
                "the default roster names every seeded subject and marks guards explicitly: "
                        + seededDefaultSet);
        assertTrue(seededDefaultSet.indexOf(byName.get("Lead").getId().toString())
                        < seededDefaultSet.indexOf(byName.get("WorkerA").getId().toString()),
                "Lead is listed first, matching the order seedSubjects creates them in");
        assertTrue(seededDefaultSet.contains("\"principalId\":\"" + byName.get("Lead").getId()
                        + "\",\"deliveryDefaults\":[\"to\"]"),
                "Lead is the initial default TO: " + seededDefaultSet);
        assertEquals(7, jdbc.queryForObject(
                "SELECT jsonb_array_length(config_value::jsonb) FROM config"
                        + " WHERE layer = 'instance' AND domain = 'agent-config'"
                        + " AND config_key = 'defaultParticipants'", Integer.class),
                "task-2200: guards are provided default members, never implicit TO targets");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM agent_principals p"
                        + " JOIN agent_templates t ON t.id::text = p.template_id"
                        + " WHERE p.origin = ? AND t.enabled",
                Integer.class, AgentPrincipal.ORIGIN_SYSTEM_PRESET),
                "every guard template stays disabled after the seed");
        assertEquals(byName.get("Lead").getId().toString(),
                configService.instanceValue("agent-config", "defaultAgentPrincipalId"),
                "the seeded default Agent points at Lead, independently of defaultParticipants");
        assertFreshSessionGuardDefaults(adminId, workspace, seededDefaultSet);
        dumpReadings("after-first-start");

        // Second start: every write is keyed, so the reading must be identical row-for-row.
        FirstRunContentSeeder second = seeder(FirstRunContentSeeder.MODE_TRUE);
        second.seed(admin);
        assertEquals(List.of(), second.lastRunWarnings(), "a second start warns about nothing either");
        assertEquals(1, count("workspaces"), "second start inserts no workspace");
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "second start inserts no provider connection");
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "second start inserts no subject");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "second start inserts no guard");
        assertEquals(7, count("workspace_agents"), "second start inserts no default binding");
        assertEquals(4, count("org_units"), "second start inserts no org unit beyond the V275 baseline");
        assertEquals(8, count("org_unit_members"), "second start moves nobody");
        assertEquals(roleBindingsAfterFirst, count("grant_preset_bindings"), "second start inserts no role binding");
        assertEquals(headBeforeContentSeed, appliedMigrationHead(),
                "second start applies no migration");
        dumpReadings("after-second-start");

        // And the product default (auto) is a no-op on an instance that already has content.
        FirstRunContentSeeder auto = seeder(FirstRunContentSeeder.MODE_AUTO);
        auto.seed(admin);
        assertEquals(1, count("workspaces"), "auto must not touch a non-empty instance");
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "auto must not touch a non-empty instance");
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "auto must not touch a non-empty instance");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "auto must not touch a non-empty instance");
        assertEquals(8, count("org_unit_members"), "auto must not touch a non-empty instance");

        // task-1702: losing the placement half must be repairable without re-creating a subject,
        // re-granting a preset, or appending a second persona revision.
        assertPlacementRecovery(admin, byName, roleBindingsAfterFirst);

        // DSD-1520 Q3: place() is an upsert, so an unconditional call would silently undo an operator's
        // move. Move Lead to the execution group behind the seeder's back, force the seed again, and the
        // row must still be where the operator put it.
        UUID leadId = byName.get("Lead").getId();
        jdbc.update("UPDATE org_unit_members SET org_unit_id = ? WHERE member_kind = ? AND member_id = ?",
                FirstRunContentSeeder.EXECUTION_UNIT_ID, FirstRunContentSeeder.AGENT_MEMBER_KIND, leadId);
        seeder(FirstRunContentSeeder.MODE_TRUE).seed(admin);
        assertEquals(FirstRunContentSeeder.EXECUTION_UNIT_ID,
                orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, leadId)
                        .orElseThrow(() -> new AssertionError("Lead must stay where the operator moved it")),
                "a re-run must not move a placed subject back: place() is an upsert, so the guard is the"
                        + " findUnitOf(...).isPresent() check, not the INSERT's own semantics");
        assertEquals(8, count("org_unit_members"), "no extra placement row appeared");

        // task-932 reverse proof on the seed path: changing the instance default AFTER the seeded
        // workspace exists must leave its local rows untouched (materialization is forward-only).
        configService.putLayer("instance", "agent-config",
                Map.of("defaultParticipants", "[{\"principalKind\":\"AGENT\",\"principalId\":\""
                        + byName.get("WorkerA").getId() + "\"}]"), "admin", null, null);
        seeder(FirstRunContentSeeder.MODE_TRUE).seed(admin);
        assertEquals(7, count("workspace_agents"),
                "an upper-layer default edit must never rewrite an existing workspace");
        assertEquals(List.of("ContextGuard", "DecisionGuard", "Lead", "SkillGuard", "ToolGuard",
                        "WorkerA", "WorkerB"),
                jdbc.queryForList("SELECT p.name FROM workspace_agents w"
                                + " JOIN agent_principals p ON p.id = w.principal_id"
                                + " WHERE w.workspace_id = ?::uuid ORDER BY p.name", String.class,
                        workspace.getId().toString()),
                "the seven original bindings are still the only ones");
    }

    /**
     * task-1702: drop the three seeded org-unit memberships, then re-run the seed with a fresh status
     * root (so {@code MODE_TRUE} re-runs every group). The repair must restore only the missing
     * memberships and leave every create-keyed row exactly as it was.
     */
    private void assertFreshSessionGuardDefaults(String adminId, Workspace workspace,
                                                 String configuredRoster) {
        Map<String, AgentPrincipal> principals = agentPrincipals.findByCreatedByUserId(adminId).stream()
                .collect(Collectors.toMap(AgentPrincipal::getName, principal -> principal));
        TenantContext.setUserId(adminId);
        TenantContext.setWorkspaceId(workspace.getId().toString());
        try {
            var first = sessions.createAgentSession(adminId, workspace.getId().toString(),
                    "guard defaults", null, null, null, null, null, null);
            Map<String, String> firstPolicies = participantPolicies(first.getId());
            assertEquals("MUTED", firstPolicies.get("DecisionGuard"));
            assertEquals("MUTED", firstPolicies.get("ContextGuard"));
            assertEquals("MUTED", firstPolicies.get("ToolGuard"));
            assertEquals("MUTED", firstPolicies.get("SkillGuard"));
            assertEquals("ALWAYS", firstPolicies.get("Lead"),
                    "the default TO participant keeps the R3 respond-always contract");
            assertEquals("WHEN_MENTIONED", firstPolicies.get("WorkerA"));
            assertEquals("WHEN_MENTIONED", firstPolicies.get("WorkerB"));

            StringBuilder explicit = new StringBuilder("[");
            boolean firstEntry = true;
            for (String name : List.of("Lead", "WorkerA", "WorkerB", "DecisionGuard",
                    "ContextGuard", "ToolGuard", "SkillGuard")) {
                if (!firstEntry) {
                    explicit.append(',');
                }
                firstEntry = false;
                explicit.append("{\"principalKind\":\"AGENT\",\"principalId\":\"")
                        .append(principals.get(name).getId()).append("\",\"role\":\"")
                        .append(name.endsWith("Guard") ? "GUARD" : "MEMBER").append('"');
                // The explicit block replaces the seeded `deliveryDefaults:["to"]`, so Lead's default
                // TO has to be spelled out here or it falls back to the role default (WHEN_MENTIONED).
                if ("DecisionGuard".equals(name)) {
                    explicit.append(",\"respondPolicy\":\"WHEN_MENTIONED\"");
                } else if ("Lead".equals(name)) {
                    explicit.append(",\"deliveryDefaults\":[\"to\"]");
                }
                explicit.append('}');
            }
            explicit.append(']');
            assertNotNull(configuredRoster, "the seeded roster must exist before it is overridden");
            configService.putLayer("instance", "agent-config",
                    Map.of("defaultParticipants", explicit.toString()), "admin", null, null);

            var second = sessions.createAgentSession(adminId, workspace.getId().toString(),
                    "guard explicit", null, null, null, null, null, null);
            Map<String, String> secondPolicies = participantPolicies(second.getId());
            assertEquals("WHEN_MENTIONED", secondPolicies.get("DecisionGuard"),
                    "an explicit respondPolicy overrides the GUARD default");
            assertEquals("MUTED", secondPolicies.get("ContextGuard"));
            assertEquals("MUTED", secondPolicies.get("ToolGuard"));
            assertEquals("MUTED", secondPolicies.get("SkillGuard"));
        } finally {
            TenantContext.clear();
        }
    }

    private Map<String, String> participantPolicies(UUID sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.name, sp.role, sp.respond_policy FROM session_participants sp"
                        + " JOIN agent_principals p ON p.id = sp.principal_id"
                        + " WHERE sp.session_id = ? AND sp.principal_kind = 'AGENT'",
                sessionId);
        Map<String, String> policies = new java.util.LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            policies.put(String.valueOf(row.get("name")),
                    String.valueOf(row.get("respond_policy")));
        }
        for (String guard : List.of("DecisionGuard", "ContextGuard", "ToolGuard", "SkillGuard")) {
            assertTrue(policies.containsKey(guard), "missing guard participant " + guard);
        }
        return policies;
    }

    private void assertPlacementRecovery(User admin, Map<String, AgentPrincipal> byName,
                                         int roleBindingsAfterFirst) {
        jdbc.update("DELETE FROM org_unit_members WHERE member_kind = ?",
                FirstRunContentSeeder.AGENT_MEMBER_KIND);
        assertEquals(1, count("org_unit_members"),
                "only the admin is left after the placement rows are dropped");
        int personaRevisionsBeforeRecovery = jdbc.queryForObject(
                "SELECT coalesce(sum(jsonb_array_length(template_snapshot->'personaRevisions')), 0)"
                        + " FROM agent_principals WHERE origin = 'USER'", Integer.class);
        assertEquals(3, personaRevisionsBeforeRecovery,
                "each seeded subject starts with exactly one persona revision");

        FirstRunContentSeeder recovery = seeder(FirstRunContentSeeder.MODE_TRUE,
                workspaceRoot.resolve("recovery"));
        recovery.seed(admin);
        assertEquals(List.of(), recovery.lastRunWarnings(), "the placement repair warns about nothing");
        assertEquals(8, count("org_unit_members"), "all seven missing placements are restored");
        assertEquals(FirstRunContentSeeder.LEADERS_UNIT_ID,
                orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, byName.get("Lead").getId())
                        .orElseThrow(() -> new AssertionError("Lead must be re-placed in the leaders unit")));
        for (String worker : List.of("WorkerA", "WorkerB")) {
            assertEquals(FirstRunContentSeeder.EXECUTION_UNIT_ID,
                    orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND,
                                    byName.get(worker).getId())
                            .orElseThrow(() -> new AssertionError(
                                    worker + " must be re-placed in the execution unit")));
        }
        for (Map<String, Object> guard : jdbc.queryForList(
                "SELECT id FROM agent_principals WHERE origin = ?", AgentPrincipal.ORIGIN_SYSTEM_PRESET)) {
            assertEquals(FirstRunContentSeeder.CENTRAL_UNIT_ID,
                    orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND,
                                    (UUID) guard.get("id"))
                            .orElseThrow(() -> new AssertionError(
                                    "guard " + guard.get("id") + " must be re-placed in the central unit")));
        }
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "placement repair must not re-create a subject");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "placement repair must not re-create a guard");
        assertEquals(7, count("workspace_agents"), "placement repair must not duplicate workspace bindings");
        assertEquals(roleBindingsAfterFirst, count("grant_preset_bindings"),
                "placement repair must not duplicate the seeded exec grant");
        assertEquals(personaRevisionsBeforeRecovery,
                jdbc.queryForObject("SELECT coalesce(sum(jsonb_array_length(template_snapshot->'personaRevisions')), 0)"
                        + " FROM agent_principals WHERE origin = 'USER'", Integer.class),
                "placement repair must not append a persona revision");
    }

    /**
     * task-2181: the four guard principals are created from V276's template/preset pairs, and the
     * seed neither enables a decision profile nor injects them into a session. As default workspace
     * members they may project their declared subscriptions; that is not a default TO.
     */
    private void assertGuardSeeds(String adminId) {
        List<Map<String, Object>> guards = jdbc.queryForList(
                "SELECT id, name, template_id, preset_id, origin, created_by_user_id"
                        + " FROM agent_principals WHERE origin = ? ORDER BY template_id",
                AgentPrincipal.ORIGIN_SYSTEM_PRESET);
        assertEquals(FirstRunContentSeeder.GUARD_SEEDS.size(), guards.size(),
                "one guard principal per seeded template");
        for (FirstRunContentSeeder.GuardSeed spec : FirstRunContentSeeder.GUARD_SEEDS) {
            Map<String, Object> row = guards.stream()
                    .filter(candidate -> spec.templateId().toString().equals(candidate.get("template_id")))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("missing guard for template " + spec.templateId()));
            assertEquals(spec.name(), row.get("name"), "the display name is the seed's stable name");
            assertEquals(spec.presetId().toString(), row.get("preset_id"),
                    "the principal carries the matching V276 preset");
            assertEquals(UUID.fromString(adminId), row.get("created_by_user_id"),
                    "the seed admin is the audit creator");
        }
        assertEquals(0, count("decision_guard_profiles"), "no enabled decision profile is pre-created");
        assertEquals(0, count("guard_surface_applications"), "no apply row exists before an opt-in");
        assertTrue(jdbc.queryForObject(
                        "SELECT count(*) FROM trigger_subscriptions"
                                + " WHERE owner_principal_kind = 'agent' AND owner_principal_id IN"
                                + " (SELECT id FROM agent_principals WHERE origin = ?)",
                        Integer.class, AgentPrincipal.ORIGIN_SYSTEM_PRESET) > 0,
                "a default-bound guard projects its declared subscriptions");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM session_participants"
                        + " WHERE principal_kind = 'AGENT' AND principal_id IN"
                        + " (SELECT id FROM agent_principals WHERE origin = ?)",
                Integer.class, AgentPrincipal.ORIGIN_SYSTEM_PRESET),
                "the seed never injects the guard into a session");
    }

    /**
     * Prints the table counts and the applied migration head, so the evidence file can quote a
     * reading that came from the run instead of restating the assertions. {@code version} in
     * {@code flyway_schema_history} is TEXT, hence the {@code ::int} cast: a textual maximum would
     * answer {@code 99} for a chain that reached {@code 181}.
     */
    private void dumpReadings(String stage) {
        System.out.println("[seed-readings] stage=" + stage
                + " workspaces=" + count("workspaces")
                + " provider_connections=" + count("provider_connections")
                + " agent_principals=" + count("agent_principals")
                + " org_units=" + count("org_units")
                + " org_unit_members=" + count("org_unit_members")
                + " workspace_agents=" + count("workspace_agents")
                + " guard_workspace_agents=" + jdbc.queryForObject(
                        "SELECT count(*) FROM workspace_agents w"
                                + " JOIN agent_principals p ON p.id = w.principal_id"
                                + " WHERE p.origin = 'SYSTEM_PRESET'", Integer.class)
                + " grant_preset_bindings=" + count("grant_preset_bindings")
                + " flyway_max_version=" + appliedMigrationHead());
    }

    /** Hand-built seeder: the gate and the root are constructor arguments, so the test owns them. */
    private FirstRunContentSeeder seeder(String mode) {
        return seeder(mode, workspaceRoot);
    }

    private FirstRunContentSeeder seeder(String mode, Path root) {
        return new FirstRunContentSeeder(workspaceService, workspaces, providerConnectionService,
                providerConnections, agentPrincipalService, agentTemplateService, agentPrincipals,
                orgUnits, orgUnitMembers,
                instanceIdentity, instanceOwnership, environment,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate", mode,
                root.toString(), providerCatalog, configService,
                presetBindings, presets, grantMaterializer, audit, null);
    }

    private int count(String table) {
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        assertNotNull(rows, "count(*) must never be null for " + table);
        return rows;
    }

    /** task-963: the declared first-run default set, not a literal provider-name array. */
    private static Set<String> seedProviderIds() {
        return FirstRunContentSeeder.SEED_CONNECTIONS.stream()
                .map(FirstRunContentSeeder.SeedConnection::providerId)
                .collect(Collectors.toSet());
    }

    /** Every instance-layer connection currently in the database, in the same key space as the seed set. */
    private Set<String> instanceProviderIds() {
        return jdbc.queryForList("SELECT provider_id FROM provider_connections WHERE owner_type = ?",
                String.class, ProviderConnection.OWNER_INSTANCE).stream().collect(Collectors.toSet());
    }

    private int countWhere(String table, String predicate) {
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + predicate, Integer.class);
        assertNotNull(rows, "count(*) must never be null for " + table);
        return rows;
    }

    /** Flyway head as an integer: the version column is text, so text ordering would read 99 > 181. */
    private int appliedMigrationHead() {
        Integer head = jdbc.queryForObject("SELECT coalesce(max(version::int), 0) FROM flyway_schema_history"
                + " WHERE success AND version ~ '^[0-9]+$'", Integer.class);
        assertNotNull(head, "flyway_schema_history must be readable");
        return head;
    }
}
