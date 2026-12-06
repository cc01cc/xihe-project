package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1924 directed lane: V276 seeds four unique system guard templates without a principal,
 * without a binding and without an enabled subscription. The migration runs twice on a real
 * PostgreSQL database, so "no duplicate on re-run" is a database fact, not a Java assertion.
 */
class GuardTemplateSeedMigrationTest {

    private static final String MIGRATION =
            "/db/migration/V276__task1924_guard_template_presets.sql";
    private static final List<String> TEMPLATE_IDS = List.of(
            "00000000-0000-4000-8000-0000000000c1",
            "00000000-0000-4000-8000-0000000000c2",
            "00000000-0000-4000-8000-0000000000c3",
            "00000000-0000-4000-8000-0000000000c4");
    private static final List<String> PRESET_IDS = List.of(
            "00000000-0000-4000-8000-0000000000b1",
            "00000000-0000-4000-8000-0000000000b2",
            "00000000-0000-4000-8000-0000000000b3",
            "00000000-0000-4000-8000-0000000000b4");

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() throws Exception {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("task1924_seed");
        flyway(database, null).migrate();
        String sql;
        try (InputStream stream = GuardTemplateSeedMigrationTest.class.getResourceAsStream(MIGRATION)) {
            assertNotNull(stream, "migration resource on the classpath: " + MIGRATION);
            sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = java.sql.DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
            // Second execution proves the seed is idempotent inside one database.
            statement.execute(sql);
        }
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    }

    @Test
    void fourUniqueSystemTemplatesCarryKindGrantsHooksAndSubscriptions() {
        assertEquals(4, count("templates", TEMPLATE_IDS));
        assertEquals(4, count("presets", PRESET_IDS));
        for (String id : TEMPLATE_IDS) {
            Map<String, Object> row = template(id);
            assertEquals("system", row.get("category"));
            assertEquals(row.get("name"), row.get("template_kind"));
            assertEquals("false", String.valueOf(row.get("enabled")), "every seed starts disabled");
            assertTrue(jsonbContains(id, "default_grants",
                    "[{\"actionClass\":\"read\"}]"), "read-only default grant");
            assertTrue(jsonbContains(id, "trigger_subscriptions",
                    "[{\"actionKind\":\"advise\"}]"), "advice handler projection");
        }
    }

    @Test
    void subscriptionsAreDeclarationsNotDurableRowsAndNoPrincipalIsCreated() {
        assertEquals(0, Integer.valueOf(jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_subscriptions WHERE owner_principal_kind = 'agent'"
                        + " AND action_spec ->> 'advisorKind' LIKE '%guard'",
                Integer.class)));
        assertEquals(0, Integer.valueOf(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_principals WHERE template_id IN (?,?,?,?)",
                Integer.class, TEMPLATE_IDS.toArray())));
    }

    @Test
    void retiredGuardSeedDoesNotResurrect() {
        assertEquals(0, Integer.valueOf(jdbc.queryForObject(
                "SELECT COUNT(*) FROM config WHERE layer = 'instance'"
                        + " AND domain = 'agent-config' AND config_key = 'templates'"
                        + " AND config_value::jsonb @> '[{\"id\":\"00000000-0000-4000-8000-0000000000a2\"}]'::jsonb",
                Integer.class)));
        assertEquals(0, Integer.valueOf(jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_subscriptions WHERE handler_kind = 'advice'"
                        + " AND event_type = 'approval.requested'"
                        + " AND action_spec ->> 'advisorKind' = 'guard'",
                Integer.class)));
    }

    @Test
    void fourDecisionAdvicePairsAreTheDeclaredProjection() {
        Map<String, List<String>> expected = new LinkedHashMap<>();
        expected.put("00000000-0000-4000-8000-0000000000c1",
                List.of("user.question.asked", "approval.requested"));
        expected.put("00000000-0000-4000-8000-0000000000c2",
                List.of("run.context.assembled"));
        expected.put("00000000-0000-4000-8000-0000000000c3",
                List.of("tool.surface.assembled"));
        expected.put("00000000-0000-4000-8000-0000000000c4",
                List.of("skill.surface.assembled"));
        for (Map.Entry<String, List<String>> entry : expected.entrySet()) {
            for (String event : entry.getValue()) {
                assertTrue(jsonbContains(entry.getKey(), "trigger_subscriptions",
                        "[{\"eventType\":\"" + event + "\"}]"),
                        "missing " + event + " in " + entry.getKey());
            }
        }
    }

    private static Map<String, Object> template(String id) {
        return jdbc.queryForMap("""
                SELECT t ->> 'name' AS name, t ->> 'category' AS category,
                       t ->> 'template_kind' AS template_kind, t -> 'enabled' AS enabled,
                       t -> 'default_grants' AS default_grants,
                       t -> 'trigger_subscriptions' AS trigger_subscriptions
                FROM config c
                CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS t
                WHERE c.layer = 'instance' AND c.domain = 'agent-config'
                  AND c.config_key = 'templates' AND t ->> 'id' = ?
                """, id);
    }

    private static int count(String key, List<String> ids) {
        Integer value = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM config c
                CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS t
                WHERE c.layer = 'instance' AND c.domain = 'agent-config'
                  AND c.config_key = ? AND t ->> 'id' = ANY(?)
                """, Integer.class, key, ids.toArray(new String[0]));
        return value == null ? 0 : value;
    }

    /**
     * PostgreSQL jsonb text output spacing is not part of the contract, so containment is
     * asserted in SQL where the jsonb type (not the printed string) decides equality.
     */
    private static boolean jsonbContains(String id, String field, String expected) {
        Boolean hit = jdbc.queryForObject("""
                SELECT COUNT(*) > 0
                FROM config c
                CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS t
                WHERE c.layer = 'instance' AND c.domain = 'agent-config'
                  AND c.config_key = 'templates' AND t ->> 'id' = ?
                  AND t -> ? @> ?::jsonb
                """, Boolean.class, id, field, expected);
        return Boolean.TRUE.equals(hit);
    }

    private static org.flywaydb.core.Flyway flyway(
            TestDatabaseProvider.DatabaseRef database, String target) {
        org.flywaydb.core.api.configuration.FluentConfiguration configuration =
                org.flywaydb.core.Flyway.configure()
                        .dataSource(database.jdbcUrl(), database.username(), database.password())
                        .locations("classpath:db/migration");
        return target == null ? configuration.load() : configuration.target(target).load();
    }
}
