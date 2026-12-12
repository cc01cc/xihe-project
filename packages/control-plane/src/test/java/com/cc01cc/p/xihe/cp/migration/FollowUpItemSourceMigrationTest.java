package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.support.SessionConfigSnapshotFixtures;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FollowUpItemSourceMigrationTest {
    private static TestDatabaseProvider.DatabaseRef postgres;
    private static Connection connection;
    private String sessionId;
    @BeforeAll
    static void migrateToHeadOnAnEmptyDatabase() throws SQLException {
        postgres = TestDatabaseProvider.emptyDatabase("task188_follow_up_source");
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
    }
    @AfterAll
    static void close() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }
    @BeforeEach
    void startFromAnEmptyQueue() throws SQLException {
        execute("DELETE FROM session_follow_up_items");
        sessionId = seedSession();
    }
    private String seedSession() throws SQLException {
        String userId = UUID.randomUUID().toString();
        String workspaceId = UUID.randomUUID().toString();
        String id = UUID.randomUUID().toString();
        String username = "u" + userId.replaceAll("-", "").substring(0, 12);
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId + "', '"
                + userId + "@example.test', 'x', '" + username + "')");
        execute("INSERT INTO workspaces (id, name) VALUES ('" + workspaceId + "', 'fixture ws')");
        execute("INSERT INTO sessions (id, user_id, workspace_id, title, config_snapshot)"
                + " VALUES ('" + id + "', '" + userId + "', '" + workspaceId
                + "', 'fixture session', '" + SessionConfigSnapshotFixtures.minimalJsonLiteral()
                + "'::jsonb)");
        return id;
    }
    @Test
    void bothColumnsExistAndAreNullable() throws SQLException {
        assertEquals("character varying", text("SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items' AND column_name = 'source_kind'"));
        assertEquals("uuid", text("SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items'"
                + " AND column_name = 'from_session_id'"));
        assertEquals("YES", text("SELECT is_nullable FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items' AND column_name = 'source_kind'"));
        assertEquals("YES", text("SELECT is_nullable FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items' AND column_name = 'from_session_id'"));
        assertEquals("integer", text("SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items'"
                + " AND column_name = 'expected_revision'"));
        assertEquals("YES", text("SELECT is_nullable FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items'"
                + " AND column_name = 'expected_revision'"));
    }
    @Test
    void noDefaultIsStampedOnTheNewColumn() throws SQLException {
        assertEquals(null, text("SELECT column_default FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items' AND column_name = 'source_kind'"),
                "NULL means 'no attribution', not 'human' — a default would rewrite history");
    }
    @Test
    void anAgentSteerWithoutASourceSessionIsRefused() throws SQLException {
        SQLException refused = assertThrows(SQLException.class,
                () -> insert("agent_steer", null));
        assertEquals("23514", refused.getSQLState(), "implication CHECK violation");
    }
    @Test
    void anAgentSteerWithASourceSessionAndAPlainNullHumanRowAreBothAccepted() throws SQLException {
        insert("agent_steer", UUID.randomUUID().toString());
        execute("DELETE FROM session_follow_up_items");
        insert(null, null);
        execute("DELETE FROM session_follow_up_items");
        insert("human", null);
    }
    @Test
    void aHumanRowMayCarryASourceSessionBecauseTheCheckIsAnImplication() throws SQLException {
        insert("human", UUID.randomUUID().toString());
    }
    @Test
    void aNegativeExpectedRevisionIsRefusedButZeroIsAccepted() throws SQLException {
        insertWithExpectedRevision(0);
        execute("DELETE FROM session_follow_up_items");
        SQLException refused = assertThrows(SQLException.class,
                () -> insertWithExpectedRevision(-1));
        assertEquals("23514", refused.getSQLState());
    }
    @Test
    void anUnknownAttributionValueIsRefused() throws SQLException {
        SQLException refused = assertThrows(SQLException.class, () -> insert("steer", null));
        assertEquals("23514", refused.getSQLState(), "closed vocabulary");
    }
    @Test
    void theExistingFifoShapeAndVocabularyAreUnchanged() throws SQLException {
        for (String status : new String[] {"queued", "paused", "admitted", "completed", "withdrawn"}) {
            insertWithStatus(status);
            execute("DELETE FROM session_follow_up_items");
        }
        SQLException refused = assertThrows(SQLException.class, () -> insertWithStatus("sideways"));
        assertEquals("23514", refused.getSQLState());
        assertNotNull(text("SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'session_follow_up_items' AND column_name = 'queue_sequence'"),
                "V49's queue_sequence survived the ALTER");
    }
    private void insert(String sourceKind, String fromSession) throws SQLException {
        insertWithStatusAndAttribution("queued", sourceKind, fromSession, null);
    }
    private void insertWithExpectedRevision(Integer expectedRevision) throws SQLException {
        insertWithStatusAndAttribution("queued", "agent_steer", sessionId, expectedRevision);
    }
    private void insertWithStatus(String status) throws SQLException {
        insertWithStatusAndAttribution(status, null, null, null);
    }
    private void insertWithStatusAndAttribution(String status, String sourceKind,
                                                String fromSession, Integer expectedRevision)
            throws SQLException {
        execute("INSERT INTO session_follow_up_items (id, session_id, queue_sequence,"
                + " idempotency_key, request_hash, branch_id, status, source_kind, from_session_id,"
                + " expected_revision)"
                + " VALUES (gen_random_uuid(), '" + sessionId + "', 1, 'key-" + UUID.randomUUID()
                + "', 'hash', gen_random_uuid(), '" + status + "', "
                + (sourceKind == null ? "NULL" : "'" + sourceKind + "'") + ", "
                + (fromSession == null ? "NULL" : "'" + fromSession + "'") + ", "
                + (expectedRevision == null ? "NULL" : expectedRevision.toString()) + ")");
    }
    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
    private String text(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }
}
