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
 * task-1800: Scratchpad notes are instance-owned. The owner principal is the
 * visibility boundary; workspace context is only a nullable label. FORCE RLS is
 * exercised through a non-owner application role.
 */
class ScratchpadMigrationPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate adminJdbc;
    private static String appRole;
    private static String appPassword;

    @BeforeAll
    static void migrateAndCreateAppRole() throws SQLException {
        database = TestDatabaseProvider.emptyDatabase("scratchpad1800");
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
    void ownerPrincipalIsTheBoundaryAndWorkspaceIsOnlyContext() throws SQLException {
        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        UUID note = UUID.randomUUID();
        seedWorkspace(workspace);

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword)) {
            connection.setAutoCommit(false);
            assertThrows(SQLException.class, () -> insert(connection, note, owner, workspace));
            connection.rollback();

            setPrincipal(connection, "user", owner, false);
            insert(connection, note, owner, workspace);
            assertEquals(1, countVisible(connection, note));

            setPrincipal(connection, "user", otherOwner, false);
            assertEquals(0, countVisible(connection, note));

            setPrincipal(connection, "user", otherOwner, true);
            assertEquals(1, countVisible(connection, note));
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
            try (ResultSet columns = metadata.executeQuery(
                    "SELECT column_name, is_nullable FROM information_schema.columns"
                            + " WHERE table_schema = 'public' AND table_name = 'scratchpad_notes'"
                            + " AND column_name IN ('home_scope', 'context_workspace_id')"
                            + " ORDER BY column_name")) {
                assertTrue(columns.next());
                assertEquals("context_workspace_id", columns.getString(1));
                assertEquals("YES", columns.getString(2));
                assertTrue(columns.next());
                assertEquals("home_scope", columns.getString(1));
                assertEquals("NO", columns.getString(2));
            }
            try (ResultSet settings = metadata.executeQuery(
                    "SELECT column_name, column_default FROM information_schema.columns"
                            + " WHERE table_schema = 'public' AND table_name = 'scratchpad_notes'"
                            + " AND column_name IN ('home_scope', 'ttl_days')"
                            + " ORDER BY column_name")) {
                assertTrue(settings.next());
                assertEquals("home_scope", settings.getString(1));
                assertTrue(settings.getString(2).contains("instance"));
                assertTrue(settings.next());
                assertEquals("ttl_days", settings.getString(1));
                assertTrue(settings.getString(2).contains("7"));
            }
        }
    }

    private static void seedWorkspace(UUID workspace) {
        adminJdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "scratchpad-" + workspace);
    }

    private static void setPrincipal(Connection connection, String principalType, UUID principalId,
                                     boolean adminRead) throws SQLException {
        try (PreparedStatement configure = connection.prepareStatement(
                "SELECT set_config('app.principal_type', ?, true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', ?, true)")) {
            configure.setString(1, principalType);
            configure.setString(2, principalId.toString());
            configure.setString(3, adminRead ? "on" : "off");
            configure.execute();
        }
    }

    private static void insert(Connection connection, UUID note, UUID owner, UUID workspace)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO scratchpad_notes (id, owner_principal_type, owner_principal_id,"
                        + " home_scope, context_workspace_id, title, body, expires_at)"
                        + " VALUES (?, 'user', ?, 'instance', ?, 'title', 'body',"
                        + " now() + interval '30 days')")) {
            insert.setObject(1, note);
            insert.setObject(2, owner);
            insert.setObject(3, workspace);
            insert.executeUpdate();
        }
    }

    private static int countVisible(Connection connection, UUID note) throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM scratchpad_notes WHERE id = ?")) {
            count.setObject(1, note);
            try (ResultSet row = count.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }
}
