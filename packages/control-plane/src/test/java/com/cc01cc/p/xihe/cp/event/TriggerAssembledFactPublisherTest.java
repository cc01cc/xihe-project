package com.cc01cc.p.xihe.cp.event;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-1912: the production gate in front of the three assembled guard facts.
 *
 * <p>The publisher must be silent when no enabled advice subscriber exists (the card's "do not
 * change existing behaviour" line), and must publish exactly one event when one does. The gate
 * reads the same {@code trigger_subscriptions} table the fan-out reads, so this test seeds that
 * table directly rather than mocking a second gate.</p>
 */
class TriggerAssembledFactPublisherTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static TriggerAssembledFactPublisher publisher;

    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID GUARD = UUID.randomUUID();
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("task1912publisher");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource source = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(source);
        publisher = new TriggerAssembledFactPublisher(
                new TriggerEventPublisher(new TriggerEventStore(jdbc)), MAPPER, jdbc);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE trigger_events, trigger_subscriptions, trigger_deliveries CASCADE");
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, 'task1912publisher')"
                + " ON CONFLICT DO NOTHING", WORKSPACE);
    }

    @Test
    void withoutAnEnabledAdviceSubscriptionNothingIsPublished() {
        publisher.publish(toolFact());

        assertEquals(0, countEvents(), "an installation without guards must not gain event rows");
    }

    @Test
    void aDisabledAdviceSubscriptionIsNotASubscriber() {
        subscribe(false);
        publisher.publish(toolFact());

        assertEquals(0, countEvents(), "a projected-but-disabled guard subscription is inert");
    }

    @Test
    void anEnabledAdviceSubscriptionReceivesExactlyOneEvent() throws Exception {
        subscribe(true);
        publisher.publish(toolFact());
        publisher.publish(toolFact());

        assertEquals(1, countEvents(), "the event key is the run id, so a replay is idempotent");
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM trigger_events", String.class);
        assertNotNull(payload);
        assertEquals("workspace", MAPPER.readTree(payload).path("toolMode").asText());
    }

    private static void subscribe(boolean enabled) {
        ObjectNode spec = MAPPER.createObjectNode().put("advisorKind", "tool-guard");
        jdbc.update("""
                INSERT INTO trigger_subscriptions (
                    id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                    filter_json, handler_kind, action_kind, action_spec, enabled, enabled_since,
                    revision, created_by_principal_kind, created_by_principal_id
                ) VALUES (?, ?, 'agent', ?, 'tool.surface.assembled', '{}'::jsonb, 'advice',
                          'advise', ?::jsonb, ?, ?, 0, 'agent', ?)
                """, UUID.randomUUID(), WORKSPACE, GUARD, spec.toString(), enabled,
                java.sql.Timestamp.from(Instant.now()), GUARD);
    }

    private static TriggerAssembledPayload.Fact toolFact() {
        return new TriggerAssembledPayload.Fact(
                TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED,
                WORKSPACE, RUN.toString(), SESSION.toString(), GUARD, OWNER,
                0, 0, false, List.of(), "workspace", "summarize",
                List.of("tool:write_file"), List.of("tool:write_file"), List.of(),
                List.of(), List.of(), List.of("run:" + RUN), Instant.now());
    }

    private static int countEvents() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trigger_events", Integer.class);
    }
}
