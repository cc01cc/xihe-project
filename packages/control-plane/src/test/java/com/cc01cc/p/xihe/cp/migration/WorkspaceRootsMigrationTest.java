package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
class WorkspaceRootsMigrationTest {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v103")
            .withUsername("test")
            .withPassword("test")
            .withLabels(TestContainerLabels.runId());
    private static final UUID USER_ID = UUID.randomUUID();
    private static Connection connection;
    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        String url = postgres.getJdbcUrl();
        Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword()).load().migrate();
        connection = DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_ID
                + "', 'v103@test.local', 'x', 'v103user')");
    }
    @BeforeEach
    void clearRoots() throws SQLException {
        execute("DELETE FROM workspace_roots");
    }
    @Test
    void freshSchemaMatchesDesign() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM information_schema.tables"
                + " WHERE table_name = 'workspace_roots'"));
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM pg_indexes"
                + " WHERE tablename = 'workspace_roots'"
                + "  AND indexname IN ('uq_workspace_roots_active_path',"
                + "                    'uq_workspace_roots_active_position')"));
        assertEquals("RESTRICT", scalarString(
                "SELECT delete_rule FROM information_schema.referential_constraints"
                + " WHERE constraint_name IN ("
                + "   SELECT constraint_name FROM information_schema.key_column_usage"
                + "   WHERE table_name = 'workspace_roots' AND column_name = 'workspace_id')"));
    }
    @Test
    void backfillCreatesPrimaryRootPerExistingWorkspace() throws SQLException {
        UUID wsDirect = newWorkspace("direct_attach", "H:\\proj\\alpha");
        UUID wsManaged = newWorkspace("managed_import", null);
        execute("INSERT INTO workspace_roots (id, workspace_id, position, host_path, created_by)"
                + " SELECT id, id, 0, host_path, 'system:migration' FROM workspaces"
                + " WHERE storage_mode = 'direct_attach' AND host_path IS NOT NULL"
                + " ON CONFLICT (id) DO NOTHING");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM workspace_roots WHERE workspace_id = '" + wsDirect + "'"));
        assertEquals(wsDirect.toString(), scalarString(
                "SELECT id FROM workspace_roots WHERE workspace_id = '" + wsDirect + "'"));
        assertEquals(0, scalarInt(
                "SELECT position FROM workspace_roots WHERE workspace_id = '" + wsDirect + "'"));
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM workspace_roots WHERE workspace_id = '" + wsManaged + "'"));
    }
    @Test
    void activePathUniquenessIsCaseInsensitiveAndPartial() throws SQLException {
        UUID ws = newWorkspace("direct_attach", "H:\\proj\\beta");
        insertRoot(ws, UUID.randomUUID(), 1, "H:\\Proj\\Beta", "user:" + USER_ID);
        assertThrows(SQLException.class,
                () -> insertRoot(ws, UUID.randomUUID(), 2, "h:\\proj\\beta", "user:" + USER_ID));
        execute("UPDATE workspace_roots SET deleted_at = now() WHERE workspace_id = '" + ws + "'");
        insertRoot(ws, UUID.randomUUID(), 1, "H:\\proj\\beta", "user:" + USER_ID);
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM workspace_roots"
                + " WHERE workspace_id = '" + ws + "' AND deleted_at IS NULL"));
    }
    @Test
    void activePositionUniquenessIsPartial() throws SQLException {
        UUID ws = newWorkspace("direct_attach", "H:\\proj\\gamma");
        insertRoot(ws, UUID.randomUUID(), 0, "H:\\proj\\gamma", "user:" + USER_ID);
        assertThrows(SQLException.class,
                () -> insertRoot(ws, UUID.randomUUID(), 0, "H:\\proj\\gamma-2", "user:" + USER_ID));
        execute("UPDATE workspace_roots SET deleted_at = now() WHERE workspace_id = '" + ws + "'");
        insertRoot(ws, UUID.randomUUID(), 0, "H:\\proj\\gamma-2", "user:" + USER_ID);
    }
    @Test
    void runCheckpointsUniqueKeyExtendedWithRootId() throws SQLException {
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM information_schema.table_constraints"
                + " WHERE table_name = 'run_checkpoints'"
                + "  AND constraint_name = 'uq_run_checkpoints_workspace_source_run'"));
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM information_schema.table_constraints"
                + " WHERE table_name = 'run_checkpoints'"
                + "  AND constraint_name = 'uq_run_checkpoints_workspace_root_source_run'"));
    }
    private static UUID newWorkspace(String storageMode, String hostPath) throws SQLException {
        UUID id = UUID.randomUUID();
        String path = hostPath == null ? "NULL" : "'" + hostPath.replace("'", "''") + "'";
        execute("INSERT INTO workspaces (id, name, storage_mode, host_path) VALUES ('" + id
                + "', 'v103-ws-" + id + "', '" + storageMode + "', " + path + ")");
        return id;
    }
    private static void insertRoot(UUID ws, UUID rootId, int position, String hostPath, String createdBy)
            throws SQLException {
        execute("INSERT INTO workspace_roots (id, workspace_id, position, host_path, created_by) VALUES ('"
                + rootId + "', '" + ws + "', " + position + ", '" + hostPath.replace("'", "''")
                + "', '" + createdBy + "')");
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
