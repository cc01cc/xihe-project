package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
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
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-148 / DSD-1513 degradation path: a runtime that answers the direct-attach capability probe with
 * {@code available:false} must not cost the rest of the seed, and the missing workspace must be filled
 * in later without duplicating anything.
 *
 * <p>This is the card's "attached behaviour change" in test form. {@code preflightDirectAttach} returns
 * normally when the runtime is reachable but cannot serve the requested attach, and
 * {@link WorkspaceService#createWorkspace} would turn that same answer into a 503 — inside
 * {@code DataSeeder}'s transaction a 503 raised mid-run marks it rollback-only and the whole boot dies of
 * {@code UnexpectedRollbackException}. So the seed reads the answer first, warns, and creates no
 * workspace: the other three groups still land, and the boot still succeeds.</p>
 *
 * <p>The single test method flips the stub's answer and runs the seeder a second time, which is also the
 * only honest way to show "backfill" is not "duplicate": the workspace appears, the counts that were
 * already right stay put.</p>
 */
class FirstRunContentSeedBackfillIntegrationTest extends AbstractIntegrationTest {

    /** Answers {@code available:false}; the test flips it mid-run once the runtime "starts". */
    private static final FirstRunSeedProbeStub PROBE =
            FirstRunSeedProbeStub.reportingAvailability(false, "windows-mxc");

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
    private ConfigService configService;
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

    @TempDir
    Path workspaceRoot;

    @Test
    void anUnavailableRuntimeSkipsOnlyTheWorkspaceAndTheNextStartBackfillsIt() {
        User admin = users.findByEmail("admin@xihe.local")
                .orElseThrow(() -> new AssertionError("the seeded admin must exist: this lane runs"
                        + " cp.bootstrap.seed-admin=true"));
        assertEquals(0, count("workspaces"), "the instance starts without a workspace");

        FirstRunContentSeeder degraded = seeder(FirstRunContentSeeder.MODE_TRUE);
        // The reading that matters most: this call does not throw. A caught failure after a write would
        // have marked DataSeeder's transaction rollback-only, and the boot would fail later, elsewhere.
        degraded.seed(admin);

        assertEquals(0, count("workspaces"), "available=false must leave no workspace row behind");
        // task-963: the expected count is the seeder's declared default set, never a literal.
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "the declared connections do not depend on the workspace");
        assertEquals(seedProviderIds(), instanceProviderIds(),
                "the degraded run still writes exactly the declared first-run default set");
        assertTrue(providerCatalog.providerIds().containsAll(seedProviderIds()),
                "the seed set may only name providers the catalog declares; seed=" + seedProviderIds());
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "the subjects do not depend on the workspace either");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "the guards are default provided members, independent of the workspace");
        AgentPrincipal lead = agentPrincipals.findByCreatedByUserId(admin.getId().toString()).stream()
                .filter(principal -> AgentPrincipal.ORIGIN_USER.equals(principal.getOrigin()))
                .filter(principal -> FirstRunContentSeeder.LEAD_NAME.equals(principal.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the seeded Lead subject must exist"));
        assertEquals(lead.getId().toString(),
                configService.instanceValue("agent-config", "defaultAgentPrincipalId"),
                "task-1669: the instance default Agent is the seeded Lead");
        Set<String> seededPersonas = agentPrincipals.findByCreatedByUserId(admin.getId().toString())
                .stream()
                .filter(principal -> AgentPrincipal.ORIGIN_USER.equals(principal.getOrigin()))
                .map(principal -> principal.getTemplateSnapshot().path("systemPrompt").asText())
                .collect(Collectors.toSet());
        assertEquals(3, seededPersonas.size(),
                "task-1675: Lead/WorkerA/WorkerB each get a distinct seeded persona");
        assertEquals(8, count("org_unit_members"), "the admin, three subjects and four guards are placed");
        List<String> warnings = degraded.lastRunWarnings();
        assertEquals(1, warnings.size(), "exactly one degradation warning, got: " + warnings);
        assertTrue(warnings.get(0).contains("available=false"),
                "the warning has to name the runtime answer, got: " + warnings.get(0));
        assertTrue(warnings.get(0).contains("direct-attach"),
                "and the capability it asked the runtime about, got: " + warnings.get(0));
        assertTrue(degraded.needsRetry(), "the workspace group must remain retryable");
        assertEquals("pending", groupState(degraded, FirstRunContentSeeder.GROUP_WORKSPACE),
                "Runtime unavailable leaves only the workspace group pending");
        assertEquals("complete", groupState(degraded, FirstRunContentSeeder.GROUP_CONNECTIONS),
                "the connection group completed before the workspace probe");

        // The runtime comes up: the same CP-side seeder instance is retried from the next
        // bootstrap-status request. No restart and no second seeder instance are involved.
        PROBE.answerAvailable(true);
        degraded.seed(admin);
        assertEquals(List.of(), degraded.lastRunWarnings(), "nothing is left to warn about");
        assertTrue(!degraded.needsRetry(), "all groups are terminal after the backfill");

        assertEquals(1, count("workspaces"), "the same seeder backfills the one missing group");
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "backfill does not duplicate the connections");
        assertEquals(seedProviderIds(), instanceProviderIds(),
                "backfill leaves the instance connection set at the declared default set");
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "backfill does not duplicate the subjects");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "backfill does not duplicate the guards");
        assertEquals(4, count("org_units"), "backfill adds no org unit beyond the V275 baseline");
        assertEquals(8, count("org_unit_members"), "backfill does not move anybody");
        assertEquals(7, count("workspace_agents"), "backfill materializes three subjects and four guards");
        assertTrue(workspaces.findByCreateIdempotencyKeyAndDeletedAtIsNull(
                FirstRunContentSeeder.WORKSPACE_IDEMPOTENCY_KEY).isPresent(),
                "the backfilled workspace carries the seed idempotency key");
    }

    private FirstRunContentSeeder seeder(String mode) {
        return new FirstRunContentSeeder(workspaceService, workspaces, providerConnectionService,
                providerConnections, agentPrincipalService, agentTemplateService, agentPrincipals,
                orgUnits, orgUnitMembers,
                instanceIdentity, instanceOwnership, environment,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate", mode,
                workspaceRoot.toString(), providerCatalog, configService,
                presetBindings, presets, grantMaterializer, audit, null);
    }

    private int count(String table) {
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        assertNotNull(rows, "count(*) must never be null for " + table);
        return rows;
    }

    private int countWhere(String table, String predicate) {
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + predicate, Integer.class);
        assertNotNull(rows, "count(*) must never be null for " + table);
        return rows;
    }

    /** task-963: the declared first-run default set, not a literal provider-name array. */
    private static Set<String> seedProviderIds() {
        return FirstRunContentSeeder.SEED_CONNECTIONS.stream()
                .map(FirstRunContentSeeder.SeedConnection::providerId)
                .collect(Collectors.toSet());
    }

    private Set<String> instanceProviderIds() {
        return jdbc.queryForList("SELECT provider_id FROM provider_connections WHERE owner_type = ?",
                String.class, "INSTANCE").stream().collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private static String groupState(FirstRunContentSeeder seeder, String group) {
        Map<String, Object> groups = (Map<String, Object>) seeder.statusSnapshot().get("groups");
        Map<String, Object> row = (Map<String, Object>) groups.get(group);
        return (String) row.get("status");
    }
}
