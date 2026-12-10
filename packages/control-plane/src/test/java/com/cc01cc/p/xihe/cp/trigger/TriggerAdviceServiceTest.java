package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.chat.ChatTriggerAdviceAdapter;
import com.cc01cc.p.xihe.cp.chat.AdviceMergeService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.PrincipalSettingsSupport;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** PostgreSQL lane for durable approval advice: transaction, timeout, replay and crash recovery. */
class TriggerAdviceServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static TriggerEventStore events;
    private static TriggerEventPublisher publisher;
    private static TriggerDeliveryStore deliveries;
    private static TriggerFanoutService fanout;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("trigger1709");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource source = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(manager);
        events = new TriggerEventStore(jdbc);
        publisher = new TriggerEventPublisher(events);
        deliveries = new TriggerDeliveryStore(jdbc);
        fanout = new TriggerFanoutService(events, deliveries, manager, 100);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE human_notifications, trigger_deliveries, "
                + "trigger_subscriptions, trigger_events CASCADE");
    }

    @Test
    void eventAndDurableAdviceProduceOnePatchWithoutCreatingExecutionObjects() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        publish(fixture);
        assertEquals(1, fanout.fanOutOnce());
        TriggerAdviceService service = service(List.of(new FixedAdvisor(
                "context-guard", HookVerdict.allow("safe path"))), 500L);

        assertEquals(1, service.runOnce());
        assertEquals(0, service.runOnce());

        TriggerRecords.DeliveryView delivery = delivery(fixture);
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, delivery.status());
        assertEquals(1, delivery.attempts());
        assertEquals("advice:patch:context-guard", delivery.resultRef());
        var hooks = MAPPER.readTree(summary(fixture)).path("hooks").path("advisors");
        assertEquals(1, hooks.size(), "replay must not append a second advice row");
        assertEquals("approve", hooks.get(0).path("verdict").asText());
        assertEquals(1, count("chat_runs", fixture.workspaceId()));
        assertEquals(1, count("sessions", fixture.workspaceId()));
        assertEquals(0, count("workspace_jobs", fixture.workspaceId()));
    }

    @Test
    void duplicateAdviceDeliveryDoesNotAppendASecondPatch() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        publish(fixture);
        fanout.fanOutOnce();
        TriggerAdviceService service = service(List.of(new FixedAdvisor(
                "context-guard", HookVerdict.allow("safe path"))), 500L);

        assertEquals(1, service.runOnce());
        jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'pending', attempts = 0, result_ref = NULL,
                    next_attempt_at = CURRENT_TIMESTAMP, last_error = NULL,
                    lease_owner = NULL, lease_expires_at = NULL, finished_at = NULL
                """);
        assertEquals(1, service.runOnce());

        TriggerRecords.DeliveryView delivery = delivery(fixture);
        assertEquals(1, delivery.attempts());
        assertEquals("advice:presented:context-guard", delivery.resultRef());
        assertEquals(1, MAPPER.readTree(summary(fixture))
                .path("hooks").path("advisors").size());
    }

    @Test
    void timeoutSettlesAsAskExactlyOnceAndNeverRetries() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        publish(fixture);
        fanout.fanOutOnce();
        TriggerAdviceService service = service(List.of(new SlowAdvisor()), 100L);

        assertEquals(1, service.runOnce());
        assertEquals(0, service.runOnce());

        TriggerRecords.DeliveryView delivery = delivery(fixture);
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, delivery.status());
        assertEquals(1, delivery.attempts());
        assertEquals("advice:ask:timeout", delivery.resultRef());
        assertTrue(MAPPER.readTree(summary(fixture)).path("hooks").isMissingNode());
    }

    @Test
    void exceptionSettlesAsAskExactlyOnceAndNeverRetries() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        publish(fixture);
        fanout.fanOutOnce();
        TriggerAdviceService service = service(List.of(new FailingAdvisor()), 500L);

        assertEquals(1, service.runOnce());
        assertEquals(0, service.runOnce());

        TriggerRecords.DeliveryView delivery = delivery(fixture);
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, delivery.status());
        assertEquals(1, delivery.attempts());
        assertEquals("advice:ask:context-guard", delivery.resultRef());
        assertTrue(MAPPER.readTree(summary(fixture)).path("hooks").isMissingNode());
    }

    @Test
    void expiredLeaseRecoversAsAskAndDoesNotRetry() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        publish(fixture);
        fanout.fanOutOnce();
        jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'leased', attempts = 1, lease_owner = 'dead-worker',
                    lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'
                """);
        TriggerAdviceService service = service(List.of(
                new FixedAdvisor("context-guard", HookVerdict.deny("must not run"))), 500L);

        assertEquals(0, service.runOnce());

        TriggerRecords.DeliveryView delivery = delivery(fixture);
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, delivery.status());
        assertEquals(1, delivery.attempts());
        assertEquals("advice:ask:lease_expired", delivery.resultRef());
        assertTrue(MAPPER.readTree(summary(fixture)).path("hooks").isMissingNode());
    }

    @Test
    void approvalAndEventInsertRollBackTogether() {
        Fixture fixture = fixture();
        UUID requestId = UUID.randomUUID();
        assertThrows(DataAccessException.class, () -> transaction.executeWithoutResult(status -> {
            insertApproval(fixture, requestId);
            publisher.publish(event(fixture, requestId, UUID.randomUUID()));
        }));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM approval_requests WHERE request_id = ?",
                Integer.class, requestId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_events WHERE source_id = ?",
                Integer.class, requestId.toString()));
    }

    @Test
    void hookProjectionMaterializesOneAdviceAndDisablesItWhenRemoved() throws Exception {
        Fixture fixture = fixture();
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(fixture.principalId());
        principal.setHooks(MAPPER.readTree(
                "{\"advisors\":[{\"kind\":\"guard\",\"on\":[\"approval.requested\"]}]}"));
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        WorkspaceAgentRepository bindings = mock(WorkspaceAgentRepository.class);
        when(principals.findById(fixture.principalId())).thenReturn(Optional.of(principal));
        when(bindings.findByIdPrincipalId(fixture.principalId())).thenReturn(List.of(
                new WorkspaceAgent(fixture.principalId().toString(),
                        fixture.workspaceId().toString(), MAPPER.createArrayNode(), "explicit")));
        PrincipalSettingsSupport.AdviceProjection projection =
                new PrincipalSettingsSupport.AdviceProjection(
                        jdbc, principals, bindings, deliveries, MAPPER);

        projection.reconcile(fixture.principalId());
        projection.reconcile(fixture.principalId());
        assertEquals(1, adviceSubscriptions(fixture.principalId()));

        jdbc.update("""
                UPDATE trigger_subscriptions
                SET enabled_since = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE owner_principal_id = ?
                """, fixture.principalId());
        publish(fixture);
        assertEquals(1, fanout.fanOutOnce());
        principal.setHooks(null);
        projection.reconcile(fixture.principalId());

        assertEquals(1, adviceSubscriptions(fixture.principalId()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM trigger_subscriptions
                WHERE owner_principal_id = ? AND enabled = FALSE
                """, Integer.class, fixture.principalId()));
        assertEquals("cancelled", jdbc.queryForObject("""
                SELECT status
                FROM trigger_deliveries
                WHERE subscription_id = (
                    SELECT id FROM trigger_subscriptions WHERE owner_principal_id = ?
                )
                """, String.class, fixture.principalId()));
    }

    @Test
    void aDisabledAdviceSubscriptionProducesNoDeliveryAndRunsNoAdvisor() throws Exception {
        Fixture fixture = fixture();
        subscribe(fixture, "context-guard");
        UUID subscriptionId = jdbc.queryForObject("""
                SELECT id FROM trigger_subscriptions
                WHERE owner_principal_id = ? AND event_type = 'approval.requested'
                """, UUID.class, fixture.principalId());
        jdbc.update("""
                UPDATE trigger_subscriptions
                SET enabled = FALSE, enabled_since = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE id = ?
                """, subscriptionId);
        publish(fixture);

        assertEquals(1, fanout.fanOutOnce(), "the event itself is still durable");
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_deliveries
                WHERE subscription_id = ?
                """, Integer.class, subscriptionId),
                "a disabled subscription must not produce an advice delivery");
        int[] evaluations = {0};
        TriggerAdviceService service = service(List.of(new CountingAdvisor(
                "context-guard", evaluations)), 500L);
        assertEquals(0, service.runOnce(), "there is no delivery to lease");
        assertEquals(0, evaluations[0], "the advisor must not be invoked for a disabled subscription");
    }

    @Test
    void migrationRewritesTheSeededGuardTemplateWire() {
        // V271 removes the retired entry from the surviving instance document. A database that
        // migrated only through V267 has no instance template document at all (absence and removal
        // are both "the retired template is not projected").
        List<String> templates = jdbc.queryForList("""
                SELECT config_value
                FROM config
                WHERE layer = 'instance'
                  AND domain = 'agent-config'
                  AND config_key = 'templates'
                """, String.class);
        for (String document : templates) {
            assertFalse(document.contains("00000000-0000-4000-8000-0000000000a2"), document);
            assertFalse(document.contains("\"approval.ask\""), document);
        }
    }

    private static TriggerAdviceService service(List<HookAdvisor> advisors, long timeoutMillis) {
        DataSourceTransactionManager manager = new DataSourceTransactionManager(
                new DriverManagerDataSource(database.jdbcUrl(), database.username(),
                        database.password()));
        return new TriggerAdviceService(jdbc, deliveries,
                new ChatTriggerAdviceAdapter(jdbc, new AdviceMergeService(MAPPER),
                        new HookAdvisorRegistry(advisors)),
                manager, timeoutMillis, 20);
    }

    private static void subscribe(Fixture fixture, String kind) {
        ObjectNode actionSpec = MAPPER.createObjectNode().put("advisorKind", kind);
        deliveries.insertSubscription(new TriggerRecords.Subscription(
                UUID.randomUUID(), fixture.workspaceId(), "agent", fixture.principalId(),
                TriggerTypes.EventType.APPROVAL_REQUESTED, MAPPER.createObjectNode(),
                TriggerTypes.HandlerKind.ADVICE, TriggerTypes.ActionKind.ADVISE,
                actionSpec, true, Instant.now().minusSeconds(1), 0,
                "agent", fixture.principalId()));
    }

    private static void publish(Fixture fixture) {
        transaction.executeWithoutResult(status -> publisher.publish(event(fixture,
                fixture.requestId(), fixture.workspaceId())));
    }

    private static TriggerRecords.EventDraft event(Fixture fixture, UUID requestId,
                                                   UUID workspaceId) {
        ObjectNode payload = MAPPER.createObjectNode()
                .put("requestId", requestId.toString())
                .put("runId", fixture.runId().toString())
                .put("sessionId", fixture.sessionId().toString())
                .put("tool", "write_file")
                .put("actionClass", "write")
                .put("expiresAt", Instant.now().plusSeconds(300).toString());
        return new TriggerRecords.EventDraft(
                "approval.requested:" + requestId,
                TriggerTypes.EventType.APPROVAL_REQUESTED, workspaceId,
                TriggerTypes.SourceKind.APPROVAL, requestId.toString(),
                TriggerTypes.ActorKind.AGENT, fixture.principalId().toString(),
                "approval", requestId.toString(), null, TriggerTypes.Visibility.SESSION,
                Instant.now(), payload, fixture.runId().toString(), null, null, 0);
    }

    private static Fixture fixture() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                userId, "advice-" + userId + "@example.test", "advice-" + shortId(userId));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "advice-" + workspaceId);
        jdbc.update("""
                INSERT INTO agent_principals (
                    id, name, created_by_user_id, agent_owner_user_id, hooks
                )
                VALUES (?, ?, ?, ?, '{"advisors":[{"kind":"guard","on":["approval.requested"]}]}'::jsonb)
                """, principalId, "guard-" + shortId(principalId), userId, userId);
        jdbc.update("""
                INSERT INTO workspace_agents (
                    principal_id, workspace_id, permissions_snapshot, cap_source
                ) VALUES (?, ?, '[]'::jsonb, 'explicit')
                """, principalId, workspaceId);
        jdbc.update("""
                INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)
                VALUES (?, ?, ?, 'advice session', '{}'::jsonb)
                """, sessionId, workspaceId, userId);
        jdbc.update("""
                INSERT INTO session_participants (
                    id, session_id, principal_kind, principal_id, role, order_index,
                    wake_policy, respond_policy
                ) VALUES (?, ?, 'AGENT', ?, 'MEMBER', 10, 'ALL_MESSAGES', 'ALWAYS')
                """, UUID.randomUUID(), sessionId, principalId);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)",
                branchId, sessionId);
        jdbc.update("""
                INSERT INTO chat_runs (
                    id, session_id, user_id, workspace_id, idempotency_key, request_hash,
                    status, origin, branch_id
                ) VALUES (?, ?, ?, ?, ?, 'deadbeef', 'succeeded', 'user_submission', ?)
                """, runId, sessionId, userId, workspaceId, "advice-" + runId, branchId);
        Fixture fixture = new Fixture(userId, workspaceId, principalId, sessionId,
                branchId, runId, requestId);
        insertApproval(fixture, requestId);
        return fixture;
    }

    private static void insertApproval(Fixture fixture, UUID requestId) {
        jdbc.update("""
                INSERT INTO approval_requests (
                    request_id, run_id, session_id, user_id, workspace_id, tool, action,
                    details, state, expires_at, policy_summary
                ) VALUES (?, ?, ?, ?, ?, 'write_file', 'write', '{}', 'pending', ?, ?)
                """, requestId, fixture.runId(), fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), java.sql.Timestamp.from(
                        Instant.now().plusSeconds(300)),
                "{\"effect\":\"ask\",\"actionClass\":\"write\"}");
    }

    private static String summary(Fixture fixture) {
        return jdbc.queryForObject(
                "SELECT policy_summary FROM approval_requests WHERE request_id = ?",
                String.class, fixture.requestId());
    }

    private static TriggerRecords.DeliveryView delivery(Fixture fixture) {
        return jdbc.queryForObject("""
                        SELECT d.id, d.event_id, d.subscription_id, d.action_kind, d.status,
                               d.attempts, d.next_attempt_at, d.last_error, d.dead_letter_at,
                               d.lease_owner, d.lease_expires_at, d.result_ref
                        FROM trigger_deliveries d
                        JOIN trigger_events e ON e.id = d.event_id
                        WHERE e.workspace_id = ?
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
                        rs.getString("result_ref")), fixture.workspaceId());
    }

    private static int count(String table, UUID workspaceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                + " WHERE workspace_id = ?", Integer.class, workspaceId);
    }

    private static int adviceSubscriptions(UUID principalId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM trigger_subscriptions
                WHERE owner_principal_id = ?
                  AND event_type = 'approval.requested'
                  AND handler_kind = 'advice'
                  AND action_kind = 'advise'
                """, Integer.class, principalId);
    }

    private static String shortId(UUID value) {
        return value.toString().substring(0, 8);
    }

    private record Fixture(UUID userId, UUID workspaceId, UUID principalId, UUID sessionId,
                           UUID branchId, UUID runId, UUID requestId) {
    }

    private record FixedAdvisor(String kind, HookVerdict verdict) implements HookAdvisor {
        @Override
        public HookVerdict advise(HookInvocation invocation) {
            return verdict;
        }
    }

    private record CountingAdvisor(String kind, int[] calls) implements HookAdvisor {
        @Override
        public HookVerdict advise(HookInvocation invocation) {
            calls[0]++;
            return HookVerdict.allow("should never run");
        }
    }

    private static final class SlowAdvisor implements HookAdvisor {
        @Override
        public String kind() {
            return "context-guard";
        }

        @Override
        public HookVerdict advise(HookInvocation invocation) {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return HookVerdict.ask("interrupted");
            }
            return HookVerdict.allow("late");
        }
    }

    private static final class FailingAdvisor implements HookAdvisor {
        @Override
        public String kind() {
            return "context-guard";
        }

        @Override
        public HookVerdict advise(HookInvocation invocation) {
            throw new IllegalStateException("advisor boom");
        }
    }
}
