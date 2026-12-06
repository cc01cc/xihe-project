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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Upgrade path for the retired approval guard (task-1907/V271).
 *
 * <p>The V95/V97 guard seed is deliberately historical: this test migrates a pre-V95 database to
 * V169, then to the current head, and asserts that V271 removed the retired template/preset pair
 * while leaving the origin vocabulary and preset index intact.</p>
 */
class GuardPresetMigrationTest {
    /** PLAN-eff/task-13 M1（A1）：空库由 JVM 单例容器下发；本类仍自行 Flyway 到目标版本。 */
    static TestDatabaseProvider.DatabaseRef postgres = TestDatabaseProvider.emptyDatabase("guard_preset_m");
    static TestDatabaseProvider.DatabaseRef retirementPostgres =
            TestDatabaseProvider.emptyDatabase("guard_retire_m");

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID LEGACY_PRINCIPAL_ID = UUID.randomUUID();

    private static Connection connection;
    private static Connection retirementConnection;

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
        String retirementUrl = retirementPostgres.jdbcUrl();
        migrate(retirementUrl, "270", retirementPostgres);
        retirementConnection = DriverManager.getConnection(
                retirementUrl, retirementPostgres.username(), retirementPostgres.password());
        migrate(retirementUrl, null, retirementPostgres);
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
    void retiredGuardTemplateIsAbsentAfterHead() throws SQLException {
        // Migration history: V95 seeded the guard with the domain name as its config key, V97
        // corrected that and seeded the inner-keyed rows, V271 removes both entries from the
        // surviving instance document. A separate empty database migrates through V270 to V271:
        // the legacy-principal fixture above stops at V169 because V170 intentionally refuses it.
        assertEquals(0, query(retirementConnection, "SELECT id FROM config WHERE layer = 'instance'"
                + " AND domain = 'agent-config' AND config_key = 'agent-config'").size(),
                "the mis-keyed V95 row must be gone");
        assertTrue(retiredTemplateIds(retirementConnection).isEmpty(),
                "V271 removes the retired guard template");
        assertTrue(retiredPresetIds(retirementConnection).isEmpty(),
                "V271 removes the retired guard preset");
        assertEquals(0, query(retirementConnection, "SELECT id FROM trigger_subscriptions WHERE handler_kind = 'advice'"
                + " AND action_kind = 'advise' AND event_type = 'approval.requested'"
                + " AND action_spec ->> 'advisorKind' = 'guard'").size(),
                "V271 leaves no guard advice subscription");
    }

    @Test
    void retiredGuardAdvisorIsRemovedFromAnExistingPrincipal() throws SQLException {
        String retirementUrl = retirementPostgres.jdbcUrl();
        String owner = UUID.randomUUID().toString();
        String principal = UUID.randomUUID().toString();
        try (Statement insert = retirementConnection.createStatement()) {
            insert.execute("INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                    + " VALUES ('" + owner + "', 'retire-guard-owner-" + owner
                    + "@test.local', 'x', 'retireguardowner', 'ACTIVE', NULL)");
            insert.execute("INSERT INTO agent_principals (id, name, created_by_user_id,"
                    + " agent_owner_user_id, origin, hooks) VALUES ('" + principal
                    + "', 'retired guard', '" + owner + "', '" + owner
                    + "', 'SYSTEM_PRESET', '{\"advisors\":[{\"kind\":\"guard\","
                    + "\"on\":[\"approval.requested\"]}]}'::jsonb)");
        }
        migrate(retirementUrl, null, retirementPostgres);

        assertEquals(0, query(retirementConnection, "SELECT id FROM agent_principals WHERE id = '"
                + principal + "' AND hooks -> 'advisors' @> '[{\"kind\":\"guard\"}]'::jsonb").size(),
                "V271 removes the retired guard advisor from the surviving principal");
        assertEquals("SYSTEM_PRESET", query(retirementConnection,
                "SELECT origin FROM agent_principals WHERE id = '" + principal + "'").getFirst()[0]);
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
    void presetIndexExistsForPresetLookups() throws SQLException {
        List<String[]> rows = query("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'"
                + " AND tablename = 'agent_principals' AND indexname = 'idx_agent_principals_preset'");
        assertEquals(1, rows.size());
    }

    private List<String[]> retiredTemplateIds(Connection source) throws SQLException {
        return query(source, """
                SELECT t ->> 'id'
                FROM config c
                CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS t
                WHERE c.layer = 'instance'
                  AND c.domain = 'agent-config'
                  AND c.config_key = 'templates'
                  AND t ->> 'id' = '00000000-0000-4000-8000-0000000000a2'
                """.stripIndent());
    }

    private List<String[]> retiredPresetIds(Connection source) throws SQLException {
        return query(source, """
                SELECT t ->> 'id'
                FROM config c
                CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS t
                WHERE c.layer = 'instance'
                  AND c.domain = 'agent-config'
                  AND c.config_key = 'presets'
                  AND t ->> 'id' = '00000000-0000-4000-8000-0000000000a1'
                """.stripIndent());
    }

    private static void migrate(String url, String target) {
        migrate(url, target, postgres);
    }

    private static void migrate(String url, String target,
                                TestDatabaseProvider.DatabaseRef database) {
        var configuration = Flyway.configure()
                .dataSource(url, database.username(), database.password())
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
        return query(connection, sql);
    }

    private static List<String[]> query(Connection source, String sql) throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (Statement statement = source.createStatement();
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
