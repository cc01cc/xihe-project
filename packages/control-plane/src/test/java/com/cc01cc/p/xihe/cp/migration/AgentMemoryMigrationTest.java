package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1916 / task-2005 (V267): the unified {@code memories} table and its {@code memory_refs} child.
 *
 * <p>The DDL is the contract, so ownership CHECKs, dedupe keys, injection indexes, refs FK/indexes and
 * the legacy row mapping are asserted against a real PostgreSQL rather than trusted from review.</p>
 *
 * <p>Legacy semantics stay intact: passive origins are candidates only; pinning is {@code ui|cli}
 * only and requires an active row; content/hash bounds are mechanical; {@code agent_memories} is gone.
 * A pre-V267 row must be readable as {@code owner_kind=agent} with the same identity, content hash,
 * origin, source_ref, lifecycle state and soft-delete timestamp.</p>
 */
@Testcontainers
class AgentMemoryMigrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v267")
            .withUsername("test")
            .withPassword("test")
            // task-104 债②：CP 测试容器带本轮 run id（缺省无标签）。
            .withLabels(TestContainerLabels.runId());

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID PRINCIPAL_ID = UUID.randomUUID();
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);

    private static Connection connection;

    /** Every test starts from an empty table: they all reuse the same fixture scope and hashes. */
    @org.junit.jupiter.api.BeforeEach
    void clearMemories() throws SQLException {
        execute("DELETE FROM memory_refs");
        execute("DELETE FROM memories");
    }

    @BeforeAll
    static void migrateAndSeedFixtures() throws SQLException {
        String url = postgres.getJdbcUrl();
        Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword()).load().migrate();
        connection = DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
        execute("INSERT INTO users (id, email, password_hash, username, status, deleted_at) VALUES ('"
                + USER_ID + "', 'plan0629-memory@test.local', 'x', 'plan0629memory', 'ACTIVE', NULL)");
        execute("INSERT INTO workspaces (id, name) VALUES ('" + WORKSPACE_ID + "', 'v99-memory-ws')");
        execute("INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id) "
                + "VALUES ('" + PRINCIPAL_ID + "', 'v99 memory principal', '" + USER_ID
                + "', '" + USER_ID + "')");
    }

    @Test
    void tableHasTheV267ColumnsAndLegacyTableIsGone() throws SQLException {
        List<String> columns = queryStrings("SELECT column_name FROM information_schema.columns "
                + "WHERE table_name = 'memories' ORDER BY column_name");
        assertTrue(columns.containsAll(List.of("id", "owner_kind", "user_id", "principal_id",
                "subject_user_id", "content", "content_sha256", "origin", "source_ref",
                "lifecycle_state", "pinned", "pinned_by", "importance", "confidence",
                "conflict_group_id", "supersedes_memory_id", "token_budget",
                "created_at", "updated_at", "deleted_at")), columns.toString());
        // workspace remains authorization context only; V107 never put it back into the storage key.
        assertFalse(columns.contains("workspace_id"),
                "workspace_id must stay out of memories (authorization context is not a data key): " + columns);
        assertFalse(columns.contains("type"), "V106 drops agent_memories.type: " + columns);

        assertEquals(0, scalarInt("SELECT count(*) FROM information_schema.tables "
                + "WHERE table_schema = 'public' AND table_name = 'agent_memories'"),
                "V267 retires the legacy table in the same migration");

        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'uq_memories_agent_dedupe' "
                + "AND indexdef LIKE '%(principal_id, content_sha256)%' "
                + "AND indexdef LIKE '%owner_kind%' "
                + "AND indexdef LIKE '%deleted_at IS NULL%' "
                + "AND indexdef NOT LIKE '%workspace_id%'"),
                "the agent dedupe key is live-only, principal-scoped, and has no workspace");
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memories' "
                + "AND indexname = 'ix_memories_agent_active_injection' "
                + "AND indexdef LIKE '%(principal_id, pinned DESC, updated_at DESC)%' "
                + "AND indexdef LIKE '%lifecycle_state%' "
                + "AND indexdef LIKE '%deleted_at IS NULL%'"),
                "agent injection uses pinned then freshest, active-only");
    }

    @Test
    void memoryRefsHasTheForeignKeyAndLookupIndexes() throws SQLException {
        List<String> columns = queryStrings("SELECT column_name FROM information_schema.columns "
                + "WHERE table_name = 'memory_refs' ORDER BY column_name");
        assertTrue(columns.containsAll(List.of("id", "memory_id", "ref_kind", "ref_id",
                "workspace_id", "session_id", "run_id", "locator", "excerpt_hash", "created_at")),
                columns.toString());
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_constraint "
                + "WHERE conname = 'memory_refs_memory_id_fkey' AND contype = 'f'"),
                "memory_refs.memory_id must reference memories");
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memory_refs' "
                + "AND indexname = 'ix_memory_refs_memory_id'"),
                "lookup by memory must be indexed");
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_indexes WHERE tablename = 'memory_refs' "
                + "AND indexname = 'ix_memory_refs_workspace'"),
                "workspace provenance lookup must be indexed");
    }

    @Test
    void theUnifiedTableIsWritable() throws SQLException {
        assertEquals(0, scalarInt("SELECT count(*) FROM memories"));
        insertMemory(HASH_A, "ui", "user-1", "active", false, null);
        assertEquals(1, scalarInt("SELECT count(*) FROM memories"));
    }

    @Test
    void dedupeKeyIgnoresTheChannelAndRejectsASecondLiveRowWithTheSameContentHash() throws SQLException {
        // PLAN-0629 M1-5: with the type column gone, the same sentence from two different channels is
        // the same assertion — origin is provenance, not part of the identity.
        insertMemory(HASH_A, "tool", "run-1", "active", false, null);
        assertThrows(SQLException.class,
                () -> insertMemory(HASH_A, "ui", "user-2", "active", false, null),
                "the same (owner_kind, principal, content_sha256) must collide whatever the origin");

        // Soft delete removes the row from the partial unique key: the same assertion can be written again.
        execute("UPDATE memories SET deleted_at = now() WHERE content_sha256 = '" + HASH_A + "'");
        insertMemory(HASH_A, "cli", "cmd-3", "active", false, null);
        assertEquals(2, scalarInt("SELECT count(*) FROM memories WHERE content_sha256 = '" + HASH_A + "'"));
    }

    @Test
    void threeWayOwnerChecksAreMechanical() throws SQLException {
        assertThrows(SQLException.class, () -> execute("INSERT INTO memories "
                + "(owner_kind, principal_id, content, content_sha256, origin, source_ref) "
                + "VALUES ('user', '" + PRINCIPAL_ID + "', 'user shape', '" + HASH_B
                + "', 'ui', 'src')"));
        execute("INSERT INTO memories (owner_kind, user_id, content, content_sha256, origin, source_ref) "
                + "VALUES ('user', '" + USER_ID + "', 'user shape', '" + HASH_B + "', 'ui', 'src')");

        assertThrows(SQLException.class, () -> execute("INSERT INTO memories "
                + "(owner_kind, principal_id, subject_user_id, content, content_sha256, origin, source_ref) "
                + "VALUES ('agent', '" + PRINCIPAL_ID + "', '" + USER_ID + "', 'agent shape', '"
                + HASH_A + "', 'ui', 'src')"));

        assertThrows(SQLException.class, () -> execute("INSERT INTO memories "
                + "(owner_kind, user_id, principal_id, subject_user_id, content, content_sha256, origin, source_ref) "
                + "VALUES ('agent_user', '" + USER_ID + "', '" + PRINCIPAL_ID + "', '" + USER_ID
                + "', 'agent_user shape', '" + "c".repeat(64) + "', 'ui', 'src')"));
        execute("INSERT INTO memories "
                + "(owner_kind, principal_id, subject_user_id, content, content_sha256, origin, source_ref) "
                + "VALUES ('agent_user', '" + PRINCIPAL_ID + "', '" + USER_ID
                + "', 'agent_user shape', '" + "d".repeat(64) + "', 'ui', 'src')");

        assertThrows(SQLException.class, () -> execute("INSERT INTO memories "
                + "(owner_kind, content, content_sha256, origin, source_ref) "
                + "VALUES ('team', 'team shape', '" + "e".repeat(64) + "', 'ui', 'src')"));
    }

    @Test
    void passiveOriginsCanOnlyBeCandidatesAndViceVersa() throws SQLException {
        // active + passive origin
        assertThrows(SQLException.class,
                () -> insertMemory(HASH_B, "passive.summary", "run-x", "active", false, null));
        // candidate + active-channel origin
        assertThrows(SQLException.class,
                () -> insertMemory(HASH_B, "tool", "run-x", "candidate", false, null));
        // candidate + passive origin is the reserved M2 shape and must be accepted
        insertMemory(HASH_B, "passive.judge", "run-x", "candidate", false, null);
        assertEquals(1, scalarInt("SELECT count(*) FROM memories WHERE lifecycle_state = 'candidate' "
                + "AND origin = 'passive.judge'"));
    }

    @Test
    void pinInvariantsAreMechanical() throws SQLException {
        UUID id = insertMemory(HASH_A, "ui", "user-1", "active", false, null);
        assertThrows(SQLException.class, () -> execute("UPDATE memories SET pinned = true WHERE id = '"
                + id + "'"));
        assertThrows(SQLException.class, () -> execute("UPDATE memories SET pinned = true, "
                + "pinned_by = 'tool' WHERE id = '" + id + "'"));
        execute("UPDATE memories SET pinned = true, pinned_by = 'ui' WHERE id = '" + id + "'");
        assertEquals(1, scalarInt("SELECT count(*) FROM memories WHERE pinned AND pinned_by = 'ui'"));
        UUID candidate = insertMemory(HASH_B, "passive.summary", "run-y", "candidate", false, null);
        assertThrows(SQLException.class, () -> execute("UPDATE memories SET pinned = true, "
                + "pinned_by = 'ui' WHERE id = '" + candidate + "'"));
    }

    @Test
    void contentAndHashBoundsAreEnforced() throws SQLException {
        UUID id = insertMemory(HASH_A, "cli", "cmd-digest", "active", false, null);
        String tooLong = "x".repeat(8001);
        assertThrows(SQLException.class, () -> execute("UPDATE memories SET content = '"
                + tooLong + "' WHERE id = '" + id + "'"), "8001 characters must be rejected");
        execute("UPDATE memories SET content = '" + "x".repeat(8000) + "' WHERE id = '" + id + "'");
        assertEquals(8000, scalarInt("SELECT length(content) FROM memories WHERE id = '" + id + "'"));

        assertThrows(SQLException.class, () -> execute("UPDATE memories SET content_sha256 = 'not-a-hash' "
                + "WHERE id = '" + id + "'"), "the hash column only accepts 64 lowercase hex characters");
        assertThrows(SQLException.class, () -> execute("UPDATE memories SET content = '   ' "
                + "WHERE id = '" + id + "'"), "blank content must be rejected");
    }

    @Test
    void aPreV267RowIsReadableAsAnAgentOwner() throws SQLException {
        // Flyway here targets HEAD, so run V267 a second time over a database stopped at V266.
        String upgradeDb = "xihe_cp_memory_upgrade";
        String adminUrl = postgres.getJdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        String upgradeUrl = adminUrl.replace("/" + postgres.getDatabaseName(), "/" + upgradeDb);
        Flyway.configure().dataSource(upgradeUrl, postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("266"))
                .load().migrate();

        UUID legacyId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            execute(c, "INSERT INTO users (id, email, password_hash, username, status, deleted_at) VALUES ('"
                    + USER_ID + "', 'v267-memory@test.local', 'x', 'v267memory', 'ACTIVE', NULL)");
            execute(c, "INSERT INTO agent_principals (id, name, created_by_user_id, "
                    + "agent_owner_user_id) VALUES ('" + PRINCIPAL_ID
                    + "', 'v267 memory principal', '" + USER_ID + "', '" + USER_ID + "')");
            execute(c, "INSERT INTO agent_memories (id, principal_id, content, content_sha256, origin, "
                    + "source_ref, status, pinned, pinned_by, deleted_at) VALUES ('" + legacyId
                    + "', '" + PRINCIPAL_ID + "', 'legacy assertion', '" + HASH_A
                    + "', 'ui', 'user-7', 'active', false, NULL, NULL)");
        }

        Flyway.configure().dataSource(upgradeUrl, postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM memories WHERE id = '" + legacyId
                    + "' AND owner_kind = 'agent' AND principal_id = '" + PRINCIPAL_ID
                    + "' AND content = 'legacy assertion' AND content_sha256 = '" + HASH_A
                    + "' AND origin = 'ui' AND source_ref = 'user-7' "
                    + "AND lifecycle_state = 'active' AND deleted_at IS NULL"),
                    "the legacy principal row must map to owner_kind=agent without losing provenance");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM information_schema.tables "
                    + "WHERE table_schema = 'public' AND table_name = 'agent_memories'"),
                    "the old table must be gone after the upgrade");
        }
    }

    // ---------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------

    private static UUID insertMemory(String hash, String origin, String sourceRef,
                                     String status, boolean pinned, String pinnedBy) throws SQLException {
        UUID id = UUID.randomUUID();
        execute("INSERT INTO memories (id, owner_kind, principal_id, content, content_sha256,"
                + " origin, source_ref, lifecycle_state, pinned, pinned_by) VALUES ('" + id
                + "', 'agent', '" + PRINCIPAL_ID
                + "', 'assertion " + id + "', '" + hash + "', '"
                + origin + "', '" + sourceRef + "', '" + status + "', " + pinned + ", "
                + (pinnedBy == null ? "NULL" : "'" + pinnedBy + "'") + ")");
        return id;
    }

    private static void execute(String sql) throws SQLException {
        execute(connection, sql);
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        return scalarInt(connection, sql);
    }

    private static int scalarInt(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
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
