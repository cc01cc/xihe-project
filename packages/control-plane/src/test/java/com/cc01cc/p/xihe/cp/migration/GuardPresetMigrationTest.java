package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * PLAN-0625 E (V95): the guard preset principal.
 *
 * <ol>
 *   <li>{@code agent_principals} gains {@code origin} (every pre-V95 principal is a
 *       user-created principal — the NOT NULL DEFAULT backfills) + {@code preset_id};</li>
 *   <li>the builtin guard template + role land in the {@code agent-config} config domain
 *       at the instance layer (D25-01: config-domain home, not a code constant).</li>
 * </ol>
 */
class GuardPresetMigrationTest {
    /** PLAN-eff/task-13 M1（A1）：空库由 JVM 单例容器下发；本类仍自行 Flyway 到目标版本。 */
    static TestDatabaseProvider.DatabaseRef postgres = TestDatabaseProvider.emptyDatabase("guard_preset_m");

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID LEGACY_PRINCIPAL_ID = UUID.randomUUID();

    private static Connection connection;

    @BeforeAll
    static void seedLegacyPrincipalThenMigrate() throws SQLException {
        String url = postgres.jdbcUrl();
        migrate(url, "94");
        connection = DriverManager.getConnection(url, postgres.username(), postgres.password());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_ID
                + "', 'plan0625-guard@test.local', 'x', 'plan0625guard')");
        execute("INSERT INTO agent_principals (id, name, created_by_user_id) VALUES ('"
                + LEGACY_PRINCIPAL_ID + "', 'legacy principal', '" + USER_ID + "')");
        // task-173 (V170 / D-1533): this upgrade-path fixture is bounded at V169. V170 refuses rows
        // written before it (their ownership is undeterminable and the ruling forbids guessing), so
        // "migrate a pre-V170 database to head" is no longer a supported path; the refusal itself is
        // V170's historical fail-closed rule needs its own pre-V170 fixture. Only V170 is excluded here.
        migrate(url, "169");
    }

    @Test
    void legacyPrincipalsBackfillToOriginUser() throws SQLException {
        List<String[]> rows = query("SELECT origin, preset_id FROM agent_principals WHERE id = '"
                + LEGACY_PRINCIPAL_ID + "'");
        assertEquals(1, rows.size());
        assertEquals("USER", rows.getFirst()[0], "every pre-V95 principal is a user-created principal");
        assertEquals(null, rows.getFirst()[1]);
        assertEquals(1, query("SELECT id FROM agent_principals WHERE origin = 'USER'").size(),
                "the seeded legacy principal is exactly the backfilled row count");
    }

    @Test
    void presetOriginRequiresPresetIdAndValidVocabulary() throws SQLException {
        execute("INSERT INTO agent_principals (id, name, created_by_user_id, origin, preset_id)"
                + " VALUES ('" + UUID.randomUUID() + "', 'guard preset', '" + USER_ID
                + "', 'SYSTEM_PRESET', '00000000-0000-4000-8000-0000000000a2')");
        assertThrows(SQLException.class, () -> execute("INSERT INTO agent_principals (id, name,"
                + " created_by_user_id, origin) VALUES ('" + UUID.randomUUID() + "', 'broken', '"
                + USER_ID + "', 'SYSTEM_PRESET')"), "SYSTEM_PRESET without preset_id violates the contract");
        assertThrows(SQLException.class, () -> execute("INSERT INTO agent_principals (id, name,"
                + " created_by_user_id, origin) VALUES ('" + UUID.randomUUID() + "', 'rogue', '"
                + USER_ID + "', 'IMPORTED')"), "origin vocabulary is USER|SYSTEM_PRESET");
    }

    @Test
    void builtinGuardTemplateIsSeededViaTheInnerKeyConvention() throws SQLException {
        // Gap E/task-91: domain docs assemble from INNER keys — the V95 seed keyed the row with
        // the domain name and every read died on the schema. V97 reseeds roles/templates rows.
        assertEquals(0, query("SELECT id FROM config WHERE layer = 'instance'"
                + " AND domain = 'agent-config' AND config_key = 'agent-config'").size(),
                "the mis-keyed V95 row must be gone");
        List<String[]> templateRows = query("SELECT config_value FROM config WHERE layer = 'instance'"
                + " AND domain = 'agent-config' AND config_key = 'templates'");
        assertEquals(1, templateRows.size(), "exactly one builtin templates row at the instance layer");
        com.fasterxml.jackson.databind.JsonNode template = parseJson(templateRows.getFirst()[0]).get(0);
        assertEquals("00000000-0000-4000-8000-0000000000a2", template.path("id").asText());
        assertEquals("none", template.path("toolMode").asText(),
                "the guard holds no workspace tools of its own — verdicts reach approvals via the policy summary");
        List<String[]> roleRows = query("SELECT config_value FROM config WHERE layer = 'instance'"
                + " AND domain = 'agent-config' AND config_key = 'roles'");
        assertEquals(1, roleRows.size());
        com.fasterxml.jackson.databind.JsonNode role = parseJson(roleRows.getFirst()[0]).get(0);
        assertEquals(template.path("roleId").asText(), role.path("id").asText());
        assertEquals(1, role.path("permissions").size());
        assertEquals("read", role.path("permissions").get(0).path("actionClass").asText(),
                "the builtin guard cap is read-only (D25-02: fixed at the input side)");
    }

    @Test
    void hooksColumnExistsWithNullDefault() throws SQLException {
        List<String[]> rows = query("SELECT data_type, is_nullable, column_default"
                + " FROM information_schema.columns WHERE table_schema = 'public'"
                + " AND table_name = 'agent_principals' AND column_name = 'hooks'");
        assertEquals(1, rows.size(), "V96 adds the hook subscription surface");
        assertEquals("jsonb", rows.getFirst()[0]);
        assertEquals("YES", rows.getFirst()[1], "NULL means no subscriptions — no backfill");
        execute("UPDATE agent_principals SET hooks = '{\"advisors\":[{\"kind\":\"guard-v1\"}]}'::jsonb"
                + " WHERE id = '" + LEGACY_PRINCIPAL_ID + "'");
        List<String[]> updated = query("SELECT hooks -> 'advisors' -> 0 ->> 'kind'"
                + " FROM agent_principals WHERE id = '" + LEGACY_PRINCIPAL_ID + "'");
        assertEquals("guard-v1", updated.getFirst()[0], "kind is an open string — no registry (D25-10)");
    }

    @Test
    void builtinGuardTemplateCarriesItsHookSubscription() throws SQLException {
        // task-92 (D25-09): the template is the declaration source — without the hooks document the
        // preset guard subscribes to nothing and its advice chain is a dead end.
        List<String[]> templateRows = query("SELECT config_value FROM config WHERE layer = 'instance'"
                + " AND domain = 'agent-config' AND config_key = 'templates'");
        assertEquals(1, templateRows.size());
        com.fasterxml.jackson.databind.JsonNode template = parseJson(templateRows.getFirst()[0]).get(0);
        com.fasterxml.jackson.databind.JsonNode hooks = template.path("hooks");
        assertEquals(1, hooks.path("advisors").size(), "V98 seeds exactly one subscription entry");
        assertEquals("guard", hooks.path("advisors").get(0).path("kind").asText(),
                "kind must match GuardHookAdvisor.KIND");
        assertEquals("approval.ask", hooks.path("advisors").get(0).path("on").get(0).asText(),
                "on must hit HookAdvisorRegistry.ALLOWED_ACTION_CLASSES");
        assertEquals(com.cc01cc.p.xihe.cp.entity.AgentPrincipal.BUILTIN_GUARD_PRESET_TEMPLATE_ID,
                template.path("id").asText(),
                "the seeded subscription belongs to the guard template the entity constant names");
    }

    @Test
    void presetIndexExistsForPresetLookups() throws SQLException {
        List<String[]> rows = query("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'"
                + " AND tablename = 'agent_principals' AND indexname = 'idx_agent_principals_preset'");
        assertEquals(1, rows.size());
    }

    private static com.fasterxml.jackson.databind.JsonNode parseJson(String value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(value);
        } catch (Exception unparseable) {
            throw new IllegalStateException("seeded config row is not valid JSON", unparseable);
        }
    }

    private static void migrate(String url, String target) {
        var configuration = Flyway.configure()
                .dataSource(url, postgres.username(), postgres.password())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(MigrationVersion.fromVersion(target));
        }
        configuration.load().migrate();
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static List<String[]> query(String sql) throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            int columns = result.getMetaData().getColumnCount();
            while (result.next()) {
                String[] row = new String[columns];
                for (int index = 1; index <= columns; index++) {
                    row[index - 1] = result.getString(index);
                }
                rows.add(row);
            }
        }
        return rows;
    }
}
