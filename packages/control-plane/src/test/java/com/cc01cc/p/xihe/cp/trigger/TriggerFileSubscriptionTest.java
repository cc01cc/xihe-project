package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceEventIngressService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * task-1714: explicit file subscriptions share the task-1708 table and delivery path, but accept
 * only a non-empty path/change scope and the three file-safe actions.
 */
class TriggerFileSubscriptionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static TriggerEventStore eventStore;
    private static TriggerDeliveryStore deliveryStore;
    private static HumanNotificationStore notificationStore;
    private static TriggerFileSubscriptionService subscriptions;
    private static TriggerFanoutService fanout;
    private static TriggerDeliveryWorker worker;
    private static RuntimeWorkspaceEventIngressService ingress;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("trigger1714sub");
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
        AuditLogger audit = mock(AuditLogger.class);
        subscriptions = new TriggerFileSubscriptionService(
                deliveryStore, eventStore, audit, authorityStub(), jdbc);
        TriggerActionRegistry actions = new TriggerActionRegistry(
                new TriggerNotifyHumanAction(notificationStore,
                        new TriggerRecipientResolver(notificationStore)));
        TriggerDeliveryActionService actionService = new TriggerDeliveryActionService(
                deliveryStore, actions, hint -> {
                }, audit);
        worker = new TriggerDeliveryWorker(deliveryStore, actionService, 30_000L, 20,
                "file-subscription-test");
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
    void fileSubscriptionRequiresNonEmptyPathAndChangeScope() {
        Fixture fixture = fixture();
        ObjectNode onlyChange = JSON.createObjectNode();
        onlyChange.putArray("changeTypes").add("modified");
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, onlyChange, notifySpec()));

        ObjectNode emptyPrefixes = JSON.createObjectNode();
        emptyPrefixes.putArray("pathPrefixes");
        emptyPrefixes.putArray("changeTypes").add("modified");
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, emptyPrefixes, notifySpec()));

        ObjectNode onlyPrefix = JSON.createObjectNode();
        onlyPrefix.putArray("pathPrefixes").add("src/");
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, onlyPrefix, notifySpec()));

        ObjectNode emptyTypes = JSON.createObjectNode();
        emptyTypes.putArray("pathPrefixes").add("src/");
        emptyTypes.putArray("changeTypes");
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, emptyTypes, notifySpec()));

        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("src/", "renamed"), notifySpec()));
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("../secret", "modified"), notifySpec()));
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("/etc", "modified"), notifySpec()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_subscriptions", Integer.class));
    }

    @Test
    void fileSubscriptionOnlyAllowsTheThreeActionsAndTheFileEvent() {
        Fixture fixture = fixture();
        assertThrows(IllegalArgumentException.class,
                () -> subscriptions.create(fixture.workspaceId(), "user", fixture.userId(),
                        TriggerTypes.EventType.WORKSPACE_FILE_CHANGED,
                        fileFilter("src/", "modified"), TriggerTypes.HandlerKind.AUTOMATION,
                        TriggerTypes.ActionKind.WAKE_AGENT,
                        objectNode("participantId", UUID.randomUUID().toString()), "user",
                        fixture.userId()));
        assertThrows(IllegalArgumentException.class,
                () -> subscriptions.create(fixture.workspaceId(), "user", fixture.userId(),
                        TriggerTypes.EventType.WORKSPACE_FILE_CHANGED,
                        fileFilter("src/", "modified"), TriggerTypes.HandlerKind.AUTOMATION,
                        TriggerTypes.ActionKind.ADVISE, JSON.createObjectNode(), "user",
                        fixture.userId()));
        assertThrows(IllegalArgumentException.class,
                () -> TriggerFileSubscriptionService.validateFileSubscription(
                        TriggerTypes.EventType.CHAT_RUN_TERMINAL, fileFilter("src/", "modified"),
                        TriggerTypes.ActionKind.NOTIFY_HUMAN, notifySpec()));

        createFile(fixture, fileFilter("src/", "modified"), notifySpec());
        createFile(fixture, fileFilter("src/", "modified"),
                TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", UUID.randomUUID().toString(), "prompt", "prepare"));
        createFile(fixture, fileFilter("src/", "modified"),
                TriggerTypes.ActionKind.START_WORKSPACE_JOB, objectNode("command", "node"));
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_subscriptions", Integer.class));
    }

    @Test
    void explicitActionPayloadsAreRequired() {
        Fixture fixture = fixture();
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("src/", "modified"),
                        TriggerTypes.ActionKind.START_AGENT_RUN,
                        objectNode("prompt", "prepare")));
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("src/", "modified"),
                        TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                        objectNode("scope", "workspace")));
        assertThrows(IllegalArgumentException.class,
                () -> createFile(fixture, fileFilter("src/", "modified"),
                        TriggerTypes.ActionKind.NOTIFY_HUMAN,
                        objectNode("selector", "everyone", "title", "File changed")));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_subscriptions", Integer.class));
    }

    @Test
    void fileSubscriptionCannotBeRepurposedToAnotherEvent() {
        Fixture fixture = fixture();
        TriggerRecords.Subscription subscription =
                createFile(fixture, fileFilter("src/", "modified"), notifySpec());
        assertThrows(IllegalArgumentException.class,
                () -> subscriptions.updateForCaller(fixture.workspaceId(), subscription.id(),
                        fixture.userId(), null, null,
                        TriggerTypes.EventType.CHAT_RUN_TERMINAL, null,
                        TriggerTypes.ActionKind.NOTIFY_HUMAN, notifySpec(), null, 0));
    }

    @Test
    void pathAndChangeTypeFilterGatesFanout() {
        Fixture fixture = fixture();
        createFile(fixture, fileFilter("src/", "modified"), notifySpec());
        UUID matching = publish(fixture, UUID.randomUUID().toString(), "src/main.ts",
                "modified");
        publish(fixture, UUID.randomUUID().toString(), "docs/readme.md", "modified");
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "created");

        assertEquals(3, fanout.fanOutOnce());
        List<TriggerRecords.DeliveryView> deliveries =
                deliveryStore.recentDeliveries(fixture.workspaceId(), 10);
        assertEquals(1, deliveries.size());
        assertEquals(matching, deliveries.getFirst().eventId());
    }

    @Test
    void noSubscriptionMeansNoDelivery() {
        Fixture fixture = fixture();
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        fanout.fanOutOnce();
        assertEquals(0, deliveryStore.recentDeliveries(fixture.workspaceId(), 10).size());
    }

    @Test
    void disablingTheSubscriptionCancelsPendingFileDelivery() {
        Fixture fixture = fixture();
        TriggerRecords.Subscription subscription =
                createFile(fixture, fileFilter("src/", "modified"), notifySpec());
        publish(fixture, UUID.randomUUID().toString(), "src/main.ts", "modified");
        fanout.fanOutOnce();
        assertEquals(TriggerTypes.DeliveryStatus.PENDING,
                deliveryStore.recentDeliveries(fixture.workspaceId(), 10)
                        .getFirst().status());

        subscriptions.disableForCaller(fixture.workspaceId(), subscription.id(),
                fixture.userId(), 0);

        TriggerRecords.DeliveryView delivery =
                deliveryStore.recentDeliveries(fixture.workspaceId(), 10).getFirst();
        assertEquals(TriggerTypes.DeliveryStatus.CANCELLED, delivery.status());
        assertEquals("subscription_disabled", delivery.lastError());
    }

    @Test
    void duplicateSourceEventIdIsOneFactAndOneDelivery() {
        Fixture fixture = fixture();
        createFile(fixture, fileFilter("src/", "modified"), notifySpec());
        String sourceEventId = UUID.randomUUID().toString();
        UUID first = publish(fixture, sourceEventId, "src/main.ts", "modified");
        UUID second = publish(fixture, sourceEventId, "src/main.ts", "modified");
        assertEquals(first, second);

        fanout.fanOutOnce();
        assertEquals(1, worker.runOnce());
        assertEquals(1, notificationStore.recent(fixture.workspaceId(), 10).size());
        assertEquals(0, worker.runOnce());
        assertEquals(1, eventStore.recent(fixture.workspaceId(), 10).size());
        assertEquals(1, deliveryStore.recentDeliveries(fixture.workspaceId(), 10).size());
    }

    private static TriggerRecords.Subscription createFile(Fixture fixture, ObjectNode filter,
                                                          ObjectNode actionSpec) {
        return createFile(fixture, filter, TriggerTypes.ActionKind.NOTIFY_HUMAN, actionSpec);
    }

    private static TriggerRecords.Subscription createFile(
            Fixture fixture,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec) {
        TriggerRecords.Subscription row = subscriptions.create(fixture.workspaceId(), "user",
                fixture.userId(), TriggerTypes.EventType.WORKSPACE_FILE_CHANGED, filter,
                TriggerTypes.HandlerKind.AUTOMATION, actionKind, actionSpec, "user",
                fixture.userId());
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

    private static ObjectNode fileFilter(String prefix, String... changeTypes) {
        ObjectNode filter = JSON.createObjectNode();
        filter.putArray("pathPrefixes").add(prefix);
        var types = filter.putArray("changeTypes");
        for (String changeType : changeTypes) {
            types.add(changeType);
        }
        return filter;
    }

    private static ObjectNode notifySpec() {
        return objectNode("selector", "self", "title", "File changed");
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
                userId, "file-" + userId + "@example.test", "x",
                "u-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "file-subscription-" + workspaceId);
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
