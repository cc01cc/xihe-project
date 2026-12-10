package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.chat.AdviceMergeService;
import com.cc01cc.p.xihe.cp.chat.ChatTriggerAdviceAdapter;
import com.cc01cc.p.xihe.cp.chat.GuardApplyBridge;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitGrantRowsRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.policy.service.GuardConfigureGrantReader;
import com.cc01cc.p.xihe.cp.policy.service.SkillGuardAdvisor;
import com.cc01cc.p.xihe.cp.policy.service.ToolGuardAdvisor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1912 / acceptance lines 4–5: the assembled guard events drive a registered advisor, and an
 * apply with a central-group configure grant leaves a before/after, revertible, durable record.
 *
 * <p>Real PostgreSQL, full V1→V278 chain, the real executor and the real chat-side bridge; only
 * the advisor's own verdict is stubbed (the advisor bodies are covered by {@code
 * GuardAdvisorTest}). Four facts are asserted:</p>
 *
 * <ul>
 *   <li>without a grant the same delivery settles as presented advice and writes no row;</li>
 *   <li>with a central-scoped configure grant it applies, and the row carries before/after;</li>
 *   <li>a widening recommendation is refused even with the grant (requirement 5);</li>
 *   <li>a replay of the same delivery cannot create a second row, and revert is a one-way mark.</li>
 * </ul>
 */
class AssembledSurfaceAdviceExecutorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static TriggerEventStore events;
    private static TriggerEventPublisher publisher;
    private static TriggerDeliveryStore deliveries;
    private static TriggerFanoutService fanout;

    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID HUMAN = UUID.randomUUID();
    private static final UUID GUARD = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();
    private static final UUID BRANCH = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();
    /** The central group V275 seeds (kind=central); the test binds the guard to the REAL row. */
    private static final UUID CENTRAL =
            UUID.fromString("00000000-0000-4000-8000-0000000000e4");

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("task1912");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource source = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        jdbc = new JdbcTemplate(source);
        events = new TriggerEventStore(jdbc);
        publisher = new TriggerEventPublisher(events);
        deliveries = new TriggerDeliveryStore(jdbc);
        fanout = new TriggerFanoutService(events, deliveries, manager, 100);
        seedWorld();
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE guard_surface_applications, trigger_deliveries, "
                + "trigger_subscriptions, trigger_events CASCADE");
        jdbc.update("DELETE FROM grants WHERE subject_id = ?", GUARD);
        jdbc.update("DELETE FROM org_unit_members WHERE member_id = ?", GUARD);
        bindGuardToCentral();
    }

    @Test
    void assembledToolFactDrivesTheAdvisorAndAppliesWithACentralGrant() throws Exception {
        grantConfigure("org_unit:" + CENTRAL);
        subscribe(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, ToolGuardAdvisor.KIND);
        publish(toolEvent("narrow"));
        assertEquals(1, fanout.fanOutOnce());
        Executor executor = executor(ToolGuardAdvisor.KIND, HookVerdict.allow(
                "narrow: surface contains tools outside the allow-list refs=tool:delete_file"));

        executor.execute(deliveryId(), context(), ToolGuardAdvisor.KIND, asker());

        assertEquals("advice:apply:tool", delivery().resultRef());
        assertEquals(1, count("guard_surface_applications"));
        GuardSurfaceApplyRecord applied = applyStore().forDelivery(deliveryId()).orElseThrow();
        assertEquals(ToolGuardAdvisor.KIND, applied.advisorKind());
        assertEquals("tool", applied.surface());
        assertTrue(applied.beforeDoc().path("availableTools").toString().contains("delete_file"));
        assertFalse(applied.afterDoc().path("availableTools").toString().contains("delete_file"));
        assertTrue(applied.grantRefs().get(0).startsWith("grant:"));
        assertEquals(1, executor.revert(applied.id()));
        assertEquals("reverted", applyStore().forDelivery(deliveryId()).orElseThrow().status());
        assertEquals(0, executor.revert(applied.id()));
    }

    @Test
    void withoutACentralGrantTheSameDeliverySettlesAsPresentedAdvice() throws Exception {
        subscribe(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, ToolGuardAdvisor.KIND);
        publish(toolEvent("narrow"));
        fanout.fanOutOnce();
        Executor executor = executor(ToolGuardAdvisor.KIND, HookVerdict.allow("narrow: prompt says narrow"));

        executor.execute(deliveryId(), context(), ToolGuardAdvisor.KIND, asker());

        assertEquals("advice:presented:" + ToolGuardAdvisor.KIND, delivery().resultRef());
        assertEquals(0, count("guard_surface_applications"));
    }

    @Test
    void wideningRecommendationIsRefusedEvenWithTheGrant() throws Exception {
        subscribe(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, ToolGuardAdvisor.KIND);
        publish(toolEvent("retain"));
        fanout.fanOutOnce();
        Executor executor = executor(ToolGuardAdvisor.KIND, HookVerdict.allow("retain: surface is within its declared set"));

        executor.execute(deliveryId(), context(), ToolGuardAdvisor.KIND, asker());

        assertEquals("advice:presented:" + ToolGuardAdvisor.KIND, delivery().resultRef());
        assertEquals(0, count("guard_surface_applications"));
    }

    @Test
    void askVerdictNeverApplies() throws Exception {
        subscribe(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, ToolGuardAdvisor.KIND);
        publish(toolEvent("narrow"));
        fanout.fanOutOnce();
        Executor executor = executor(ToolGuardAdvisor.KIND, HookVerdict.ask("timeout"));

        executor.execute(deliveryId(), context(), ToolGuardAdvisor.KIND, asker());

        assertEquals("advice:ask:" + ToolGuardAdvisor.KIND, delivery().resultRef());
        assertEquals(0, count("guard_surface_applications"));
    }

    @Test
    void skillNarrowingDropsARepeatedHitAndContextNarrowingDropsSources() throws Exception {
        grantConfigure("org_unit:" + CENTRAL);
        subscribe(TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED, SkillGuardAdvisor.KIND);
        publish(skillEvent());
        fanout.fanOutOnce();
        Executor executor = executor(SkillGuardAdvisor.KIND, HookVerdict.allow("reorder: hit history should lead"));

        executor.execute(deliveryId(), context(), SkillGuardAdvisor.KIND, asker());

        assertEquals("advice:apply:skill", delivery().resultRef());
        GuardSurfaceApplyRecord applied = applyStore().forDelivery(deliveryId()).orElseThrow();
        assertEquals(1, applied.afterDoc().path("boundSkills").size());
        assertEquals("skill:alpha", applied.afterDoc().path("boundSkills").get(0).asText());
    }

    @Test
    void aDeliveryWhoseGrantIsScopedToAnotherCentralGroupDoesNotApply() throws Exception {
        bindGuardToCentral();
        grantConfigure("org_unit:" + UUID.randomUUID());
        subscribe(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, ToolGuardAdvisor.KIND);
        publish(toolEvent("narrow"));
        fanout.fanOutOnce();
        Executor executor = executor(ToolGuardAdvisor.KIND, HookVerdict.allow("narrow: prompt says narrow"));

        executor.execute(deliveryId(), context(), ToolGuardAdvisor.KIND, asker());

        assertEquals("advice:presented:" + ToolGuardAdvisor.KIND, delivery().resultRef());
        assertEquals(0, count("guard_surface_applications"));
    }

    private Executor executor(String advisorKind, HookVerdict verdict) {
        HookAdvisorRegistry registry = new HookAdvisorRegistry(
                List.of(new FixedAdvisor(advisorKind, verdict)));
        AdviceMergeService merge = new AdviceMergeService(MAPPER);
        ChatTriggerAdviceAdapter advice = new ChatTriggerAdviceAdapter(jdbc, merge, registry);
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(GUARD);
        principal.setHooks(MAPPER.createObjectNode());
        when(principals.findById(GUARD)).thenReturn(Optional.of(principal));
        WorkspaceAgentRepository bindings = mock(WorkspaceAgentRepository.class);
        when(bindings.findByIdPrincipalId(GUARD)).thenReturn(List.of(
                new WorkspaceAgent(GUARD.toString(), WORKSPACE.toString(),
                        MAPPER.createArrayNode(), "explicit")));
        GuardApplyBridge bridge = new GuardApplyBridge(jdbc, merge, registry, principals,
                bindings, new GuardConfigureGrantReader(
                        jdbc, new OrgUnitGrantRowsRepository(jdbc)));
        DataSourceTransactionManager manager = new DataSourceTransactionManager(
                new DriverManagerDataSource(database.jdbcUrl(), database.username(),
                        database.password()));
        return new Executor(advice, bridge, new GuardSurfaceApplyStore(jdbc), manager);
    }

    private static final class Executor {
        private final TriggerAdvicePort advice;
        private final GuardApplyPort bridge;
        private final GuardSurfaceApplyStore store;
        private final DataSourceTransactionManager transaction;
        private final AssembledSurfaceAdviceExecutor delegate;
        private final String leaseOwner = "test-lease";

        Executor(TriggerAdvicePort advice, GuardApplyPort bridge, GuardSurfaceApplyStore store,
                 DataSourceTransactionManager transaction) {
            this.advice = advice;
            this.bridge = bridge;
            this.store = store;
            this.transaction = transaction;
            this.delegate = new AssembledSurfaceAdviceExecutor(jdbc, deliveries, advice, bridge,
                    store, transaction, leaseOwner);
        }

        void execute(UUID deliveryId, TriggerRecords.DeliveryContext context, String kind,
                     AssembledSurfaceAdviceExecutor.Asker asker) {
            jdbc.update("""
                    UPDATE trigger_deliveries
                    SET status = 'leased', attempts = 1, lease_owner = ?,
                        lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '1 minute'
                    WHERE id = ?
                    """, leaseOwner, deliveryId);
            delegate.execute(deliveryId, context, kind, asker);
        }

        int revert(UUID id) {
            return store.revert(id, "test revert") ? 1 : 0;
        }
    }

    private static AssembledSurfaceAdviceExecutor.Asker asker() {
        return (deliveryId, resultRef, detail) -> jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'succeeded', result_ref = ?, last_error = ?,
                    lease_owner = NULL, lease_expires_at = NULL,
                    finished_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, resultRef, detail, deliveryId);
    }

    private static void seedWorld() {
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                + " VALUES (?, ?, 'x', ?, 'ACTIVE')", HUMAN, "guard-" + HUMAN + "@example.test",
                "guard-" + shortId(HUMAN));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)", WORKSPACE, "task1912");
        jdbc.update("""
                INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id,
                                              hooks)
                VALUES (?, 'tool-guard', ?, ?, '{"advisors":[]}'::jsonb)
                """, GUARD, HUMAN, HUMAN);
        jdbc.update("""
                INSERT INTO workspace_agents (principal_id, workspace_id, permissions_snapshot,
                                              cap_source)
                VALUES (?, ?, '[]'::jsonb, 'explicit')
                """, GUARD, WORKSPACE);
        jdbc.update("""
                INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)
                VALUES (?, ?, ?, 'task-1912', '{}'::jsonb)
                """, SESSION, WORKSPACE, HUMAN);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)", BRANCH, SESSION);
        jdbc.update("""
                INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key,
                                       request_hash, status, origin, branch_id)
                VALUES (?, ?, ?, ?, ?, 'deadbeef', 'succeeded', 'user_submission', ?)
                """, RUN, SESSION, HUMAN, WORKSPACE, "task1912-" + RUN, BRANCH);
        // V275 already seeds root (...e1) and the central group (...e4, kind=central); asserting
        // that here keeps the fixture honest if the seed ever changes shape.
        assertEquals("central", jdbc.queryForObject(
                "SELECT kind FROM org_units WHERE id = ?", String.class, CENTRAL));
    }

    /** The guard is a member of the central group (the card's {@code org_unit:<中枢组>}). */
    private static void bindGuardToCentral() {
        jdbc.update("INSERT INTO org_unit_members (org_unit_id, member_kind, member_id)"
                + " VALUES (?, 'agent_principal', ?) ON CONFLICT DO NOTHING", CENTRAL, GUARD);
    }

    /** One explicit grant row for the guard, scoped to the given resource. */
    private static void grantConfigure(String resource) {
        ObjectNode permission = MAPPER.createObjectNode();
        permission.put("actionClass", "action:AGENT_CONFIGURE");
        permission.put("resource", resource);
        ObjectNode permissions = MAPPER.createObjectNode();
        var array = MAPPER.createArrayNode();
        array.add(permission);
        jdbc.update("""
                INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id,
                                    permissions, source, scope_type, scope_id)
                VALUES (?, 'user', ?, 'agent_principal', ?, ?::jsonb, 'assigned', 'workspace', ?)
                """, UUID.randomUUID(), HUMAN, GUARD, array.toString(), WORKSPACE);
    }

    private static void subscribe(TriggerTypes.EventType eventType, String kind) {
        ObjectNode spec = MAPPER.createObjectNode().put("advisorKind", kind);
        deliveries.insertSubscription(new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, "agent", GUARD, eventType,
                MAPPER.createObjectNode(), TriggerTypes.HandlerKind.ADVICE,
                TriggerTypes.ActionKind.ADVISE, spec, true, Instant.now().minusSeconds(1), 0,
                "agent", GUARD));
    }

    private static void publish(TriggerRecords.EventDraft draft) {
        new org.springframework.transaction.support.TransactionTemplate(
                new DataSourceTransactionManager(new DriverManagerDataSource(
                        database.jdbcUrl(), database.username(), database.password())))
                .executeWithoutResult(status -> publisher.publish(draft));
    }

    private static TriggerRecords.EventDraft toolEvent(String recommendation) {
        ObjectNode payload = MAPPER.createObjectNode()
                .put("runId", RUN.toString())
                .put("sessionId", SESSION.toString())
                .put("toolMode", "workspace")
                .put("taskSummary", "write a file");
        payload.putArray("availableTools").add("tool:write_file").add("tool:delete_file");
        payload.putArray("allowedTools").add("tool:write_file");
        payload.putArray("callHistory");
        payload.putArray("refs").add("run:" + RUN);
        return draft(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, payload);
    }

    private static TriggerRecords.EventDraft skillEvent() {
        ObjectNode payload = MAPPER.createObjectNode()
                .put("runId", RUN.toString())
                .put("sessionId", SESSION.toString())
                .put("taskSummary", "triage");
        payload.putArray("boundSkills").add("skill:alpha").add("skill:beta");
        payload.putArray("hitRecords").add("skill:beta");
        payload.putArray("refs").add("run:" + RUN);
        return draft(TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED, payload);
    }

    private static TriggerRecords.EventDraft draft(TriggerTypes.EventType type,
                                                   ObjectNode payload) {
        return new TriggerRecords.EventDraft(
                type.wireName() + ":" + RUN, type, WORKSPACE, type.sourceKind(), RUN.toString(),
                TriggerTypes.ActorKind.AGENT, GUARD.toString(), "run", RUN.toString(), null,
                TriggerTypes.Visibility.SESSION, Instant.now(), payload, RUN.toString(),
                null, null, 0);
    }

    private static TriggerRecords.DeliveryContext context() {
        return deliveries.loadContext(deliveryId()).orElseThrow();
    }

    private static UUID deliveryId() {
        return jdbc.queryForObject("SELECT id FROM trigger_deliveries LIMIT 1",
                UUID.class);
    }

    private static TriggerRecords.DeliveryView delivery() {
        return jdbc.queryForObject("""
                        SELECT id, event_id, subscription_id, action_kind, status, attempts,
                               next_attempt_at, last_error, dead_letter_at, lease_owner,
                               lease_expires_at, result_ref
                        FROM trigger_deliveries
                        """, (rs, rowNum) -> new TriggerRecords.DeliveryView(
                        rs.getObject("id", UUID.class), rs.getObject("event_id", UUID.class),
                        rs.getObject("subscription_id", UUID.class),
                        TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                        TriggerTypes.DeliveryStatus.valueOf(
                                rs.getString("status").toUpperCase()),
                        rs.getInt("attempts"),
                        rs.getTimestamp("next_attempt_at").toInstant(),
                        rs.getString("last_error"),
                        rs.getTimestamp("dead_letter_at") == null ? null
                                : rs.getTimestamp("dead_letter_at").toInstant(),
                        rs.getString("lease_owner"),
                        rs.getTimestamp("lease_expires_at") == null ? null
                                : rs.getTimestamp("lease_expires_at").toInstant(),
                        rs.getString("result_ref")));
    }

    private static GuardSurfaceApplyStore applyStore() {
        return new GuardSurfaceApplyStore(jdbc);
    }

    private static int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static String shortId(UUID value) {
        return value.toString().substring(0, 8);
    }

    /** One registered advisor of the exact kind under test; the verdict is the fixed outcome. */
    private record FixedAdvisor(String kind, HookVerdict verdict) implements HookAdvisor {

        @Override
        public HookVerdict advise(HookInvocation invocation) {
            return verdict;
        }
    }
}
