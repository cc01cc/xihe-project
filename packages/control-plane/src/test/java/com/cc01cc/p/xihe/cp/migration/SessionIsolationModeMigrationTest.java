package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-1723 (V232): D-1982's default and check constraints on a fresh database.
 *
 * <p>The priority assertion is the DEFAULT, not the column's existence: every existing Session
 * must keep the pre-D-1982 whole-workspace behaviour. The negative controls prove the CHECK
 * constraints are live; an unconstrained text column would silently accept a third mode.</p>
 */
class SessionIsolationModeMigrationTest {

    private static TestDatabaseProvider.DatabaseRef postgres;
    private static Connection connection;
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID WORKSPACE_ID = UUID.randomUUID();

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        postgres = TestDatabaseProvider.emptyDatabase("task1723_isolation");
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_ID
                + "', 'task1723@test.local', 'x', 'task1723')");
        execute("INSERT INTO workspaces (id, name, host_path) VALUES ('" + WORKSPACE_ID
                + "', 'task-1723', 'H:/zeotmp/task-1723/ws')");
    }

    @Test
    void existingSessionsDefaultToWorkspace() throws SQLException {
        UUID sessionId = UUID.randomUUID();
        execute("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                + " VALUES ('" + sessionId + "', '" + WORKSPACE_ID + "', '" + USER_ID
                + "', 'default', '{}'::jsonb)");
        assertEquals("workspace", text("SELECT isolation_mode FROM sessions WHERE id = '"
                + sessionId + "'"), "pre-D-1982 sessions must keep whole-workspace behaviour");
    }

    @Test
    void isolationModeCheckRejectsUnknownValues() throws SQLException {
        UUID sessionId = UUID.randomUUID();
        execute("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot, isolation_mode)"
                + " VALUES ('" + sessionId + "', '" + WORKSPACE_ID + "', '" + USER_ID
                + "', 'check', '{}'::jsonb, 'workspace')");
        assertThrows(SQLException.class,
                () -> execute("UPDATE sessions SET isolation_mode = 'other' WHERE id = '"
                        + sessionId + "'"));
        assertThrows(SQLException.class,
                () -> execute("UPDATE sessions SET isolation_mode = NULL WHERE id = '"
                        + sessionId + "'"));
    }

    @Test
    void workspaceAndRootAccessAreConstrainedAndDefaultWrite() throws SQLException {
        assertEquals("write", text("SELECT access FROM workspaces WHERE id = '" + WORKSPACE_ID + "'"));
        UUID rootId = UUID.randomUUID();
        execute("INSERT INTO workspace_roots (id, workspace_id, position, host_path, created_by)"
                + " VALUES ('" + rootId + "', '" + WORKSPACE_ID + "', 1, 'H:/zeotmp/task-1723/extra',"
                + " 'user:" + USER_ID + "')");
        assertEquals("write", text("SELECT access FROM workspace_roots WHERE id = '" + rootId + "'"));
        assertThrows(SQLException.class,
                () -> execute("UPDATE workspace_roots SET access = 'exec' WHERE id = '" + rootId + "'"));
        assertThrows(SQLException.class,
                () -> execute("UPDATE workspaces SET access = 'exec' WHERE id = '" + WORKSPACE_ID + "'"));
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String text(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
