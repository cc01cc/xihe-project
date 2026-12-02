package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.webhook.WebhookCrypto;
import com.cc01cc.p.xihe.cp.webhook.WebhookEndpointRepository;
import com.cc01cc.p.xihe.cp.webhook.WebhookEndpointService;
import com.cc01cc.p.xihe.cp.webhook.WebhookFanoutScope;
import com.cc01cc.p.xihe.cp.webhook.WebhookHmacVerifier;
import com.cc01cc.p.xihe.cp.webhook.WebhookIngressService;
import com.cc01cc.p.xihe.cp.webhook.WebhookRateLimiter;
import com.cc01cc.p.xihe.cp.webhook.WebhookReceiptRepository;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1715: the webhook lane on real PostgreSQL. The HTTP status matrix lives in the MockMvc
 * controller test; this class proves the durable side — one receipt/event pair, exact-subscription
 * fan-out, and no domain start on the request thread.
 */
class TriggerWebhookIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] KEY = new byte[32];
    private static final Instant BASE_INSTANT = Instant.parse("2026-12-01T00:00:00Z");
    private static final MutableClock CLOCK = new MutableClock();

    static {
        for (int index = 0; index < KEY.length; index++) {
            KEY[index] = (byte) (index + 1);
        }
    }

    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static TriggerEventStore eventStore;
    private static TriggerDeliveryStore deliveryStore;
    private static TriggerSubscriptionService subscriptions;
    private static WebhookEndpointService endpoints;
    private static WebhookIngressService ingress;
    private static WebhookCrypto crypto;
    private static TriggerFanoutService fanout;

    private static final class MutableClock extends Clock {

        private Instant instant = BASE_INSTANT;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        void set(Instant value) {
            instant = value;
        }
    }

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("trigger1715");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        eventStore = new TriggerEventStore(jdbc);
        deliveryStore = new TriggerDeliveryStore(jdbc);
        AuditLogger audit = mock(AuditLogger.class);
        subscriptions = new TriggerSubscriptionService(deliveryStore, eventStore, audit);
        RequesterAuthority authority = mock(RequesterAuthority.class);
        when(authority.holdsActionAtom(any(), anyString(), any())).thenReturn(true);
        crypto = new WebhookCrypto(new EnvelopeEncryptionService(java.util.Map.of("v1", KEY), "v1"));
        WebhookEndpointRepository endpointRows = new WebhookEndpointRepository(jdbc);
        WebhookReceiptRepository receiptRows = new WebhookReceiptRepository(jdbc);
        endpoints = new WebhookEndpointService(
                new TriggerAutomationAdapter(subscriptions, deliveryStore),
                endpointRows, crypto, authority, audit);
        TriggerEventPublisher publisher = new TriggerEventPublisher(eventStore);
        ingress = new WebhookIngressService(endpointRows, receiptRows, crypto,
                new WebhookHmacVerifier(),
                new WebhookRateLimiter(60, 60_000L, () -> CLOCK.instant().toEpochMilli()),
                publisher, JSON, CLOCK);
        fanout = new TriggerFanoutService(eventStore, deliveryStore, manager, 100,
                new WebhookFanoutScope(endpointRows));
    }

    @BeforeEach
    void clean() {
        CLOCK.set(BASE_INSTANT);
        jdbc.execute("TRUNCATE webhook_receipts, webhook_endpoints, human_notifications, "
                + "trigger_deliveries, trigger_subscriptions, trigger_events CASCADE");
    }

    @Test
    void endpointAndIngressWriteOneReceiptAndOneEventInTheCallerTransaction() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoints.create(
                fixture.workspaceId(), fixture.userId(),
                TriggerTypes.ActionKind.NOTIFY_HUMAN,
                objectNode("selector", "self", "title", "External alert"));
        String body = "{\"alert\":\"disk\"}";
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());
        String nonce = "n-1";
        String eventId = "evt-1";

        WebhookIngressService.IngressResult result = ingress.accept(
                created.endpoint().id(), timestamp, nonce, eventId,
                sign(created.secret(), timestamp, nonce, body), "application/json",
                body.getBytes(StandardCharsets.UTF_8));

        assertFalse(result.duplicate());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_deliveries", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM chat_runs", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workspace_jobs", Integer.class));

        String key = jdbc.queryForObject("SELECT event_key FROM trigger_events", String.class);
        assertEquals("webhook.received:" + created.endpoint().subscriptionId() + ":" + eventId, key);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_events WHERE actor_kind <> 'system'", Integer.class));
    }

    @Test
    void duplicateEventIdIsIdempotentEvenWithAFreshNonce() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String body = "{}";
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());
        String eventId = "evt-duplicate";

        UUID first = ingress.accept(created.endpoint().id(), timestamp, "nonce-a", eventId,
                sign(created.secret(), timestamp, "nonce-a", body), "application/json",
                body.getBytes(StandardCharsets.UTF_8)).eventId();
        WebhookIngressService.IngressResult second = ingress.accept(
                created.endpoint().id(), timestamp, "nonce-b", eventId,
                sign(created.secret(), timestamp, "nonce-b", body), "application/json",
                body.getBytes(StandardCharsets.UTF_8));

        assertEquals(first, second.eventId());
        assertTrue(second.duplicate());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void replayNonceIsRejectedBeforeTheEventWrite() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String body = "{}";
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());

        ingress.accept(created.endpoint().id(), timestamp, "same-nonce", "evt-1",
                sign(created.secret(), timestamp, "same-nonce", body), "application/json",
                body.getBytes(StandardCharsets.UTF_8));

        var replay = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(created.endpoint().id(), timestamp, "same-nonce", "evt-2",
                        sign(created.secret(), timestamp, "same-nonce", body), "application/json",
                        body.getBytes(StandardCharsets.UTF_8)));
        assertEquals(409, replay.getStatus().value());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
    }

    @Test
    void timestampOutsideTheWindowIsRejectedBeforeAnyWrite() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String body = "{}";
        String staleTimestamp = Long.toString(
                CLOCK.instant().minusSeconds(301).getEpochSecond());

        var stale = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(created.endpoint().id(), staleTimestamp, "n-stale", "evt-stale",
                        sign(created.secret(), staleTimestamp, "n-stale", body), "application/json",
                        body.getBytes(StandardCharsets.UTF_8)));
        assertEquals(401, stale.getStatus().value());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void badSignatureIsRejectedBeforeAnyWrite() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());
        String body = "{}";

        var rejected = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(created.endpoint().id(), timestamp, "n-bad", "evt-bad",
                        "00", "application/json", body.getBytes(StandardCharsets.UTF_8)));
        assertEquals(401, rejected.getStatus().value());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void workspaceBudgetIsSharedByEveryEndpointInThatWorkspace() throws Exception {
        Fixture first = fixture();
        WebhookEndpointService.CreatedEndpointView endpoint = endpoint(first);
        String body = "{}";
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());

        for (int index = 0; index < 60; index++) {
            ingress.accept(endpoint.endpoint().id(), timestamp, "n-" + index, "evt-" + index,
                    sign(endpoint.secret(), timestamp, "n-" + index, body), "application/json",
                    body.getBytes(StandardCharsets.UTF_8));
        }
        var limited = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(endpoint.endpoint().id(), timestamp, "n-over", "evt-over",
                        sign(endpoint.secret(), timestamp, "n-over", body), "application/json",
                        body.getBytes(StandardCharsets.UTF_8)));

        assertEquals(429, limited.getStatus().value());
        assertEquals(60, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(60, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void oversizedBodyIsRejectedBeforeTheFactsAreWritten() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());
        byte[] oversized = new byte[WebhookIngressService.MAX_BODY_BYTES + 1];

        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(created.endpoint().id(), timestamp, "n-big", "evt-big",
                        sign(created.secret(), timestamp, "n-big", ""), "application/json",
                        oversized));
        assertEquals(413, refused.getStatus().value());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void fanoutTargetsOnlyTheOwningSubscription() throws Exception {
        Fixture only = fixture();
        WebhookEndpointService.CreatedEndpointView a = endpoint(only);
        WebhookEndpointService.CreatedEndpointView b = endpoint(only);
        CLOCK.set(Instant.now());
        String body = "{}";
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());

        ingress.accept(a.endpoint().id(), timestamp, "a-1", "evt-a",
                sign(a.secret(), timestamp, "a-1", body), "application/json",
                body.getBytes(StandardCharsets.UTF_8));
        ingress.accept(b.endpoint().id(), timestamp, "b-1", "evt-b",
                sign(b.secret(), timestamp, "b-1", body), "application/json",
                body.getBytes(StandardCharsets.UTF_8));

        assertEquals(2, fanout.fanOutOnce());
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_deliveries d
                JOIN trigger_subscriptions s ON s.id = d.subscription_id
                WHERE s.event_type = 'webhook.received'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_subscriptions s
                WHERE s.event_type = 'webhook.received'
                  AND s.enabled_since > ?
                """, Integer.class, Timestamp.from(CLOCK.instant())),
                "enabled_since must not exceed the event time used by fan-out");
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT d.event_id) FROM trigger_deliveries d
                """, Integer.class));
        List<TriggerRecords.DeliveryView> deliveries = deliveryStore.recentDeliveries(
                only.workspaceId(), 10);
        assertEquals(2, deliveries.size(), "two subscriptions in one workspace, one delivery each");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_deliveries",
                Integer.class));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_deliveries d
                JOIN trigger_subscriptions s ON s.id = d.subscription_id
                WHERE s.workspace_id = ? AND s.event_type = 'webhook.received'
                """, Integer.class, only.workspaceId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_deliveries d
                JOIN trigger_events e ON e.id = d.event_id
                JOIN webhook_endpoints w ON w.subscription_id = d.subscription_id
                WHERE e.subject_id <> w.id::text
                """, Integer.class),
                "the delivery event must be the endpoint's own subject");
        assertEquals(a.endpoint().subscriptionId(), jdbc.queryForObject("""
                SELECT s.id FROM trigger_deliveries d
                JOIN trigger_subscriptions s ON s.id = d.subscription_id
                JOIN trigger_events e ON e.id = d.event_id
                WHERE e.type = 'webhook.received'
                  AND e.source_id = 'evt-a'
                """, UUID.class));
    }

    @Test
    void wakeAgentAndAdviseAreRefusedForWebhookSubscriptions() {
        Fixture fixture = fixture();
        assertThrows(IllegalArgumentException.class, () -> subscriptions.create(
                fixture.workspaceId(), "user", fixture.userId(),
                TriggerTypes.EventType.WEBHOOK_RECEIVED, JSON.createObjectNode(),
                TriggerTypes.HandlerKind.AUTOMATION, TriggerTypes.ActionKind.WAKE_AGENT,
                objectNode("participantId", UUID.randomUUID().toString()), "user",
                fixture.userId()));
        assertThrows(IllegalArgumentException.class, () -> subscriptions.create(
                fixture.workspaceId(), "user", fixture.userId(),
                TriggerTypes.EventType.WEBHOOK_RECEIVED, JSON.createObjectNode(),
                TriggerTypes.HandlerKind.ADVICE, TriggerTypes.ActionKind.ADVISE,
                JSON.createObjectNode(), "user", fixture.userId()));
        assertTrue(TriggerTypes.actionAllowed(TriggerTypes.ActionKind.NOTIFY_HUMAN,
                TriggerTypes.EventType.WEBHOOK_RECEIVED));
        assertTrue(TriggerTypes.actionAllowed(TriggerTypes.ActionKind.START_AGENT_RUN,
                TriggerTypes.EventType.WEBHOOK_RECEIVED));
        assertTrue(TriggerTypes.actionAllowed(TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                TriggerTypes.EventType.WEBHOOK_RECEIVED));
    }

    @Test
    void externalEventIdAboveTheFixedEventKeyBudgetIsRefusedBeforeAnyWrite() throws Exception {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String timestamp = Long.toString(CLOCK.instant().getEpochSecond());
        String oversized = "e".repeat(147);
        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> ingress.accept(created.endpoint().id(), timestamp, "n-long", oversized,
                        sign(created.secret(), timestamp, "n-long", "{}"),
                        "application/json", "{}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, refused.getStatus().value());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM webhook_receipts", Integer.class));
    }

    @Test
    void endpointSecretIsStoredOnlyAsCiphertextAndOneEndpointPerSubscription() {
        Fixture fixture = fixture();
        WebhookEndpointService.CreatedEndpointView created = endpoint(fixture);
        String stored = jdbc.queryForObject(
                "SELECT secret_ciphertext FROM webhook_endpoints WHERE id = ?", String.class,
                created.endpoint().id());
        assertFalse(stored.contains(created.secret()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM webhook_endpoints w
                WHERE w.subscription_id = ?
                """, Integer.class, created.endpoint().subscriptionId()));
        WebhookEndpointService.CreatedEndpointView second = endpoint(fixture);
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM webhook_endpoints
                """, Integer.class));
        assertFalse(second.endpoint().subscriptionId()
                .equals(created.endpoint().subscriptionId()));
    }

    private static WebhookEndpointService.CreatedEndpointView endpoint(Fixture fixture) {
        return endpoints.create(fixture.workspaceId(), fixture.userId(),
                TriggerTypes.ActionKind.NOTIFY_HUMAN,
                objectNode("selector", "self", "title", "External alert"));
    }

    private static String sign(String secret, String timestamp, String nonce, String body)
            throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(WebhookCrypto.signatureMaterial(timestamp, nonce,
                body.getBytes(StandardCharsets.UTF_8)));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(String.format("%02x", value & 0xff));
        }
        return hex.toString();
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
                userId, "webhook-" + userId + "@example.test", "x",
                "u-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "webhook-" + workspaceId);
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
