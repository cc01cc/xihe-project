package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1924 directed lane: verifies the four unique system guard templates in the baseline seed.
 */
class GuardTemplateSeedMigrationTest {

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
                SELECT name, category, template_kind, enabled, default_grants, trigger_subscriptions
                FROM agent_templates
                WHERE id::text = ?
                """, id);
    }

    private static int count(String key, List<String> ids) {
        String sql = "presets".equals(key)
                ? "SELECT COUNT(*) FROM agent_template_presets WHERE preset_id::text = ANY(?)"
                : "SELECT COUNT(*) FROM agent_templates WHERE id::text = ANY(?)";
        Integer value = jdbc.queryForObject(sql, Integer.class, new Object[] { ids.toArray(new String[0]) });
        return value == null ? 0 : value;
    }

    /**
     * PostgreSQL jsonb text output spacing is not part of the contract, so containment is
     * asserted in SQL where the jsonb type (not the printed string) decides equality.
     */
    private static boolean jsonbContains(String id, String field, String expected) {
        String column = switch (field) {
            case "default_grants", "trigger_subscriptions" -> field;
            default -> throw new IllegalArgumentException("Unsupported jsonb field: " + field);
        };
        Boolean hit = jdbc.queryForObject("""
                SELECT COUNT(*) > 0
                FROM agent_templates
                WHERE id::text = ?
                  AND %s @> ?::jsonb
                """.formatted(column), Boolean.class, id, expected);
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
