package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Directed PostgreSQL lane for the P0 trigger foundation. The H2 lane cannot prove the JSONB,
 * SKIP LOCKED, or partial-index clauses that make this foundation safe.
 */
class TriggerFoundationIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static TriggerEventStore eventStore;
    private static TriggerDeliveryStore deliveryStore;
    private static HumanNotificationStore notificationStore;
    private static TriggerRecipientResolver resolver;
    private static TriggerNotifyHumanAction notifyAction;
    private static TriggerActionRegistry actionRegistry;
    private static TriggerSubscriptionService subscriptions;
    private static TriggerAdminService admin;
    private static AuditLogger audit;
    private static TriggerNotificationHintPort hints;
    private static TriggerDeliveryActionService actionService;
    private static TriggerFanoutService fanout;
    private static TriggerDeliveryWorker worker;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("trigger1704");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(database.jdbcUrl(),
                database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(transactionManager);
        eventStore = new TriggerEventStore(jdbc);
        deliveryStore = new TriggerDeliveryStore(jdbc);
        notificationStore = new HumanNotificationStore(jdbc);
        resolver = new TriggerRecipientResolver(notificationStore);
        notifyAction = new TriggerNotifyHumanAction(notificationStore, resolver);
        actionRegistry = new TriggerActionRegistry(notifyAction);
        audit = Mockito.mock(AuditLogger.class);
        subscriptions = new TriggerSubscriptionService(deliveryStore, eventStore, audit);
        admin = new TriggerAdminService(eventStore, deliveryStore, notificationStore);
        hints = hint -> {
        };
        actionService = new TriggerDeliveryActionService(deliveryStore, actionRegistry, hints, audit);
        fanout = new TriggerFanoutService(eventStore, deliveryStore, transactionManager, 100);
        worker = new TriggerDeliveryWorker(deliveryStore, actionService, 30_000L, 20,
                "test-worker");
    }

    @BeforeEach
    void cleanTriggerRows() {
        jdbc.execute("TRUNCATE human_notifications, trigger_deliveries, "
                + "trigger_subscriptions, trigger_events CASCADE");
    }

    @Test
    void manualEventAndSubscriptionProduceExactlyOneDurableNotification() {
        Fixture fixture = fixture();
        TriggerRecords.Subscription subscription = createSubscription(fixture,
                objectNode("selector", "self", "title", "Task completed"));
        UUID eventId = publishTaskEvent(fixture, "task-1");

        assertEquals(1, fanout.fanOutOnce());
        assertEquals(1, worker.runOnce());

        TriggerRecords.DeliveryView delivery = admin.deliveries(fixture.workspaceId(), 10).getFirst();
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, delivery.status());
        assertEquals(1, delivery.attempts());
        assertEquals("notification:" + delivery.id(), delivery.resultRef());
        List<TriggerRecords.HumanNotificationView> notifications =
                admin.humanNotifications(fixture.workspaceId(), 10);
        assertEquals(1, notifications.size());
        assertEquals(fixture.userId(), notifications.getFirst().recipientUserId());
        assertEquals(eventId, delivery.eventId());
        assertEquals(subscription.id(), delivery.subscriptionId());
    }

    @Test
    void duplicateEventKeyIsOneFactAndCannotCreateSecondDelivery() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode("selector", "self", "title", "Task completed"));
        TriggerRecords.EventDraft draft = taskEvent(fixture, "task-duplicate");
        UUID first = transaction.execute(status -> new TriggerEventPublisher(eventStore).publish(draft));
        UUID second = transaction.execute(status -> new TriggerEventPublisher(eventStore).publish(draft));

        assertNotNull(first);
        assertEquals(first, second);
        fanout.fanOutOnce();
        worker.runOnce();
        assertEquals(1, admin.events(fixture.workspaceId(), 10).size());
        assertEquals(1, admin.deliveries(fixture.workspaceId(), 10).size());
        assertEquals(1, admin.humanNotifications(fixture.workspaceId(), 10).size());
    }

    @Test
    void eventInsertRollsBackWithTheCallerTransaction() {
        Fixture fixture = fixture();
        TriggerRecords.EventDraft draft = taskEvent(fixture, "task-rollback");
        transaction.executeWithoutResult(status -> {
            new TriggerEventPublisher(eventStore).publish(draft);
            status.setRollbackOnly();
        });

        assertEquals(0, admin.events(fixture.workspaceId(), 10).size());
    }

    @Test
    void excludeActorPreventsSelfTriggerAndDisableCancelsPendingDelivery() {
        Fixture fixture = fixture();
        ObjectNode exclude = JSON.createObjectNode().put("excludeActor", true);
        createSubscription(fixture, exclude, objectNode("selector", "self", "title", "Ignored"));
        publishTaskEvent(fixture, "task-excluded");
        fanout.fanOutOnce();
        assertTrue(admin.deliveries(fixture.workspaceId(), 10).isEmpty());

        TriggerRecords.Subscription active = createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Cancelled"));
        publishTaskEvent(fixture, "task-cancelled");
        fanout.fanOutOnce();
        assertEquals(1, admin.deliveries(fixture.workspaceId(), 10).size());
        subscriptions.setEnabled(active.id(), 0, false, fixture.userId());
        assertEquals(TriggerTypes.DeliveryStatus.CANCELLED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
    }

    @Test
    void leaseAllowsOnlyOneConcurrentConsumerForTheSameDelivery() throws Exception {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(), objectNode("selector", "self", "title", "Lease"));
        publishTaskEvent(fixture, "task-lease");
        fanout.fanOutOnce();
        UUID deliveryId = admin.deliveries(fixture.workspaceId(), 10).getFirst().id();
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT status = 'pending' AND next_attempt_at <= CURRENT_TIMESTAMP"
                        + " FROM trigger_deliveries WHERE id = ?",
                Boolean.class, deliveryId));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<TriggerRecords.DeliveryClaim>> first = pool.submit(() -> {
                start.await();
                return deliveryStore.claimDue("worker-a", 30_000L, 10);
            });
            Future<List<TriggerRecords.DeliveryClaim>> second = pool.submit(() -> {
                start.await();
                return deliveryStore.claimDue("worker-b", 30_000L, 10);
            });
            start.countDown();
            int claims = first.get().size() + second.get().size();
            assertEquals(1, claims);
            assertEquals(1, jdbc.queryForObject(
                    "SELECT attempts FROM trigger_deliveries WHERE id = ?", Integer.class,
                    deliveryId));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retryBacksOffAndTheEighthFailureDeadLetters() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(), objectNode("selector", "self", "title", "Retry"));
        UUID eventId = publishTaskEvent(fixture, "task-dead-letter");
        fanout.fanOutOnce();
        UUID deliveryId = admin.deliveries(fixture.workspaceId(), 10).getFirst().id();
        TriggerActionExecutor alwaysRetry = context ->
                TriggerActionExecutor.ActionOutcome.retryable("temporary", "try later");
        TriggerDeliveryActionService retryService = new TriggerDeliveryActionService(
                deliveryStore, alwaysRetry, hint -> {
        }, audit);
        TriggerDeliveryWorker retryWorker = new TriggerDeliveryWorker(
                deliveryStore, retryService, 30_000L, 20, "retry-worker");
        for (int attempt = 1; attempt <= 8; attempt++) {
            jdbc.update("UPDATE trigger_deliveries SET next_attempt_at = NOW() - INTERVAL '1 second'"
                    + " WHERE id = ?", deliveryId);
            assertEquals(1, retryWorker.runOnce());
        }
        TriggerRecords.DeliveryView delivery =
                admin.deliveries(fixture.workspaceId(), 10).getFirst();
        assertEquals(TriggerTypes.DeliveryStatus.DEAD_LETTER, delivery.status());
        assertEquals(8, delivery.attempts());
        assertNotNull(delivery.deadLetterAt());
        assertEquals(eventId, delivery.eventId());
    }

    @Test
    void missingRecipientEndsAsTargetGoneWithoutCreatingANotification() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "completedBy", "title", "Nobody"));
        TriggerRecords.EventDraft draft = taskEvent(fixture, "task-nobody",
                UUID.randomUUID().toString());
        transaction.execute(status -> new TriggerEventPublisher(eventStore).publish(draft));
        fanout.fanOutOnce();
        worker.runOnce();
        assertEquals(TriggerTypes.DeliveryStatus.CANCELLED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
        assertTrue(admin.humanNotifications(fixture.workspaceId(), 10).isEmpty());
    }

    @Test
    void losingOwnerPermissionDeadLettersBeforeRecipientResolution() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Forbidden"));
        publishTaskEvent(fixture, "task-forbidden");
        fanout.fanOutOnce();
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = ? AND scope_type = 'workspace' AND scope_id = ?",
                fixture.userId(), fixture.workspaceId());
        worker.runOnce();
        assertEquals(TriggerTypes.DeliveryStatus.DEAD_LETTER,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
        assertTrue(admin.humanNotifications(fixture.workspaceId(), 10).isEmpty());
    }

    @Test
    void adviceDeliveryIsNeverClaimedByTheAutomationWorker() {
        Fixture fixture = fixture();
        subscriptions.create(fixture.workspaceId(), "user", fixture.userId(),
                TriggerTypes.EventType.APPROVAL_REQUESTED, objectNode(),
                TriggerTypes.HandlerKind.ADVICE, TriggerTypes.ActionKind.ADVISE,
                JSON.createObjectNode(), "user", fixture.userId());
        UUID eventId = transaction.execute(
                status -> new TriggerEventPublisher(eventStore).publish(
                        approvalEvent(fixture, "approval-advice")));
        assertNotNull(eventId);

        assertEquals(1, fanout.fanOutOnce());
        assertEquals(0, worker.runOnce());
        assertEquals(TriggerTypes.DeliveryStatus.PENDING,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_deliveries WHERE handler_kind = 'advice'",
                Integer.class));
    }

    @Test
    void expiredLeaseCanBeReclaimedButTheStaleOwnerCannotSettle() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Lease reclaim"));
        publishTaskEvent(fixture, "task-lease-reclaim");
        fanout.fanOutOnce();

        TriggerRecords.DeliveryClaim stale =
                deliveryStore.claimDue("stale-worker", 30_000L, 10).getFirst();
        jdbc.update("UPDATE trigger_deliveries SET lease_expires_at ="
                + " CURRENT_TIMESTAMP - INTERVAL '1 millisecond' WHERE id = ?", stale.id());
        TriggerRecords.DeliveryClaim reclaimed =
                deliveryStore.claimDue("new-worker", 30_000L, 10).getFirst();

        assertEquals(stale.id(), reclaimed.id());
        assertEquals(2, reclaimed.attempts());
        assertEquals("new-worker", reclaimed.leaseOwner());
        assertThrows(IllegalStateException.class,
                () -> actionService.executeClaimed(stale));
        actionService.executeClaimed(reclaimed);
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
        assertEquals(1, admin.humanNotifications(fixture.workspaceId(), 10).size());
    }

    @Test
    void repeatingTheSameSettledClaimCannotCreateASecondNotification() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Single notification"));
        publishTaskEvent(fixture, "task-single-notification");
        fanout.fanOutOnce();
        TriggerRecords.DeliveryClaim claim =
                deliveryStore.claimDue("single-worker", 30_000L, 10).getFirst();

        actionService.executeClaimed(claim);
        assertThrows(IllegalStateException.class,
                () -> actionService.executeClaimed(claim));

        assertEquals(1, admin.humanNotifications(fixture.workspaceId(), 10).size());
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
    }

    @Test
    void notificationEffectAndHintSettleWithTheCallerTransaction() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Commit hint"));
        publishTaskEvent(fixture, "task-commit-hint");
        fanout.fanOutOnce();
        TriggerRecords.DeliveryClaim claim =
                deliveryStore.claimDue("commit-worker", 30_000L, 10).getFirst();
        List<TriggerRecords.NotificationHint> hints = new ArrayList<>();
        TriggerDeliveryActionService transactionalAction = new TriggerDeliveryActionService(
                deliveryStore, actionRegistry, hints::add, audit);

        transaction.executeWithoutResult(status -> {
            transactionalAction.executeClaimed(claim);
            assertTrue(hints.isEmpty(), "hint must wait for commit");
        });

        assertEquals(1, hints.size());
        assertEquals(1, admin.humanNotifications(fixture.workspaceId(), 10).size());
        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
    }

    @Test
    void rollingBackTheActionLeavesNoNotificationOrHint() {
        Fixture fixture = fixture();
        createSubscription(fixture, objectNode(),
                objectNode("selector", "self", "title", "Rollback hint"));
        publishTaskEvent(fixture, "task-rollback-hint");
        fanout.fanOutOnce();
        TriggerRecords.DeliveryClaim claim =
                deliveryStore.claimDue("rollback-worker", 30_000L, 10).getFirst();
        List<TriggerRecords.NotificationHint> hints = new ArrayList<>();
        TriggerDeliveryActionService transactionalAction = new TriggerDeliveryActionService(
                deliveryStore, actionRegistry, hints::add, audit);

        transaction.executeWithoutResult(status -> {
            transactionalAction.executeClaimed(claim);
            status.setRollbackOnly();
        });

        assertTrue(hints.isEmpty());
        assertTrue(admin.humanNotifications(fixture.workspaceId(), 10).isEmpty());
        assertEquals(TriggerTypes.DeliveryStatus.LEASED,
                admin.deliveries(fixture.workspaceId(), 10).getFirst().status());
    }

    @Test
    void closedVocabularyAndActionMatrixRejectUnknownOrInvalidWrites() {
        Fixture fixture = fixture();
        assertThrows(IllegalArgumentException.class,
                () -> TriggerTypes.EventType.fromWire("feature.local"));
        assertThrows(IllegalArgumentException.class,
                () -> TriggerTypes.ActionKind.fromWire("run_shell"));
        assertThrows(IllegalArgumentException.class, () ->
                TriggerValidation.requireValidSubscription(
                        fixture.workspaceId(), "user", fixture.userId(),
                        TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED,
                        objectNode("jsonPath", "$.payload"),
                        TriggerTypes.HandlerKind.AUTOMATION,
                        TriggerTypes.ActionKind.NOTIFY_HUMAN,
                        objectNode("selector", "self", "title", "Invalid filter"),
                        "user", fixture.userId()));
        assertThrows(IllegalArgumentException.class, () ->
                TriggerValidation.requireValidSubscription(
                        fixture.workspaceId(), "user", fixture.userId(),
                        TriggerTypes.EventType.APPROVAL_REQUESTED, objectNode(),
                        TriggerTypes.HandlerKind.AUTOMATION,
                        TriggerTypes.ActionKind.NOTIFY_HUMAN,
                        objectNode("selector", "self", "title", "Invalid matrix"),
                        "user", fixture.userId()));
    }

    @Test
    void eventFactColumnsCannotBeMutatedAfterInsert() {
        Fixture fixture = fixture();
        UUID eventId = publishTaskEvent(fixture, "task-immutable");
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE trigger_events SET payload = payload || '{\"tampered\":true}'::jsonb"
                        + " WHERE id = ?", eventId));
        assertEquals(1, admin.events(fixture.workspaceId(), 10).size());
    }

    private static Fixture fixture() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "trigger-" + userId + "@example.test", "x",
                "u-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "trigger-workspace-" + workspaceId);
        jdbc.update("""
                        INSERT INTO grant_preset_bindings (
                            id, role_id, subject_type, subject_id, scope_type, scope_id, is_seed
                        )
                        SELECT gen_random_uuid(), id, 'user', ?, 'workspace', ?, TRUE
                        FROM grant_presets WHERE name = 'WS_OWNER'
                        """, userId, workspaceId);
        return new Fixture(workspaceId, userId);
    }

    private static TriggerRecords.Subscription createSubscription(Fixture fixture,
                                                                  ObjectNode actionSpec) {
        return createSubscription(fixture, objectNode(), actionSpec);
    }

    private static TriggerRecords.Subscription createSubscription(Fixture fixture,
                                                                  ObjectNode filter,
                                                                  ObjectNode actionSpec) {
        return subscriptions.create(fixture.workspaceId(), "user", fixture.userId(),
                TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED, filter,
                TriggerTypes.HandlerKind.AUTOMATION, TriggerTypes.ActionKind.NOTIFY_HUMAN,
                actionSpec, "user", fixture.userId());
    }

    private static UUID publishTaskEvent(Fixture fixture, String key) {
        TriggerRecords.EventDraft draft = taskEvent(fixture, key);
        return transaction.execute(status -> new TriggerEventPublisher(eventStore).publish(draft));
    }

    private static TriggerRecords.EventDraft taskEvent(Fixture fixture, String key) {
        return taskEvent(fixture, key, fixture.userId().toString());
    }

    private static TriggerRecords.EventDraft taskEvent(Fixture fixture, String key,
                                                       String completedBy) {
        UUID taskId = UUID.randomUUID();
        ObjectNode payload = JSON.createObjectNode()
                .put("taskId", taskId.toString())
                .put("revision", 1)
                .put("completedAt", Instant.now().toString())
                .put("completedBy", completedBy)
                .put("ownerPrincipalId", fixture.userId().toString());
        payload.putArray("refs");
        return new TriggerRecords.EventDraft(
                key, TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED, fixture.workspaceId(),
                TriggerTypes.SourceKind.WORKSPACE_TASK, taskId.toString(),
                TriggerTypes.ActorKind.USER, fixture.userId().toString(), "workspace_task",
                taskId.toString(), 1L, TriggerTypes.Visibility.WORKSPACE, Instant.now(), payload,
                null, null, null, 0);
    }

    private static TriggerRecords.EventDraft approvalEvent(Fixture fixture, String key) {
        UUID requestId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        ObjectNode payload = JSON.createObjectNode()
                .put("requestId", requestId.toString())
                .put("runId", runId.toString())
                .put("sessionId", sessionId.toString())
                .put("tool", "execute_command")
                .put("actionClass", "action:exec")
                .put("expiresAt", Instant.now().plusSeconds(60).toString());
        return new TriggerRecords.EventDraft(
                key, TriggerTypes.EventType.APPROVAL_REQUESTED, fixture.workspaceId(),
                TriggerTypes.SourceKind.APPROVAL, requestId.toString(),
                TriggerTypes.ActorKind.USER, fixture.userId().toString(), "approval",
                requestId.toString(), 1L, TriggerTypes.Visibility.SESSION, Instant.now(), payload,
                null, null, null, 0);
    }

    private static ObjectNode objectNode(String... keyValues) {
        ObjectNode node = JSON.createObjectNode();
        for (int index = 0; index < keyValues.length; index += 2) {
            node.put(keyValues[index], keyValues[index + 1]);
        }
        return node;
    }

    private record Fixture(UUID workspaceId, UUID userId) {
    }
}
