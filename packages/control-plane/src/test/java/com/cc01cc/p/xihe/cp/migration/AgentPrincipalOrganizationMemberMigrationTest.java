package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1658: V218 turns every agent principal into an ordinary organization member.
 *
 * <p>V170's {@code ownership}/{@code owner_user_id} axes are historical only after this migration.
 * The test proves three things on disposable PostgreSQL databases:</p>
 * <ol>
 *   <li>an empty database migrates through V218 and the columns/indexes/constraints are gone;</li>
 *   <li>rows that existed at V217 keep their identity, creator and {@code origin}; only the two
 *       ownership columns disappear;</li>
 *   <li>post-V218 writes cannot address the removed columns at all.</li>
 * </ol>
 */
class AgentPrincipalOrganizationMemberMigrationTest {

    static TestDatabaseProvider.DatabaseRef postgres =
            TestDatabaseProvider.emptyDatabase("agent_org_member_migr");

    @Test
    void v218DropsOwnershipColumnsWithoutRewritingExistingRows() throws SQLException {
        String jdbcUrl = createDatabase("xihe_cp_org_member_db");
        migrateToVersion(jdbcUrl, "215");

        UUID userId = UUID.randomUUID();
        UUID presetId = UUID.randomUUID();
        UUID formerInstanceDoorId = UUID.randomUUID();
        UUID userDoorId = UUID.randomUUID();
        try (Connection connection = connect(jdbcUrl)) {
            execute(connection, "INSERT INTO users (id, email, password_hash, username) VALUES ('"
                    + userId + "'::uuid, 'org-member-" + userId + "@test.local', 'hash', 'orgmember"
                    + userId.toString().replace("-", "").substring(0, 8) + "')");
            execute(connection, principalInsert(presetId, "PresetAgent", userId,
                    "SYSTEM_PRESET", "fixture-preset", "INSTANCE", null));
            execute(connection, principalInsert(formerInstanceDoorId, "FormerInstanceDoor", userId,
                    "USER", null, "INSTANCE", null));
            execute(connection, principalInsert(userDoorId, "UserDoor", userId,
                    "USER", null, "USER", userId));

            assertTrue(columnExists(connection, "ownership"), "pre-V218 shape has ownership");
            assertTrue(columnExists(connection, "owner_user_id"), "pre-V218 shape has owner_user_id");
        }

        migrateToLatest(jdbcUrl);

        try (Connection connection = connect(jdbcUrl)) {
            assertEquals(1, scalarInt(connection, "SELECT count(*) FROM flyway_schema_history"
                    + " WHERE version = '218' AND success"), "V218 must be recorded");
            assertFalse(columnExists(connection, "ownership"), "ownership is removed");
            assertFalse(columnExists(connection, "owner_user_id"), "owner_user_id is removed");
            assertFalse(indexExists(connection, "idx_agent_principals_owner"),
                    "the owner index is removed");
            assertFalse(indexExists(connection, "idx_agent_principals_ownership_instance"),
                    "the instance-ownership index is removed");
            assertFalse(constraintExists(connection, "fk_agent_principals_owner_user"),
                    "the owner FK is removed");
            assertFalse(constraintExists(connection, "ck_agent_principals_ownership"),
                    "the ownership CHECK is removed");
            assertFalse(constraintExists(connection, "ck_agent_principals_ownership_preset"),
                    "the ownership/preset CHECK is removed");

            assertEquals(3, scalarInt(connection, "SELECT count(*) FROM agent_principals"),
                    "the migration must not delete principal rows");
            assertRow(connection, presetId, "SYSTEM_PRESET", "fixture-preset", userId);
            assertRow(connection, formerInstanceDoorId, "USER", null, userId);
            assertRow(connection, userDoorId, "USER", null, userId);

            // V247 later requires an ACTIVE human owner; the post-V218 shape this test exercises
            // is "no ownership/owner_user_id columns", not "no owner column at all".
            execute(connection, "INSERT INTO agent_principals"
                    + " (id, name, created_by_user_id, agent_owner_user_id)"
                    + " VALUES ('" + UUID.randomUUID() + "'::uuid, 'PostV218', '" + userId
                    + "'::uuid, '" + userId + "'::uuid)");
            SQLException removed = assertThrows(SQLException.class, () -> execute(connection,
                    "INSERT INTO agent_principals (id, name, created_by_user_id, ownership)"
                            + " VALUES ('" + UUID.randomUUID() + "'::uuid, 'OldShape', '"
                            + userId + "'::uuid, 'USER')"));
            assertTrue(String.valueOf(removed.getMessage()).contains("ownership"),
                    "the failure is the missing column: " + removed.getMessage());
        }
    }

    @Test
    void anEmptyDatabaseAppliesTheWholeChainWithoutOwnershipColumns() throws SQLException {
        String jdbcUrl = createDatabase("xihe_cp_org_member_empty_db");
        migrateToLatest(jdbcUrl);
        try (Connection connection = connect(jdbcUrl)) {
            assertEquals(1, scalarInt(connection, "SELECT count(*) FROM flyway_schema_history"
                    + " WHERE version = '218' AND success"), "V218 must be recorded");
            assertFalse(columnExists(connection, "ownership"));
            assertFalse(columnExists(connection, "owner_user_id"));
            assertEquals(0, scalarInt(connection, "SELECT count(*) FROM agent_principals"),
                    "V218 must not invent principals");
        }
    }

    private static String principalInsert(UUID id, String name, UUID createdBy, String origin,
                                          String presetId, String ownership, UUID owner) {
        return "INSERT INTO agent_principals (id, name, created_by_user_id, origin, preset_id,"
                + " ownership, owner_user_id) VALUES ('" + id + "'::uuid, '" + name + "', '"
                + createdBy + "'::uuid, '" + origin + "', "
                + (presetId == null ? "NULL" : "'" + presetId + "'") + ", '" + ownership + "', "
                + (owner == null ? "NULL" : "'" + owner + "'::uuid") + ")";
    }

    private static void assertRow(Connection connection, UUID id, String origin, String presetId,
                                  UUID createdBy) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT origin, preset_id, created_by_user_id"
                     + " FROM agent_principals WHERE id = '" + id + "'::uuid")) {
            assertTrue(rows.next(), "the row must survive V218: " + id);
            assertEquals(origin, rows.getString("origin"));
            assertEquals(presetId, rows.getString("preset_id"));
            assertEquals(createdBy.toString(), rows.getString("created_by_user_id"));
            assertFalse(rows.next(), "exactly one row per id: " + id);
        }
    }

    private static boolean columnExists(Connection connection, String column) throws SQLException {
        return scalarInt(connection, "SELECT count(*) FROM information_schema.columns"
                + " WHERE table_name = 'agent_principals' AND column_name = '" + column + "'") > 0;
    }

    private static boolean constraintExists(Connection connection, String constraint)
            throws SQLException {
        return scalarInt(connection, "SELECT count(*) FROM pg_constraint WHERE conrelid ="
                + " 'agent_principals'::regclass AND conname = '" + constraint + "'") > 0;
    }

    private static boolean indexExists(Connection connection, String index) throws SQLException {
        return scalarInt(connection, "SELECT count(*) FROM pg_indexes WHERE tablename ="
                + " 'agent_principals' AND indexname = '" + index + "'") > 0;
    }

    private static String createDatabase(String databaseName) throws SQLException {
        String uniqueName = databaseName + "_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = connect(postgres.jdbcUrl());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("CREATE DATABASE " + uniqueName);
        }
        return postgres.jdbcUrl().replace("/" + postgres.databaseName(), "/" + uniqueName);
    }

    private static void migrateToVersion(String jdbcUrl, String version) {
        Flyway.configure()
                .dataSource(jdbcUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(version))
                .load()
                .migrate();
    }

    private static void migrateToLatest(String jdbcUrl) {
        Flyway.configure()
                .dataSource(jdbcUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private static Connection connect(String jdbcUrl) throws SQLException {
        return DriverManager.getConnection(jdbcUrl, postgres.username(), postgres.password());
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static int scalarInt(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
