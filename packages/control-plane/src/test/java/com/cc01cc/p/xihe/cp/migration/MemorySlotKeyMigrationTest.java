package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-1917 / V281: the semantic slot key and its one-live-row index.
 *
 * <p>The migration is additive only: a NULL slot_key row keeps the V269 content-only dedupe, and
 * the index releases a slot for an invalidated/superseded row while keeping {@code stale} inside
 * it. CONFLICT members are excluded from the index so both can stay active.</p>
 */
@Testcontainers
class MemorySlotKeyMigrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v281")
            .withUsername("test")
            .withPassword("test")
            .withLabels(TestContainerLabels.runId());

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID PRINCIPAL_ID = UUID.randomUUID();
    private static final UUID CONFLICT_GROUP = UUID.randomUUID();

    private static Connection connection;

    @BeforeAll
    static void migrateAndSeedFixtures() throws SQLException {
        String url = postgres.getJdbcUrl();
        Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword())
                .load().migrate();
        connection = DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
        execute("INSERT INTO users (id, email, password_hash, username, status, deleted_at) VALUES ('"
                + USER_ID + "', 'task1917-slot@test.local', 'x', 'task1917slot', 'ACTIVE', NULL)");
        execute("INSERT INTO workspaces (id, name) VALUES ('" + WORKSPACE_ID + "', 'v281-slot-ws')");
        execute("INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id) "
                + "VALUES ('" + PRINCIPAL_ID + "', 'v281 slot principal', '" + USER_ID
                + "', '" + USER_ID + "')");
    }

    @BeforeEach
    void clearMemories() throws SQLException {
        execute("DELETE FROM memory_refs");
        execute("DELETE FROM memories");
    }

    @Test
    void slotColumnAndIndexesExist() throws SQLException {
        List<String> columns = queryStrings("SELECT column_name FROM information_schema.columns "
                + "WHERE table_name = 'memories' AND column_name = 'slot_key'");
        assertEquals(List.of("slot_key"), columns);
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'uq_memories_agent_slot' "
                + "AND indexdef LIKE '%(principal_id, slot_key)%' "
                + "AND indexdef LIKE '%owner_kind%' "
                + "AND indexdef LIKE '%deleted_at IS NULL%' "
                + "AND indexdef LIKE '%invalidated%' "
                + "AND indexdef LIKE '%superseded%' "
                + "AND indexdef LIKE '%conflict_group_id IS NULL%'"));
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'uq_memories_agent_user_slot' "
                + "AND indexdef LIKE '%(principal_id, subject_user_id, slot_key)%'"));
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'uq_memories_user_slot' AND indexdef LIKE '%(user_id, slot_key)%'"));
    }

    @Test
    void nullSlotRowsKeepTheOldSemanticsAndTheIndexDoesNotParticipate() throws SQLException {
        insertAgent("null-slot-a", null, "active", null, "a".repeat(64));
        insertAgent("null-slot-b", null, "active", null, "b".repeat(64));
        assertEquals(2, scalarInt("SELECT count(*) FROM memories WHERE slot_key IS NULL"));
        assertEquals(0, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'uq_memories_agent_slot' AND indexdef LIKE '%slot_key%' "
                + "AND indexdef NOT LIKE '%slot_key IS NOT NULL%'"));
    }

    @Test
    void oneLiveRowPerSlotAndTheTerminalStatesReleaseIt() throws SQLException {
        insertAgent("first", "deploy-window", "active", null, "a".repeat(64));
        assertThrows(SQLException.class,
                () -> insertAgent("second", "deploy-window", "active", null, "b".repeat(64)),
                "a second live row in the same owner slot must collide");

        execute("UPDATE memories SET lifecycle_state = 'superseded' WHERE content = 'first'");
        insertAgent("second", "deploy-window", "active", null, "b".repeat(64));
        assertEquals(1, scalarInt("SELECT count(*) FROM memories WHERE slot_key = 'deploy-window' "
                + "AND lifecycle_state = 'active'"));

        assertThrows(SQLException.class,
                () -> insertAgent("stale", "deploy-window", "stale", null, "c".repeat(64)),
                "stale stays inside the slot key until it is explicitly released");
    }

    @Test
    void conflictMembersAreExcludedFromTheOneLiveRowIndex() throws SQLException {
        insertAgent("conflict-a", "deploy-window", "active", CONFLICT_GROUP, "a".repeat(64));
        insertAgent("conflict-b", "deploy-window", "active", CONFLICT_GROUP, "b".repeat(64));
        assertEquals(2, scalarInt("SELECT count(*) FROM memories WHERE slot_key = 'deploy-window' "
                + "AND conflict_group_id IS NOT NULL AND lifecycle_state = 'active'"));

        // One non-conflict row may join an existing conflict group's slot (the group members are
        // outside the index), but a second non-conflict row then collides with it.
        insertAgent("plain", "deploy-window", "active", null, "c".repeat(64));
        assertThrows(SQLException.class,
                () -> insertAgent("third", "deploy-window", "active", null, "d".repeat(64)),
                "two non-conflict live rows in one slot must collide");
    }

    @Test
    void slotsArePerOwnerAndDoNotCrossPrincipals() throws SQLException {
        UUID otherPrincipal = UUID.randomUUID();
        execute("INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id) "
                + "VALUES ('" + otherPrincipal + "', 'other slot principal', '" + USER_ID
                + "', '" + USER_ID + "')");
        insertAgent("mine", "shared-slot", "active", null, "a".repeat(64));
        execute("INSERT INTO memories (owner_kind, principal_id, content, content_sha256, origin,"
                + " source_ref, lifecycle_state, slot_key) VALUES ('agent', '" + otherPrincipal
                + "', 'theirs', '" + "b".repeat(64) + "', 'ui', 'user-2', 'active', 'shared-slot')");
        assertEquals(2, scalarInt("SELECT count(*) FROM memories WHERE slot_key = 'shared-slot'"));
    }

    @Test
    void blankSlotKeysAreRejected() throws SQLException {
        assertThrows(SQLException.class,
                () -> execute("UPDATE memories SET slot_key = '   ' WHERE id = '"
                        + insertAgent("blank", null, "active", null, "a".repeat(64) + "'")));
    }

    private static UUID insertAgent(String content, String slotKey, String state,
                                    UUID conflictGroup, String hash) throws SQLException {
        UUID id = UUID.randomUUID();
        execute("INSERT INTO memories (id, owner_kind, principal_id, content, content_sha256,"
                + " origin, source_ref, lifecycle_state, slot_key, conflict_group_id) VALUES ('"
                + id + "', 'agent', '" + PRINCIPAL_ID + "', '" + content + "', '" + hash + "',"
                + " 'ui', 'user-1', '" + state + "', "
                + (slotKey == null ? "NULL" : "'" + slotKey + "'") + ", "
                + (conflictGroup == null ? "NULL" : "'" + conflictGroup + "'") + ")");
        return id;
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }

    private static List<String> queryStrings(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            List<String> values = new java.util.ArrayList<>();
            while (result.next()) {
                values.add(result.getString(1));
            }
            return values;
        }
    }
}
