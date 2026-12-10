package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.SessionWakeupService;
import com.cc01cc.p.xihe.cp.chat.ChatTriggerActionAdapter;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobStartService;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobTriggerActionAdapter;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceEventIngressService;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * task-1714: file deliveries recheck the owner at execution time and stop excess events for the
 * same subscription+path with an explicit {@code skipped_rate_limited} reading.
 */
class TriggerFileEventDeliveryTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID WORKSPACE =
            UUID.fromString("a1111111-1111-4111-8111-111111111111");
    private static final UUID OWNER =
            UUID.fromString("b1111111-1111-4111-8111-111111111111");
    private static final UUID SESSION =
            UUID.fromString("c1111111-1111-4111-8111-111111111111");
    private static final UUID PRINCIPAL =
            UUID.fromString("d1111111-1111-4111-8111-111111111111");

    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static TriggerEventStore eventStore;
    private static TriggerDeliveryStore deliveryStore;
    private static HumanNotificationStore notificationStore;
    private static TriggerFileSubscriptionService subscriptions;
    private static TriggerFanoutService fanout;
    private static RuntimeWorkspaceEventIngressService ingress;
    private static AuditLogger audit;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("trigger1714delivery");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager transactionManager =
                new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(transactionManager);
        eventStore = new TriggerEventStore(jdbc);
        deliveryStore = new TriggerDeliveryStore(jdbc);
        notificationStore = new HumanNotificationStore(jdbc);
        audit = mock(AuditLogger.class);
        subscriptions = new TriggerFileSubscriptionService(
                deliveryStore, eventStore, audit, authorityStub(), jdbc);
        fanout = new TriggerFanoutService(eventStore, deliveryStore, transactionManager, 100);
        ingress = new RuntimeWorkspaceEventIngressService(
                new TriggerEventPublisher(eventStore));
    }

    private static TriggerSubscriptionAuthorityPort authorityStub() {
        return new TriggerSubscriptionAuthorityPort() {
            @Override
            public void requireWorkspace(UUID workspaceId, UUID callerId) {
            }

            @Override
            public boolean canSelfManage(UUID callerId, UUID workspaceId) {
                return true;
            }

            @Override
            public boolean canManage(UUID callerId, UUID workspaceId) {
                return true;
            }

            @Override
            public boolean activeAgent(UUID workspaceId, UUID ownerId) {
                return true;
            }
        };
    }

    @BeforeEach
    void cleanTriggerRows() {
        jdbc.execute("TRUNCATE human_notifications, trigger_deliveries, "
                + "trigger_subscriptions, trigger_events CASCADE");
    }

    @Test
    void ownerWhoLostWorkspaceMembershipIsDeadLettered() {
        Fixture fixture = fixture();
        createFile(fixture);
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        fanout.fanOutOnce();
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                        + " AND subject_id = ? AND scope_type = 'workspace' AND scope_id = ?",
                fixture.userId(), fixture.workspaceId());

        worker(actions()).runOnce();

        TriggerRecords.DeliveryView delivery =
                deliveryStore.recentDeliveries(fixture.workspaceId(), 10).getFirst();
        assertEquals(TriggerTypes.DeliveryStatus.DEAD_LETTER, delivery.status());
        assertTrue(notificationStore.recent(fixture.workspaceId(), 10).isEmpty());
    }

    @Test
    void rateLimitSkipsOnlyExcessEventsForTheSamePath() {
        Fixture fixture = fixture();
        createFile(fixture);
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        publish(fixture, UUID.randomUUID().toString(), "src/other.ts", "modified");
        fanout.fanOutOnce();

        TriggerFileRateLimiter limiter =
                new TriggerFileRateLimiter(2, 60_000L, System::currentTimeMillis);
        TriggerFileRateLimiter.FileDeliveryGate gate =
                new TriggerFileRateLimiter.FileDeliveryGate(deliveryStore, actions(),
                        hint -> {
                        }, audit, limiter);
        TriggerDeliveryWorker worker = new TriggerDeliveryWorker(
                deliveryStore, gate, 30_000L, 20, "file-rate-test");
        assertEquals(4, worker.runOnce());

        List<TriggerRecords.DeliveryView> deliveries =
                deliveryStore.recentDeliveries(fixture.workspaceId(), 10);
        assertEquals(4, deliveries.size());
        long succeeded = deliveries.stream()
                .filter(row -> row.status() == TriggerTypes.DeliveryStatus.SUCCEEDED)
                .count();
        long cancelled = deliveries.stream()
                .filter(row -> row.status() == TriggerTypes.DeliveryStatus.CANCELLED)
                .count();
        assertEquals(3, succeeded);
        assertEquals(1, cancelled);
        TriggerRecords.DeliveryView skipped = deliveries.stream()
                .filter(row -> row.status() == TriggerTypes.DeliveryStatus.CANCELLED)
                .findFirst()
                .orElseThrow();
        assertEquals("skipped_rate_limited", skipped.lastError());
        assertEquals(3, notificationStore.recent(fixture.workspaceId(), 10).size());
        assertEquals(1, limiter.rejectedCount());
    }

    @Test
    void startAgentRunRechecksCurrentSpawnPermission() {
        SessionWakeupService wakeup = mock(SessionWakeupService.class);
        SessionReadService sessionReads = mock(SessionReadService.class);
        SessionReadAccess sessionAccess = mock(SessionReadAccess.class);
        GrantAuthorizationService grants = mock(GrantAuthorizationService.class);
        TriggerRecipientResolver recipients = mock(TriggerRecipientResolver.class);
        ChatRunRepository chatRuns = mock(ChatRunRepository.class);
        when(recipients.ownerCanRead(any())).thenReturn(true);
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(false);
        ChatTriggerActionAdapter agentActions = new ChatTriggerActionAdapter(wakeup,
                mock(WakeDispatchService.class), mock(SessionParticipantRepository.class),
                sessionReads, sessionAccess, grants, chatRuns);
        TriggerStartAgentRunAction action = new TriggerStartAgentRunAction(agentActions, recipients);

        TriggerActionExecutor.ActionOutcome outcome = action.execute(context(
                TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", SESSION.toString(), "prompt", "summarize")));

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("forbidden", outcome.failureCode());
        verifyNoInteractions(wakeup);
    }

    @Test
    void startWorkspaceJobRechecksCurrentExecPermission() {
        WorkspaceJobStartService jobs = mock(WorkspaceJobStartService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        WorkspaceBackendPolicy backendPolicy = mock(WorkspaceBackendPolicy.class);
        GrantAuthorizationService grants = mock(GrantAuthorizationService.class);
        TriggerRecipientResolver recipients = mock(TriggerRecipientResolver.class);
        when(recipients.ownerCanRead(any())).thenReturn(true);
        when(workspaces.requireAccessibleWorkspace(WORKSPACE.toString(), OWNER.toString()))
                .thenReturn(new Workspace());
        when(grants.allowsUserOnly(any())).thenReturn(false);
        WorkspaceJobTriggerActionAdapter jobActions =
                new WorkspaceJobTriggerActionAdapter(jobs, workspaces, backendPolicy, grants);
        TriggerStartWorkspaceJobAction action =
                new TriggerStartWorkspaceJobAction(jobActions, recipients);

        TriggerActionExecutor.ActionOutcome outcome = action.execute(context(
                TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                objectNode("command", "node")));

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("forbidden", outcome.failureCode());
        verifyNoInteractions(jobs);
    }

    @Test
    void rateLimiterWindowResetsAfterTheWindow() {
        long[] now = {0L};
        TriggerFileRateLimiter limiter =
                new TriggerFileRateLimiter(1, 1_000L, () -> now[0]);
        UUID subscriptionId = UUID.randomUUID();
        assertTrue(limiter.tryAcquire(subscriptionId, "src/main.ts"));
        assertFalse(limiter.tryAcquire(subscriptionId, "src/main.ts"));
        assertEquals(1, limiter.rejectedCount());
        now[0] = 1_000L;
        assertTrue(limiter.tryAcquire(subscriptionId, "src/main.ts"));
        assertEquals(1, limiter.maxEvents());
        assertEquals(1_000L, limiter.windowMillis());
    }

    private static TriggerDeliveryWorker worker(TriggerActionRegistry actions) {
        return new TriggerDeliveryWorker(deliveryStore,
                new TriggerDeliveryActionService(deliveryStore, actions, hint -> {
                }, audit), 30_000L, 20, "file-delivery-test");
    }

    private static TriggerActionRegistry actions() {
        return new TriggerActionRegistry(new TriggerNotifyHumanAction(notificationStore,
                new TriggerRecipientResolver(notificationStore)));
    }

    private static TriggerRecords.Subscription createFile(Fixture fixture) {
        TriggerRecords.Subscription row = subscriptions.create(fixture.workspaceId(), "user",
                fixture.userId(), TriggerTypes.EventType.WORKSPACE_FILE_CHANGED,
                fileFilter(), TriggerTypes.HandlerKind.AUTOMATION,
                TriggerTypes.ActionKind.NOTIFY_HUMAN, notifySpec(), "user", fixture.userId());
        jdbc.update("UPDATE trigger_subscriptions SET enabled_since = "
                + "NOW() - INTERVAL '1 second' WHERE id = ?", row.id());
        return row;
    }

    private static UUID publish(Fixture fixture, String sourceEventId, String path,
                                String changeType) {
        return transaction.execute(status -> ingress.registerFileChanged(
                fixture.workspaceId().toString(),
                new RuntimeWorkspaceEventIngressService.FileEvent(
                        sourceEventId, "root", path, changeType)));
    }

    private static ObjectNode fileFilter() {
        ObjectNode filter = JSON.createObjectNode();
        filter.putArray("pathPrefixes").add("src/");
        filter.putArray("changeTypes").add("modified");
        return filter;
    }

    private static ObjectNode notifySpec() {
        return objectNode("selector", "self", "title", "File changed");
    }

    private static TriggerRecords.DeliveryContext context(
            TriggerTypes.ActionKind actionKind, ObjectNode actionSpec) {
        UUID deliveryId = UUID.randomUUID();
        TriggerRecords.DeliveryClaim claim = new TriggerRecords.DeliveryClaim(
                deliveryId, UUID.randomUUID(), UUID.randomUUID(), 1, "worker");
        ObjectNode payload = JSON.createObjectNode()
                .put("sourceEventId", UUID.randomUUID().toString())
                .put("rootId", "root")
                .put("path", "src/main.ts")
                .put("changeType", "modified");
        TriggerRecords.EventFact event = new TriggerRecords.EventFact(
                UUID.randomUUID(), "workspace.file.changed:" + UUID.randomUUID(),
                TriggerTypes.EventType.WORKSPACE_FILE_CHANGED, WORKSPACE,
                TriggerTypes.SourceKind.FILE, "source-1", TriggerTypes.ActorKind.SYSTEM,
                "runtime-file-watcher", "workspace_file", "source-1", null,
                TriggerTypes.Visibility.WORKSPACE, Instant.now(), Instant.now(), payload,
                null, null, null, 0);
        TriggerRecords.Subscription subscription = new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, "user", OWNER,
                TriggerTypes.EventType.WORKSPACE_FILE_CHANGED, JSON.createObjectNode(),
                TriggerTypes.HandlerKind.AUTOMATION, actionKind, actionSpec, true,
                Instant.now(), 0, "user", OWNER);
        return new TriggerRecords.DeliveryContext(claim, event, subscription,
                Instant.now().plusSeconds(30));
    }

    private static SessionReadService.SessionPathView session() {
        return new SessionReadService.SessionPathView(SESSION, OWNER.toString(),
                WORKSPACE.toString(), PRINCIPAL.toString(), null, null, null, "chat");
    }

    private static ObjectNode objectNode(String... keyValues) {
        ObjectNode node = JSON.createObjectNode();
        for (int index = 0; index < keyValues.length; index += 2) {
            node.put(keyValues[index], keyValues[index + 1]);
        }
        return node;
    }

    private static Fixture fixture() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "file-delivery-" + userId + "@example.test", "x",
                "u-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "file-delivery-" + workspaceId);
        jdbc.update("""
                        INSERT INTO grant_preset_bindings (
                            id, role_id, subject_type, subject_id, scope_type, scope_id, is_seed
                        )
                        SELECT gen_random_uuid(), id, 'user', ?, 'workspace', ?, TRUE
                        FROM grant_presets WHERE name = 'WS_OWNER'
                        """, userId, workspaceId);
        return new Fixture(workspaceId, userId);
    }

    private record Fixture(UUID workspaceId, UUID userId) {
    }
}
