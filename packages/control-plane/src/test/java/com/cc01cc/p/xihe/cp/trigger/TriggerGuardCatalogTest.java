package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * task-1911 directed lane: the four guard events, the closed ADVISE/DECIDE_ON_BEHALF matrix and
 * the decision seam. The migration runs on real PostgreSQL so the V272 CHECK constraints are
 * exercised, not only the Java switch.
 */
class TriggerGuardCatalogTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID HUMAN = UUID.randomUUID();
    private static final UUID AGENT = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID PARTICIPANT = UUID.randomUUID();
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("task1911");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .target("267")
                .load()
                .migrate();
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute(new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Path.of(
                            "H:/zeogit/one/A03-xihe/packages/control-plane/src/main/resources/"
                                    + "db/migration/V272__task1911_trigger_guard_catalog.sql")),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | java.sql.SQLException failure) {
            throw new IllegalStateException("V272 could not be applied", failure);
        }
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, 'task-1911')",
                WORKSPACE);
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, 'task1911@example.test', 'x', 'task1911', 'ACTIVE')",
                HUMAN);
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'decision-guard', ?, ?, NULL)",
                AGENT, HUMAN, HUMAN);
        jdbc.update("INSERT INTO workspace_agents ("
                        + "principal_id, workspace_id, permissions_snapshot, cap_source)"
                        + " VALUES (?, ?, '[]'::jsonb, 'explicit')",
                AGENT, WORKSPACE);
        jdbc.update("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                        + " VALUES (?, ?, ?, 'task-1911', '{}'::jsonb)",
                SESSION, WORKSPACE, HUMAN);
        jdbc.update("INSERT INTO session_participants ("
                        + "id, session_id, principal_kind, principal_id, role, order_index,"
                        + " wake_policy, respond_policy)"
                        + " VALUES (?, ?, 'AGENT', ?, 'PRIMARY', 10, 'ALL_MESSAGES', 'ALWAYS')",
                PARTICIPANT, SESSION, AGENT);
    }

    @Test
    void guardEventCatalogCarriesSourceKindAndVisibility() {
        assertCatalog(TriggerTypes.EventType.USER_QUESTION_ASKED,
                "user.question.asked", TriggerTypes.SourceKind.USER_QUESTION,
                TriggerTypes.Visibility.OWNER);
        assertCatalog(TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED,
                "run.context.assembled", TriggerTypes.SourceKind.RUN_CONTEXT,
                TriggerTypes.Visibility.SESSION);
        assertCatalog(TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED,
                "tool.surface.assembled", TriggerTypes.SourceKind.TOOL_SURFACE,
                TriggerTypes.Visibility.SESSION);
        assertCatalog(TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED,
                "skill.surface.assembled", TriggerTypes.SourceKind.SKILL_SURFACE,
                TriggerTypes.Visibility.SESSION);
    }

    @Test
    void adviseAllowsOnlyTheFiveGuardTargetsAndDecideOnlyTwo() {
        List<TriggerTypes.EventType> advice = List.of(
                TriggerTypes.EventType.APPROVAL_REQUESTED,
                TriggerTypes.EventType.USER_QUESTION_ASKED,
                TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED,
                TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED,
                TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED);
        for (TriggerTypes.EventType eventType : TriggerTypes.EventType.values()) {
            assertEquals(advice.contains(eventType),
                    TriggerTypes.actionAllowed(TriggerTypes.ActionKind.ADVISE, eventType),
                    "advise matrix drift: " + eventType.wireName());
        }
        assertTrue(TriggerTypes.actionAllowed(
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                TriggerTypes.EventType.APPROVAL_REQUESTED));
        assertTrue(TriggerTypes.actionAllowed(
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                TriggerTypes.EventType.USER_QUESTION_ASKED));
        assertEquals(false, TriggerTypes.actionAllowed(
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED));
        assertEquals(false, TriggerTypes.actionAllowed(
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED));
    }

    @Test
    void invalidActionEventPairsAreRefusedAtTheServiceAndDatabaseBoundaries() {
        assertThrows(IllegalArgumentException.class, () ->
                TriggerValidation.requireValidSubscription(
                        WORKSPACE, "agent", AGENT,
                        TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED, JSON.createObjectNode(),
                        TriggerTypes.HandlerKind.DECISION,
                        TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                        adviseSpec("context-guard"), "agent", AGENT));
        assertThrows(IllegalArgumentException.class, () ->
                TriggerValidation.requireValidSubscription(
                        WORKSPACE, "agent", AGENT,
                        TriggerTypes.EventType.USER_QUESTION_ASKED, JSON.createObjectNode(),
                        TriggerTypes.HandlerKind.DECISION,
                        TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                        JSON.createObjectNode(), "agent", AGENT));
        assertThrows(IllegalArgumentException.class, () ->
                TriggerValidation.requireValidSubscription(
                        WORKSPACE, "agent", AGENT,
                        TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED, JSON.createObjectNode(),
                        TriggerTypes.HandlerKind.ADVICE,
                        TriggerTypes.ActionKind.ADVISE,
                        JSON.createObjectNode(), "agent", AGENT));
        TriggerValidation.requireValidSubscription(
                WORKSPACE, "agent", AGENT,
                TriggerTypes.EventType.USER_QUESTION_ASKED, JSON.createObjectNode(),
                TriggerTypes.HandlerKind.ADVICE, TriggerTypes.ActionKind.ADVISE,
                adviseSpec("decision-guard"), "agent", AGENT);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                        INSERT INTO trigger_subscriptions (
                            id, workspace_id, owner_principal_kind, owner_principal_id,
                            event_type, filter_json, handler_kind, action_kind, action_spec,
                            enabled, revision, created_by_principal_kind, created_by_principal_id
                        ) VALUES (?, ?, 'agent', ?, 'run.context.assembled', '{}'::jsonb,
                                  'decision', 'decide_on_behalf', '{"advisorKind":"context-guard"}',
                                  TRUE, 0, 'agent', ?)
                        """, UUID.randomUUID(), WORKSPACE, AGENT, AGENT));
    }

    @Test
    void missingDecisionExecutorSettlesAskWithoutCreatingRunsOrAutomation() {
        TriggerNotifyHumanAction notifyHuman = mock(TriggerNotifyHumanAction.class);
        TriggerWakeAgentAction wake = mock(TriggerWakeAgentAction.class);
        TriggerStartAgentRunAction startRun = mock(TriggerStartAgentRunAction.class);
        TriggerStartWorkspaceJobAction startJob = mock(TriggerStartWorkspaceJobAction.class);
        TriggerActionRegistry registry = new TriggerActionRegistry(
                notifyHuman, wake, startRun, startJob);

        TriggerActionExecutor.ActionOutcome outcome = registry.execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED,
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF, "decision-guard"));

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertEquals("decision:ask", outcome.resultRef());
        assertEquals(0, outcome.hints().size());
        verifyNoInteractions(notifyHuman, wake, startRun, startJob);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_runs WHERE workspace_id = ?",
                Integer.class, WORKSPACE));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_deliveries WHERE action_kind = 'decide_on_behalf'",
                Integer.class));
    }

    @Test
    void injectedDecisionExecutorReceivesTheContextAndNoAutomationActionRuns() {
        TriggerNotifyHumanAction notifyHuman = mock(TriggerNotifyHumanAction.class);
        TriggerWakeAgentAction wake = mock(TriggerWakeAgentAction.class);
        TriggerStartAgentRunAction startRun = mock(TriggerStartAgentRunAction.class);
        TriggerStartWorkspaceJobAction startJob = mock(TriggerStartWorkspaceJobAction.class);
        TriggerDecisionExecutor decisions = mock(TriggerDecisionExecutor.class);
        TriggerRecords.DeliveryContext context = context(
                TriggerTypes.EventType.USER_QUESTION_ASKED,
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF, "decision-guard");
        when(decisions.execute(context)).thenReturn(
                TriggerActionExecutor.ActionOutcome.succeeded("decision:decided",
                        List.of()));
        TriggerActionRegistry registry = new TriggerActionRegistry(
                notifyHuman, wake, startRun, startJob,
                List.of(decisions));

        TriggerActionExecutor.ActionOutcome outcome = registry.execute(context);

        assertEquals("decision:decided", outcome.resultRef());
        verify(decisions).execute(context);
        verifyNoInteractions(notifyHuman, wake, startRun, startJob);
    }

    @Test
    void decideSubscriptionCannotBeCreatedAsOrdinaryAutomation() {
        TriggerDeliveryStore deliveries = new TriggerDeliveryStore(jdbc);
        TriggerSubscriptionAuthorityPort authority = mock(TriggerSubscriptionAuthorityPort.class);
        when(authority.canManage(AGENT, WORKSPACE)).thenReturn(true);
        when(authority.activeAgent(WORKSPACE, AGENT)).thenReturn(true);
        TriggerSubscriptionService service = new TriggerSubscriptionService(
                deliveries, null, mock(AuditLogger.class), authority, jdbc);
        CpApiException refused = assertThrows(CpApiException.class, () ->
                service.createForCaller(WORKSPACE, AGENT, "agent", AGENT,
                        TriggerTypes.EventType.APPROVAL_REQUESTED, JSON.createObjectNode(),
                        TriggerTypes.ActionKind.DECIDE_ON_BEHALF,
                        adviseSpec("decision-guard")));
        assertEquals(400, refused.getStatus().value());
        assertEquals("INVALID_REQUEST", refused.getCode());
    }

    private static void assertCatalog(TriggerTypes.EventType eventType, String wireName,
                                      TriggerTypes.SourceKind sourceKind,
                                      TriggerTypes.Visibility visibility) {
        TriggerTypes.EventType parsed = TriggerTypes.EventType.fromWire(wireName);
        assertEquals(eventType, parsed);
        assertEquals(sourceKind, parsed.sourceKind());
        assertEquals(visibility, parsed.visibility());
    }

    private static ObjectNode adviseSpec(String kind) {
        return JSON.createObjectNode().put("advisorKind", kind);
    }

    private static TriggerRecords.DeliveryContext context(
            TriggerTypes.EventType eventType, TriggerTypes.ActionKind actionKind,
            String advisorKind) {
        ObjectNode payload = JSON.createObjectNode()
                .put("requestId", UUID.randomUUID().toString())
                .put("sessionId", SESSION.toString())
                .put("questionId", UUID.randomUUID().toString());
        TriggerRecords.DeliveryClaim claim = new TriggerRecords.DeliveryClaim(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, "worker");
        TriggerRecords.EventFact event = new TriggerRecords.EventFact(
                UUID.randomUUID(), "event-" + claim.id(), eventType, WORKSPACE,
                eventType.sourceKind(), RUN.toString(), TriggerTypes.ActorKind.AGENT,
                AGENT.toString(), "chat_run", RUN.toString(), 1L, eventType.visibility(),
                Instant.now(), Instant.now(), payload, null, null, null, 0);
        TriggerRecords.Subscription subscription = new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, "agent", AGENT, eventType,
                JSON.createObjectNode(), TriggerTypes.requiredHandler(actionKind),
                actionKind, adviseSpec(advisorKind), true, Instant.now(), 0,
                "agent", AGENT);
        return new TriggerRecords.DeliveryContext(claim, event, subscription,
                Instant.now().plusSeconds(30));
    }
}
