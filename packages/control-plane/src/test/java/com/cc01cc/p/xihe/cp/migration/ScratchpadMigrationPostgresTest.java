package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1798: V237's scratchpad table is a durable, workspace-scoped store. The
 * negative path runs as a non-owner role so FORCE RLS is exercised instead of
 * bypassed by the migration account.
 */
class ScratchpadMigrationPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate adminJdbc;
    private static String appRole;
    private static String appPassword;

    @BeforeAll
    static void migrateAndCreateAppRole() throws SQLException {
        database = TestDatabaseProvider.emptyDatabase("scratchpad237");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));

        appRole = "scratchpad_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        appPassword = "scratchpad_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE \"" + appRole + "\" LOGIN PASSWORD '" + appPassword
                    + "' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
            statement.execute("GRANT USAGE ON SCHEMA public TO \"" + appRole + "\"");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON scratchpad_notes TO \""
                    + appRole + "\"");
        }
    }

    @Test
    void rlsIsEnabledForcedAndRejectsCrossWorkspaceRows() throws SQLException {
        UUID workspace = UUID.randomUUID();
        UUID otherWorkspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID note = UUID.randomUUID();
        seedWorkspace(workspace);
        seedWorkspace(otherWorkspace);

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword)) {
            connection.setAutoCommit(false);
            assertThrows(SQLException.class, () -> insert(connection, note, owner, workspace));
            connection.rollback();

            setWorkspace(connection, workspace);
            insert(connection, note, owner, workspace);
            assertEquals(1, countVisible(connection, workspace, note));
            assertEquals(0, countVisible(connection, otherWorkspace, note));
            connection.rollback();
        }

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword);
             Statement metadata = connection.createStatement()) {
            try (ResultSet row = metadata.executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class"
                            + " WHERE oid = 'public.scratchpad_notes'::regclass")) {
                assertTrue(row.next());
                assertTrue(row.getBoolean(1));
                assertTrue(row.getBoolean(2));
            }
            try (ResultSet ownerRow = metadata.executeQuery(
                    "SELECT pg_get_userbyid(relowner) FROM pg_class"
                            + " WHERE oid = 'public.scratchpad_notes'::regclass")) {
                assertTrue(ownerRow.next());
                assertEquals(database.username(), ownerRow.getString(1));
            }
        }
    }

    private static void seedWorkspace(UUID workspace) {
        // V89 drops workspaces.owner_id, so the modern shape is just id/name/path.
        adminJdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "scratchpad-" + workspace);
    }

    private static void setWorkspace(Connection connection, UUID workspace) throws SQLException {
        try (PreparedStatement configure = connection.prepareStatement(
                "SELECT set_config('app.workspace_id', ?, true)")) {
            configure.setString(1, workspace.toString());
            configure.execute();
        }
    }

    private static void insert(Connection connection, UUID note, UUID owner, UUID workspace)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO scratchpad_notes (id, owner_principal_type, owner_principal_id,"
                        + " workspace_id, title, body, expires_at)"
                        + " VALUES (?, 'user', ?, ?, 'title', 'body', now() + interval '30 days')")) {
            insert.setObject(1, note);
            insert.setObject(2, owner);
            insert.setObject(3, workspace);
            insert.executeUpdate();
        }
    }

    private static int countVisible(Connection connection, UUID workspace, UUID note)
            throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM scratchpad_notes WHERE workspace_id = ? AND id = ?")) {
            count.setObject(1, workspace);
            count.setObject(2, note);
            try (ResultSet row = count.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }
}
