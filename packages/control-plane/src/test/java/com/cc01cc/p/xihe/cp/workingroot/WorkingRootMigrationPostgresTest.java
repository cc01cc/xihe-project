package com.cc01cc.p.xihe.cp.workingroot;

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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2088 (V286): working-root columns plus the three-source root normalization.
 *
 * <p>The migration must be exact on a real PostgreSQL because the FK/CHECK shapes and the
 * root-path normalization are the contract. The seeded database stops at V285, then V286
 * upgrades it; a second database proves the same migration works from empty.</p>
 */
class WorkingRootMigrationPostgresTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID LEGACY = UUID.randomUUID();
    private static final UUID V103 = UUID.randomUUID();
    private static final UUID MULTI = UUID.randomUUID();
    private static final UUID ADDITIONAL_ONLY = UUID.randomUUID();
    private static final UUID MANAGED = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();

    private static TestDatabaseProvider.DatabaseRef upgrade;
    private static Connection connection;

    @BeforeAll
    static void migrateToV285SeedAndUpgrade() throws SQLException {
        upgrade = TestDatabaseProvider.emptyDatabase("task2088_upgrade");
        flyway(upgrade).target(MigrationVersion.fromVersion("285")).load().migrate();
        connection = DriverManager.getConnection(
                upgrade.jdbcUrl(), upgrade.username(), upgrade.password());

        execute("INSERT INTO users (id, email, password_hash, username)"
                + " VALUES ('" + USER + "', 'task2088@test.local', 'x', 'task2088user')");
        insertWorkspace(LEGACY, "legacy-host-path", "H:/proj/one");
        insertWorkspace(V103, "v103-primary", "H:/proj/two");
        insertWorkspace(MULTI, "roots-creation", "H:/proj/three");
        insertWorkspace(ADDITIONAL_ONLY, "additional-only", "H:/proj/four");
        execute("INSERT INTO workspaces (id, name, storage_mode, host_path, execution_mode)"
                + " VALUES ('" + MANAGED + "', 'managed', 'managed_import', NULL, 'docker')");

        insertRoot(V103, V103, 0, "H:/proj/two", "write");
        insertRoot(MULTI, MULTI, 0, "H:/proj/three", "write");
        insertRoot(MULTI, UUID.randomUUID(), 1, "vendor/lib", "read");
        insertRoot(ADDITIONAL_ONLY, UUID.randomUUID(), 0, "H:/proj/other", "read");

        execute("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                + " VALUES ('" + SESSION + "', '" + LEGACY + "', '" + USER
                + "', 'pre-v286', '{}'::jsonb)");

        flyway(upgrade).load().migrate();
    }

    @Test
    void legacyHostPathWorkspaceGetsAnIndependentRootAndDefault() throws SQLException {
        UUID rootId = UUID.fromString(scalarString(
                "SELECT id FROM workspace_roots WHERE workspace_id = '" + LEGACY + "'"));
        assertNotEquals(LEGACY, rootId, "a new root must not reuse the workspace id");
        assertEquals("h:/proj/one", scalarString(
                "SELECT host_path FROM workspace_roots WHERE id = '" + rootId + "'"));
        assertEquals(rootId.toString(), scalarString(
                "SELECT default_working_root_id FROM workspaces WHERE id = '" + LEGACY + "'"));
        assertEquals("h:/proj/one", scalarString(
                "SELECT host_path FROM workspaces WHERE id = '" + LEGACY + "'"));
    }

    @Test
    void v103PrimaryRootIdentityIsPreservedWithoutPrimarySemantics() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM workspace_roots WHERE workspace_id = '" + V103 + "'"));
        assertEquals(V103.toString(), scalarString(
                "SELECT id FROM workspace_roots WHERE workspace_id = '" + V103 + "'"));
        assertEquals(V103.toString(), scalarString(
                "SELECT default_working_root_id FROM workspaces WHERE id = '" + V103 + "'"));
    }

    @Test
    void rootsCreationNormalizesRelativeAdditionalPathAndKeepsDefaultByIdentity() throws SQLException {
        assertEquals("h:/proj/three/vendor/lib", scalarString(
                "SELECT host_path FROM workspace_roots WHERE workspace_id = '" + MULTI
                        + "' AND position = 1"));
        assertEquals(MULTI.toString(), scalarString(
                "SELECT default_working_root_id FROM workspaces WHERE id = '" + MULTI + "'"));
    }

    @Test
    void defaultFallsBackToTheLowestPositionOnlyDuringMigration() throws SQLException {
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM workspace_roots WHERE workspace_id = '" + ADDITIONAL_ONLY + "'"));
        assertEquals("h:/proj/four", scalarString(
                "SELECT host_path FROM workspaces WHERE id = '" + ADDITIONAL_ONLY + "'"));
        assertEquals(scalarString("SELECT default_working_root_id FROM workspaces WHERE id = '"
                        + ADDITIONAL_ONLY + "'"),
                scalarString("SELECT id FROM workspace_roots WHERE workspace_id = '"
                        + ADDITIONAL_ONLY + "' AND host_path = 'h:/proj/four'"));
    }

    @Test
    void managedWorkspaceKeepsNoRootAndSessionOverrideStartsNull() throws SQLException {
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM workspace_roots WHERE workspace_id = '" + MANAGED + "'"));
        assertNull(scalarString(
                "SELECT default_working_root_id::text FROM workspaces WHERE id = '" + MANAGED + "'"));
        assertNull(scalarString(
                "SELECT working_root_id::text FROM sessions WHERE id = '" + SESSION + "'"));
    }

    @Test
    void runSnapshotColumnsAndConstraintsAreLive() throws SQLException {
        assertEquals(4, scalarInt("SELECT count(*) FROM information_schema.columns"
                + " WHERE table_name = 'chat_runs' AND column_name IN"
                + " ('working_root_id','working_root_host_path','working_root_source',"
                + "'working_root_resolved_at')"));
        assertEquals(1, scalarInt("SELECT count(*) FROM information_schema.table_constraints"
                + " WHERE constraint_name = 'ck_chat_runs_working_root_source'"));
        assertEquals(1, scalarInt("SELECT count(*) FROM information_schema.table_constraints"
                + " WHERE constraint_name = 'fk_workspaces_default_working_root'"));
        assertEquals(1, scalarInt("SELECT count(*) FROM information_schema.table_constraints"
                + " WHERE constraint_name = 'uq_workspace_roots_id_workspace'"));
    }

    @Test
    void chatRunSnapshotCheckRejectsHalfAFreeze() throws SQLException {
        UUID runId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        UUID sourceRoot = UUID.fromString(scalarString(
                "SELECT default_working_root_id::text FROM workspaces WHERE id = '" + LEGACY + "'"));
        execute("INSERT INTO session_branches (id, session_id)"
                + " VALUES ('" + branchId + "', '" + SESSION + "')");
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO chat_runs (id, session_id, branch_id, user_id, workspace_id,"
                        + " idempotency_key, request_hash, status, working_root_id)"
                        + " VALUES ('" + runId + "', '" + SESSION + "', '" + branchId
                        + "', '" + USER + "', '" + LEGACY + "', 'half-frozen', 'hash',"
                        + " 'accepted', '" + sourceRoot + "')"));
    }

    @Test
    void emptyDatabaseMigratesToLatest() {
        TestDatabaseProvider.DatabaseRef fresh = TestDatabaseProvider.emptyDatabase("task2088_fresh");
        flyway(fresh).load().migrate();
        try (Connection probe = DriverManager.getConnection(
                fresh.jdbcUrl(), fresh.username(), fresh.password());
             Statement statement = probe.createStatement()) {
            assertTrue(statement.executeQuery(
                    "SELECT default_working_root_id FROM workspaces LIMIT 0") != null);
            assertTrue(statement.executeQuery(
                    "SELECT working_root_source FROM chat_runs LIMIT 0") != null);
        } catch (SQLException failure) {
            throw new AssertionError("fresh V286 migration must be valid", failure);
        }
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(
            TestDatabaseProvider.DatabaseRef database) {
        return Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration");
    }

    private static void insertWorkspace(UUID id, String name, String hostPath) throws SQLException {
        String path = hostPath == null ? "NULL" : "'" + hostPath + "'";
        execute("INSERT INTO workspaces (id, name, storage_mode, host_path, execution_mode)"
                + " VALUES ('" + id + "', '" + name + "', 'direct_attach', " + path
                + ", 'windows-host')");
    }

    private static void insertRoot(UUID workspaceId, UUID rootId, int position, String hostPath,
                                   String access) throws SQLException {
        execute("INSERT INTO workspace_roots"
                + " (id, workspace_id, position, host_path, access, created_by, created_at)"
                + " VALUES ('" + rootId + "', '" + workspaceId + "', " + position + ", '"
                + hostPath + "', '" + access + "', 'user:" + USER + "', now())");
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static String scalarString(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
