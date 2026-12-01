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

/** task-1726 (V233): the CP terminal registry mirrors lifecycle without mapping identities. */
class TerminalSandboxMigrationTest {

    private static Connection connection;
    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID INVOCATION_ID = UUID.randomUUID();
    private static final UUID RUN_ID = UUID.randomUUID();

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        TestDatabaseProvider.DatabaseRef postgres =
                TestDatabaseProvider.emptyDatabase("task1726_terminals");
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + USER_ID
                + "', 'task1726@test.local', 'x', 'task1726')");
        execute("INSERT INTO workspaces (id, name, host_path) VALUES ('" + WORKSPACE_ID
                + "', 'task-1726', 'H:/zeotmp/task-1726/ws')");
    }

    @Test
    void terminalStatusIsConstrainedAndIdentityStaysOpaque() throws SQLException {
        UUID terminalRow = UUID.randomUUID();
        execute("INSERT INTO terminal_sandboxes (id, invocation_id, run_id, workspace_id,"
                + " user_id, status, started_at)"
                + " VALUES ('" + terminalRow + "', '" + INVOCATION_ID + "', '" + RUN_ID + "', '"
                + WORKSPACE_ID + "', '" + USER_ID + "', 'pending', NOW())");
        assertEquals("pending", text("SELECT status FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"));
        execute("UPDATE terminal_sandboxes SET terminal_id = 'term-1', sandbox_id = 'iso:1',"
                + " ephemeral_workspace_path = 'C:/staging/iso:1', agent_user_name = 'mxc-agent-1',"
                + " agent_user_sid = 'S-1-5-21-1', status = 'active' WHERE id = '"
                + terminalRow + "'");
        assertEquals("mxc-agent-1", text("SELECT agent_user_name FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"), "the OS agent user is recorded as an opaque fact");
        assertEquals(null, text("SELECT released_at FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"));
        execute("UPDATE terminal_sandboxes SET status = 'released', release_reason = 'TERMINAL_CLOSE',"
                + " released_at = NOW() WHERE id = '" + terminalRow + "'");
        assertEquals("released", text("SELECT status FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"));
        assertThrows(SQLException.class,
                () -> execute("UPDATE terminal_sandboxes SET status = 'bogus' WHERE id = '"
                        + terminalRow + "'"));
        assertThrows(SQLException.class,
                () -> execute("INSERT INTO terminal_sandboxes (id, invocation_id, run_id,"
                        + " workspace_id, user_id, status, started_at)"
                        + " VALUES ('" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', '"
                        + RUN_ID + "', '" + WORKSPACE_ID + "', '" + USER_ID
                        + "', 'pending', NOW())"));
        assertThrows(SQLException.class,
                () -> execute("INSERT INTO terminal_sandboxes (id, invocation_id, run_id,"
                        + " workspace_id, user_id, status, started_at)"
                        + " VALUES ('" + UUID.randomUUID() + "', '" + INVOCATION_ID + "', '"
                        + UUID.randomUUID() + "', '" + WORKSPACE_ID + "', '" + USER_ID
                        + "', 'pending', NOW())"));
        UUID orphaned = UUID.randomUUID();
        execute("INSERT INTO terminal_sandboxes (id, invocation_id, run_id, workspace_id,"
                + " user_id, status, status_reason, started_at, failed_at)"
                + " VALUES ('" + orphaned + "', '" + UUID.randomUUID() + "', '"
                + UUID.randomUUID() + "', '" + WORKSPACE_ID + "', '" + USER_ID
                + "', 'orphaned', 'WORKSPACE_DELETED', NOW(), NOW())");
        assertEquals("orphaned", text("SELECT status FROM terminal_sandboxes WHERE id = '"
                + orphaned + "'"));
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
