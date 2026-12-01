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
        execute("INSERT INTO terminal_sandboxes (id, terminal_id, sandbox_id,"
                + " ephemeral_workspace_path, workspace_id, user_id, agent_user_name,"
                + " agent_user_sid, status, started_at)"
                + " VALUES ('" + terminalRow + "', 'term-1', 'iso:1', 'C:/staging/iso:1', '"
                + WORKSPACE_ID + "', '" + USER_ID + "', 'mxc-agent-1', 'S-1-5-21-1',"
                + " 'active', NOW())");
        assertEquals("active", text("SELECT status FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"));
        assertEquals("mxc-agent-1", text("SELECT agent_user_name FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"), "the OS agent user is recorded as an opaque fact");
        assertEquals(null, text("SELECT released_at FROM terminal_sandboxes WHERE id = '"
                + terminalRow + "'"));
        assertThrows(SQLException.class,
                () -> execute("UPDATE terminal_sandboxes SET status = 'orphaned' WHERE id = '"
                        + terminalRow + "'"));
        assertThrows(SQLException.class,
                () -> execute("INSERT INTO terminal_sandboxes (id, terminal_id, sandbox_id,"
                        + " ephemeral_workspace_path, workspace_id, user_id, status, started_at)"
                        + " VALUES ('" + UUID.randomUUID() + "', 'term-1', 'iso:2',"
                        + " 'C:/staging/iso:2', '" + WORKSPACE_ID + "', '" + USER_ID
                        + "', 'active', NOW())"));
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
