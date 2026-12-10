package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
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
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1943: packaged startup is CP -> Agent -> Runtime, so the first seed's direct-attach probe
 * can see a runtime that is not listening yet. That must keep the workspace group pending (and
 * therefore retryable through {@code FirstRunContentSeedTrigger.retryIfPending()}), not turn into
 * a permanent skip. Once the probe becomes reachable, a second seed completes the workspace
 * without duplicating the other groups.
 */
class FirstRunContentSeedReadinessIntegrationTest extends AbstractIntegrationTest {

    private static final FirstRunSeedProbeStub PROBE =
            FirstRunSeedProbeStub.reportingAvailability(true, "windows-mxc");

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
    @Autowired
    private ConfigService configService;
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
    private InstanceOwnerRepository instanceOwners;
    @Autowired
    private DbLockTimeout dbLockTimeout;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @TempDir
    Path workspaceRoot;

    @Test
    void anUnreadyRuntimeLeavesTheWorkspacePendingAndARetryCompletesIt() {
        PROBE.answerStatus(503);
        User admin = users.findByEmail("admin@xihe.local")
                .orElseThrow(() -> new AssertionError("the seeded admin must exist on this lane"));
        assertEquals(0, count("workspaces"), "the instance starts without a workspace");

        FirstRunContentSeeder seeder = seeder();
        FirstRunContentSeedTrigger trigger = new FirstRunContentSeedTrigger(
                users, instanceOwners, seeder, dbLockTimeout, transactionManager,
                FirstRunContentSeeder.MODE_AUTO);
        trigger.afterFirstAccountCreated();

        assertEquals(0, count("workspaces"),
                "an unready runtime must not create a workspace it cannot serve");
        assertTrue(seeder.needsRetry(), "the workspace group must remain retryable");
        assertEquals("pending", groupState(seeder, FirstRunContentSeeder.GROUP_WORKSPACE),
                "Runtime not listening must stay pending, not terminal");
        assertTrue(seeder.lastRunWarnings().stream().anyMatch(w -> w.contains("RUNTIME_UNAVAILABLE")),
                "the pending warning must name the readiness failure, got: " + seeder.lastRunWarnings());

        PROBE.answerStatus(200);
        trigger.retryIfPending();

        assertEquals(1, count("workspaces"),
                "the retry completes the missing workspace once the runtime answers");
        assertFalse(seeder.needsRetry(), "all groups are terminal after the readiness retry");
        assertFalse(trigger.retryPending(), "the retry trigger clears its pending retry state");
        assertTrue(workspaces.findByCreateIdempotencyKeyAndDeletedAtIsNull(
                FirstRunContentSeeder.WORKSPACE_IDEMPOTENCY_KEY).isPresent(),
                "the retried workspace carries the seed idempotency key");
        assertEquals(FirstRunContentSeeder.SEED_CONNECTIONS.size(), count("provider_connections"),
                "the readiness retry does not duplicate the connections");
        assertEquals(3, countWhere("agent_principals", "origin = 'USER'"),
                "the readiness retry does not duplicate subjects");
        assertEquals(4, countWhere("agent_principals", "origin = 'SYSTEM_PRESET'"),
                "the readiness retry does not duplicate guards");
    }

    private FirstRunContentSeeder seeder() {
        return new FirstRunContentSeeder(workspaceService, workspaces, providerConnectionService,
                providerConnections, agentPrincipalService, agentTemplateService, agentPrincipals,
                orgUnits, orgUnitMembers,
                instanceIdentity, instanceOwnership, environment,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate",
                FirstRunContentSeeder.MODE_TRUE, workspaceRoot.toString(), providerCatalog, configService,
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

    @SuppressWarnings("unchecked")
    private static String groupState(FirstRunContentSeeder seeder, String group) {
        Map<String, Object> groups = (Map<String, Object>) seeder.statusSnapshot().get("groups");
        Map<String, Object> row = (Map<String, Object>) groups.get(group);
        return (String) row.get("status");
    }
}
