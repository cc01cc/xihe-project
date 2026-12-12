package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration must upgrade a database that already holds join rows without losing them.
 *
 * <p>The test stops at the older schema version, seeds a valid join row, then migrates to head.
 * That is the only way to prove the nullable columns are actually nullable for existing rows and
 * that the CHECK constraints do not reject history.</p>
 */
class ChatRunChildJoinMigrationTest {

    private static final TestDatabaseProvider.DatabaseRef DATABASE =
            TestDatabaseProvider.emptyDatabase("spawn_join_v3");
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID BRANCH_ID = UUID.randomUUID();
    private static final UUID PARENT_RUN_ID = UUID.randomUUID();
    private static final UUID CHILD_RUN_ID = UUID.randomUUID();
    private static final UUID TOOL_CALL_ID = UUID.randomUUID();
    private static Connection connection;

    @BeforeAll
    static void migrateV2SeedOneRowThenUpgrade() throws SQLException {
        Flyway.configure()
                .dataSource(DATABASE.jdbcUrl(), DATABASE.username(), DATABASE.password())
                .locations("classpath:db/migration")
                .target("2")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                DATABASE.jdbcUrl(), DATABASE.username(), DATABASE.password());
        execute("INSERT INTO users (id, email, password_hash, username) VALUES (?, ?, 'x', ?)",
                USER_ID, "spawn-join-v3@test.local", "spawnjoinv3");
        execute("INSERT INTO workspaces (id, name) VALUES (?, 'spawn join v3')", WORKSPACE_ID);
        execute("INSERT INTO sessions (id, workspace_id, user_id, config_snapshot) "
                + "VALUES (?, ?, ?, '{}'::jsonb)", SESSION_ID, WORKSPACE_ID, USER_ID);
        execute("INSERT INTO session_branches (id, session_id) VALUES (?, ?)", BRANCH_ID, SESSION_ID);
        insertRun(PARENT_RUN_ID, "user_submission", "running");
        insertRun(CHILD_RUN_ID, "spawn", "accepted");
        execute("INSERT INTO chat_run_child_joins "
                        + "(workspace_id, parent_run_id, child_run_id, tool_call_id, state) "
                        + "VALUES (?, ?, ?, ?, 'waiting')",
                WORKSPACE_ID, PARENT_RUN_ID, CHILD_RUN_ID, TOOL_CALL_ID);

        Flyway.configure()
                .dataSource(DATABASE.jdbcUrl(), DATABASE.username(), DATABASE.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @BeforeEach
    void resetSeededJoin() throws SQLException {
        execute("UPDATE chat_run_child_joins SET state = 'waiting', terminal_status = NULL, "
                + "joined_at = NULL, child_summary = NULL, child_error_code = NULL, "
                + "child_terminal_state = NULL, child_summary_truncated = false "
                + "WHERE child_run_id = ?", CHILD_RUN_ID);
    }

    @Test
    void oldJoinRowSurvivesWithNullResultColumns() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT child_summary, child_error_code, child_terminal_state, child_summary_truncated "
                        + "FROM chat_run_child_joins WHERE child_run_id = ?")) {
            statement.setObject(1, CHILD_RUN_ID);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertNull(result.getString("child_summary"));
                assertNull(result.getString("child_error_code"));
                assertNull(result.getString("child_terminal_state"));
                assertEquals(false, result.getBoolean("child_summary_truncated"));
            }
        }
        assertEquals(1, scalarInt("SELECT count(*) FROM flyway_schema_history "
                + "WHERE version = '3' AND success = true"));
    }

    @Test
    void newConstraintsAndIndexArePresent() throws SQLException {
        assertEquals(3, scalarInt("SELECT count(*) FROM pg_constraint WHERE conname IN ("
                + "'ck_chat_run_child_joins_child_terminal_state',"
                + "'ck_chat_run_child_joins_child_summary_length',"
                + "'ck_chat_run_child_joins_child_error_code_length')"));
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes "
                + "WHERE tablename = 'chat_run_child_joins' "
                + "AND indexname = 'idx_chat_run_child_joins_parent_waiting'"));

        assertThrows(SQLException.class, () -> execute(
                "UPDATE chat_run_child_joins SET child_terminal_state = 'not_a_state' "
                        + "WHERE child_run_id = ?", CHILD_RUN_ID));
        assertThrows(SQLException.class, () -> execute(
                "UPDATE chat_run_child_joins SET child_summary = ? WHERE child_run_id = ?",
                "x".repeat(4001), CHILD_RUN_ID));
        assertThrows(SQLException.class, () -> execute(
                "UPDATE chat_run_child_joins SET child_error_code = ? WHERE child_run_id = ?",
                "E".repeat(65), CHILD_RUN_ID));
    }

    @Test
    void terminalStateAndSummaryWithinBoundsAreAccepted() throws SQLException {
        execute("UPDATE chat_run_child_joins SET state = 'joined', terminal_status = 'succeeded', "
                        + "joined_at = now(), child_terminal_state = 'succeeded', child_summary = ?, "
                        + "child_error_code = 'RUN_BUDGET_EXHAUSTED', child_summary_truncated = true "
                        + "WHERE child_run_id = ?",
                "s".repeat(4000), CHILD_RUN_ID);
        assertEquals("succeeded", scalarString(
                "SELECT child_terminal_state FROM chat_run_child_joins WHERE child_run_id = '"
                        + CHILD_RUN_ID + "'"));
        assertEquals(4000, scalarInt(
                "SELECT char_length(child_summary) FROM chat_run_child_joins WHERE child_run_id = '"
                        + CHILD_RUN_ID + "'"));
    }

    private static void insertRun(UUID runId, String origin, String status) throws SQLException {
        execute("INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                        + "request_hash, status, origin, branch_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                runId, SESSION_ID, USER_ID, WORKSPACE_ID, "idem-" + runId, "hash-" + runId,
                status, origin, BRANCH_ID);
    }

    private static void execute(String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getInt(1);
        }
    }

    private static String scalarString(String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getString(1);
        }
    }
}
