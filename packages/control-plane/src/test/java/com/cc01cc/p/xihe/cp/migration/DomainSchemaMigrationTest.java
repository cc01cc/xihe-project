package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DomainSchemaMigrationTest {
    /** PLAN-eff/task-13 M1（A1）/ task-18：库由 JVM 单例容器下发（模板克隆，HEAD schema）；本类 Flyway 到 HEAD 仅兜底。 */
    static TestDatabaseProvider.DatabaseRef postgres = TestDatabaseProvider.migratedDatabase("domain_schema");

    private static Connection connection;

    @BeforeAll
    static void applyMigrationsOnFreshDatabase() throws SQLException {
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
    }

    private static int scalarInt(String sql) throws SQLException {
        return scalarInt(connection, sql);
    }

    private static int scalarInt(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static String scalarString(String sql) throws SQLException {
        return scalarString(connection, sql);
    }

    private static String scalarString(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static String sha256Hex(String value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(digest);
    }

    private static boolean hasCauseMessage(Throwable failure, String expected) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(expected)) {
                return true;
            }
        }
        return false;
    }

    private static void executeUpdate(String sql) throws SQLException {
        executeUpdate(connection, sql);
    }

    private static void executeUpdate(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.executeUpdate(sql);
        }
    }






    @Test
    void freshDatabaseAppliesAllKnownMigrationsWithoutError() throws SQLException {
        Set<String> versions = new HashSet<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT version FROM flyway_schema_history")) {
            while (rs.next()) {
                versions.add(rs.getString(1));
            }
        }
        assertTrue(versions.containsAll(Set.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "27", "28", "33", "36", "37", "38", "39", "40", "41", "42", "49", "50", "51", "52", "53", "54", "55", "56", "57", "58", "59", "60")),
                "fresh database must apply the current migration chain: " + versions);
        assertEquals(versions.size(),
                scalarInt("SELECT count(*) FROM flyway_schema_history WHERE success = true"));
    }

    @Test
    void v42AgentPrincipalSchemaAndNullableLegacySnapshotsApplied() throws SQLException {
        assertEquals("jsonb", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'agent_principals' AND column_name = 'template_snapshot'"));
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'agent_principals' AND column_name = 'template_snapshot'"),
                "legacy principals without a verifiable template source must allow a null snapshot");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'sessions' AND column_name = 'agent_principal_id'"),
                "PLAN-0689 V133: session identity lives on session_participants.PRIMARY; the column is dropped");
        assertEquals(0, scalarInt("SELECT count(*) FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = 'sessions'"
                + " AND column_name = 'agent_permissions_snapshot'"));
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'fk_sessions_agent_principal' "
                        + "AND contype = 'f'"),
                "V133 dropped sessions.agent_principal_id FK (PLAN-0689 D-54)");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'pk_workspace_agents' AND contype = 'p'"),
                "workspace agent binding must use its composite primary key");
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname IN "
                        + "('fk_workspace_agents_principal', 'fk_workspace_agents_workspace') AND contype = 'f'"),
                "workspace agent binding must retain both foreign keys");
        assertEquals("jsonb", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'workspace_agents' AND column_name = 'permissions_snapshot'"));
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'workspace_agents' AND column_name = 'permissions_snapshot'"),
                "every Workspace binding must have its own permission ceiling");
    }

    @Test
    void v37SessionProvenanceColumnsAndIndexesApplied() throws SQLException {
        for (String column : new String[]{"spawned_from_session_id", "spawned_from_run_id", "spawned_at"}) {
            assertNotNull(scalarString(
                    "SELECT column_name FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND table_name = 'sessions' "
                            + "AND column_name = '" + column + "'"),
                    "sessions." + column + " must exist after V37");
            assertEquals("YES", scalarString(
                    "SELECT is_nullable FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND table_name = 'sessions' "
                            + "AND column_name = '" + column + "'"),
                    "sessions." + column + " must remain nullable for existing sessions");
        }
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname IN ('idx_sessions_spawned_from_session', 'idx_sessions_spawned_from_run')"),
                "both provenance lookup indexes must be applied");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '37' AND success = true"),
                "V37 must be recorded as applied");
    }

    @Test
    void v267UnifiesMemoryAndRetiresAgentMemories() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '267' AND success = true"),
                "V267 must be recorded as applied on the fresh chain");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '269' AND success = true"),
                "V269 must be recorded as applied on the fresh chain");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' "
                        + "AND table_name = 'agent_memories'"),
                "V267 retires agent_memories in the same migration");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' "
                        + "AND table_name = 'memories'"),
                "V267 creates memories");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' "
                        + "AND table_name = 'memory_refs'"),
                "V267 creates memory_refs");
        for (String constraint : new String[]{"ck_memories_owner_user", "ck_memories_owner_agent",
                "ck_memories_owner_agent_user"}) {
            assertEquals(1, scalarInt("SELECT count(*) FROM pg_constraint WHERE conname = '"
                            + constraint + "' AND contype = 'c'"),
                    constraint + " must enforce the three-way ownership");
        }
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'memory_refs_memory_id_fkey' "
                        + "AND contype = 'f'"), "memory_refs must reference memories");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'ix_memory_refs_memory_id'"),
                "memory_refs must index the FK column");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'uq_memories_agent_dedupe' "
                        + "AND indexdef LIKE '%(principal_id, content_sha256)%' "
                        + "AND indexdef LIKE '%invalidated%' "
                        + "AND indexdef LIKE '%superseded%' "
                        + "AND indexdef NOT LIKE '%workspace_id%'"),
                "the agent dedupe key stays principal-scoped with no workspace");
        for (String column : new String[]{"valid_from", "valid_to", "expires_at", "decay_class",
                "last_accessed_at", "access_count", "memory_kind", "injectable"}) {
            assertEquals(1, scalarInt(
                    "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' "
                            + "AND table_name = 'memories' AND column_name = '" + column + "'"),
                    "V269 must add memories." + column);
        }
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'access_count'"),
                "access_count is NOT NULL with a zero default");
        assertEquals("0", scalarString(
                "SELECT column_default FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'access_count'"),
                "access_count default is 0");
        assertEquals("'general'::character varying", scalarString(
                "SELECT column_default FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'memory_kind'"),
                "memory_kind defaults to general, not an inferred sensitive kind");
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'memory_kind'"),
                "memory_kind is NOT NULL");
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'injectable'"),
                "injectable is NOT NULL");
        assertEquals("true", scalarString(
                "SELECT column_default FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'memories' AND column_name = 'injectable'"),
                "injectable preserves the current active-row injection semantics");
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_constraint "
                        + "WHERE conname = 'ck_memories_lifecycle_passive' AND contype = 'c'"),
                "V269 must rebuild the lifecycle CHECK under the same name");
    }

    @Test
    void v38GrantsDefaultUniquenessIsScopedToSubjectAndSource() throws SQLException {
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname IN ('idx_grants_subject', 'uq_grants_role_atom')"),
                "grant subject lookup and the per-atom role uniqueness index must be applied");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '38' AND success = true"),
                "V38 must be recorded as applied");

        // PLAN-0610 V88 retires the V38 default and V65 direct fences: after the copy the
        // per-source fences are the V87 successors (credential bindings keep the V65 semantics
        // "one row per subject").
        UUID subjectId = UUID.randomUUID();
        insertGrant("credential_binding", subjectId);
        assertThrows(SQLException.class, () -> insertGrant("credential_binding", subjectId),
                "V87 successor of V65: a subject can have only one credential_binding row");
        assertThrows(SQLException.class, () -> insertGrant("default", subjectId),
                "V88 narrows the source allow-list: default is no longer writable");
        assertThrows(SQLException.class, () -> insertGrant("direct", subjectId),
                "V88 narrows the source allow-list: direct is no longer writable");
    }

    @Test
    void v39ChatRunOriginAndSpawnEventUniquenessApplied() throws SQLException {
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'chat_runs' AND column_name = 'origin'"),
                "chat_runs.origin must be required after existing rows are backfilled");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_chat_runs_origin'"),
                "only user_submission and spawn are valid origins");
        String indexDefinition = scalarString(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'uq_chat_runs_spawn_event_idempotency'");
        assertTrue(indexDefinition.contains("user_id, idempotency_key"));
        assertTrue(indexDefinition.contains("spawn"), "spawn event uniqueness must be partial by origin");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '39' AND success = true"),
                "V39 must be recorded as applied");
    }

    /**
     * PLAN-0489 决策 #7（V59）: the relaxed ck_chat_runs_origin accepts the
     * scheduled wakeup carrier and still rejects unknown provenance values.
     */
    @Test
    void v59AllowsScheduledChatRunOriginAndRejectsUnknownOrigin() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '59' AND success = true"),
                "V59 must be recorded as applied");
        UUID userId = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId
                + "'::uuid, 'v59-" + userId + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        executeUpdate("INSERT INTO workspaces (id, name) VALUES ('" + workspaceId
                + "'::uuid, 'v59-ws')");
        executeUpdate("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) VALUES ('"
                + sessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                + "'::uuid, 'v59-session', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
        executeUpdate("INSERT INTO session_branches (id, session_id, created_at) VALUES ('" + branchId
                + "'::uuid, '" + sessionId + "'::uuid, NOW())");

        executeUpdate("INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                + "request_hash, status, origin, branch_id) VALUES ('" + UUID.randomUUID() + "'::uuid, '"
                + sessionId + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                + "'::uuid, 'v59-scheduled-run', 'v59-hash', 'accepted', 'scheduled', '"
                + branchId + "'::uuid)");
        assertThrows(SQLException.class, () -> executeUpdate(
                "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                        + "request_hash, status, origin, branch_id) VALUES ('" + UUID.randomUUID() + "'::uuid, '"
                        + sessionId + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                        + "'::uuid, 'v59-bogus-run', 'v59-hash', 'accepted', 'bogus_origin', '"
                        + branchId + "'::uuid)"),
                "the relaxed origin CHECK must still reject values outside the allowed set");
    }

    private static void insertGrant(String source, UUID subjectId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO grants (id, subject_type, subject_id, permissions, source) "
                        + "VALUES (?, 'user', ?, CAST(? AS JSONB), ?)")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, subjectId);
            statement.setString(3, "[]");
            statement.setString(4, source);
            statement.executeUpdate();
        }
    }

    @Test
    void v28LegacySnapshotRetirementApplied() throws SQLException {
        // PLAN-0357: the V4/V5 legacy snapshot objects are retired on a fresh chain.
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '28' AND success = true"),
                "V28 must be recorded as applied");
        assertNull(scalarString("SELECT to_regclass('public.workspace_snapshots')"),
                "workspace_snapshots must be dropped by V28");
        assertNull(scalarString("SELECT to_regclass('public.workspace_snapshot_files')"),
                "workspace_snapshot_files must be dropped by V28");
        for (String column : new String[]{"snapshot_id", "policy_class"}) {
            assertEquals(0, scalarInt(
                    "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' "
                            + "AND table_name = 'approval_requests' AND column_name = '" + column + "'"),
                    "legacy approval column must be removed: " + column);
        }
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_approval_requests_snapshot'"),
                "legacy approval snapshot index must be removed");
    }

    @Test
    void v9ApprovalArgumentsHashColumnApplied() throws SQLException {
        assertNotNull(scalarString(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'approval_requests' "
                        + "AND column_name = 'arguments_hash'"),
                "PLAN-292 M1: approval_requests.arguments_hash must exist for grant hash matching");
    }

    @Test
    void mcpInvocationPolicySummaryColumnApplied() throws SQLException {
        // Safe policy snapshots are MCP invocation-owned.
        assertNotNull(scalarString(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'mcp_invocations' "
                        + "AND column_name = 'policy_summary'"),
                "mcp_invocations.policy_summary must exist for the durable verdict snapshot");
        assertEquals("text", scalarString(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'mcp_invocations' "
                        + "AND column_name = 'policy_summary'"));
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '50' AND success = true"),
                "V50 must be recorded as applied");
    }

    @Test
    void v27WorkspaceSliceProjectionApplied() throws SQLException {
        // PLAN-0339 T0.4: the projection is rebuilt with slice fields and no
        // interval-model compatibility columns.
        assertNotNull(scalarString("SELECT to_regclass('public.run_checkpoints')"),
                "run_checkpoints must exist after V27");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '27' AND success = true"),
                "V27 must be recorded as applied");
        assertEquals("uuid", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'run_checkpoints' AND column_name = 'workspace_id'"));
        for (String column : new String[]{"slice_ref", "captured_at", "source_run_id", "source_session_id",
                "predecessor_ref", "changed_files", "opaque_nested_repos", "state", "unrollable_reason",
                "revert_state", "revert_ref", "revert_summary", "reverted_at", "revert_attempt_count"}) {
            assertNotNull(scalarString(
                    "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' "
                            + "AND table_name = 'run_checkpoints' AND column_name = '" + column + "'"),
                    "missing run_checkpoints column: " + column);
        }
        for (String column : new String[]{"run_id", "base_ref", "end_ref", "sealed_at",
                "sealed_with_live_jobs", "sealed_after_abnormal"}) {
            assertEquals(0, scalarInt(
                    "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' "
                            + "AND table_name = 'run_checkpoints' AND column_name = '" + column + "'"),
                    "legacy checkpoint column must be removed: " + column);
        }
        assertNotNull(scalarString(
                "SELECT conname FROM pg_constraint WHERE conname = 'uq_run_checkpoints_workspace_slice'"),
                "unique (workspace_id, slice_ref) must exist");
        // PLAN-0639 M8: the run-slice uniqueness key carries the root, so one Run can
        // hold one row per captured root (V103 replaced the pre-M8 key).
        assertNotNull(scalarString(
                "SELECT conname FROM pg_constraint "
                        + "WHERE conname = 'uq_run_checkpoints_workspace_root_source_run'"),
                "unique (workspace_id, root_id, source_run_id) must exist");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_constraint "
                        + "WHERE conname = 'uq_run_checkpoints_workspace_source_run'"),
                "the pre-M8 (workspace_id, source_run_id) key must be gone");
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'run_checkpoints' AND column_name = 'root_id'"),
                "root_id must stay NOT NULL (V76) — M8 requires every row to be root-attributed");
        assertNotNull(scalarString(
                "SELECT indexname FROM pg_indexes WHERE indexname = 'idx_run_checkpoints_workspace_state_captured'"),
                "(workspace_id, state) index must exist");
        String stateDef = scalarString(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                        + "WHERE conname = 'ck_run_checkpoints_state'");
        for (String state : new String[]{"captured", "abnormal-captured", "degraded", "expired"}) {
            assertTrue(stateDef.contains(state), "state allowlist must include " + state + ": " + stateDef);
        }
    }

    @Test
    void v27WorkspaceSliceConstraintsApply() throws SQLException {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId
                + "'::uuid, 'cp-" + userId + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        executeUpdate("INSERT INTO workspaces (id, name) VALUES ('" + workspaceId
                + "'::uuid, 'cp-ws')");

        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        executeUpdate("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) VALUES ('"
                + sessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                + "'::uuid, 'cp-session', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
        UUID checkpointId = UUID.randomUUID();
        executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, slice_ref, captured_at, source_run_id, "
                + "source_session_id, predecessor_ref, changed_files, opaque_nested_repos, state) VALUES ('"
                + checkpointId + "'::uuid, '" + workspaceId + "'::uuid, '" + runId + "', 'refs/xihe/slices/1-ab12', NOW(), '"
                + runId + "'::uuid, '" + sessionId + "'::uuid, 'refs/xihe/slices/0-cdef', '[]', '[]', 'captured')");
        assertEquals(1, scalarInt("SELECT count(*) FROM run_checkpoints WHERE source_run_id = '"
                + runId + "'::uuid"));

        SQLException duplicate = assertThrows(SQLException.class,
                () -> executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, slice_ref, state) "
                        + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + workspaceId + "'::uuid, 'root-" + UUID.randomUUID() + "', "
                        + "'refs/xihe/slices/1-ab12', 'captured')"));
        assertTrue(duplicate.getMessage().contains("uq_run_checkpoints_workspace_slice"),
                duplicate.getMessage());

        // PLAN-0639 V103: unique key extended to (workspace_id, root_id, source_run_id).
        // Same source_run_id with a DIFFERENT root_id no longer collides (multi-root run slices);
        // same (workspace, root, source_run) still rejects.
        executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, slice_ref, source_run_id, state) "
                + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + workspaceId + "'::uuid, 'root-" + UUID.randomUUID() + "', "
                + "'refs/xihe/slices/1-different', '" + runId + "'::uuid, 'captured')");

        SQLException duplicateSourceRun = assertThrows(SQLException.class,
                () -> executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, slice_ref, source_run_id, state) "
                        + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + workspaceId + "'::uuid, '" + runId + "', "
                        + "'refs/xihe/slices/1-other', '" + runId + "'::uuid, 'captured')"));
        assertTrue(duplicateSourceRun.getMessage().contains("uq_run_checkpoints_workspace_root_source_run"),
                duplicateSourceRun.getMessage());

        SQLException badState = assertThrows(SQLException.class,
                () -> executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, slice_ref, state) "
                        + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + workspaceId
                        + "'::uuid, 'root-bad', 'refs/xihe/slices/bad', 'bogus')"));
        assertTrue(badState.getMessage().contains("ck_run_checkpoints_state"), badState.getMessage());

        // degraded rows carry the frozen capture-failure reason.
        executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, state, unrollable_reason) "
                + "VALUES ('" + UUID.randomUUID() + "'::uuid, '"
                + workspaceId + "'::uuid, 'root-" + UUID.randomUUID() + "', 'degraded', 'UNAVAILABLE')");
        assertEquals(1, scalarInt("SELECT count(*) FROM run_checkpoints WHERE workspace_id = '"
                + workspaceId + "'::uuid AND state = 'degraded' AND unrollable_reason = 'UNAVAILABLE'"));

        // Slice state vocabulary accepts abnormal captures and no old interval state.
        executeUpdate("INSERT INTO run_checkpoints (id, workspace_id, root_id, state) "
                + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + workspaceId + "'::uuid, 'root-" + UUID.randomUUID() + "', 'abnormal-captured')");
        assertEquals(1, scalarInt("SELECT count(*) FROM run_checkpoints WHERE workspace_id = '"
                + workspaceId + "'::uuid AND state = 'abnormal-captured'"));

    }

    @Test
    void v8SchemaGateFixesApplied() throws SQLException {
        // PLAN-0610 W4b/V89: fk_workspaces_owner disappeared together with workspaces.owner_id.
        assertEquals(0, scalarInt("SELECT count(*) FROM pg_constraint"
                + " WHERE conname = 'fk_workspaces_owner'"),
                "V89 drops the workspace owner FK with the column");
        for (String fk : new String[]{
                "fk_sessions_user", "fk_chat_runs_user",
                "fk_context_events_user", "fk_context_projections_user",
                "fk_approval_requests_user"}) {
            assertEquals(1, scalarInt("SELECT count(*) FROM pg_constraint WHERE conname = '"
                    + fk + "' AND contype = 'f' AND confdeltype = 'a'"),
                    "FK must declare explicit NO ACTION: " + fk);
        }
        assertEquals(1, scalarInt("SELECT count(*) FROM pg_constraint WHERE conname = "
                + "'fk_files_owner' AND contype = 'f' AND confdeltype = 'r'"),
                "V239 replaces fk_files_user with fk_files_owner ON DELETE RESTRICT");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE indexname IN ("
                        + "'idx_workspace_execution_specs_workspace_generation',"
                        + "'idx_context_events_session_sequence','idx_config_lookup')"),
                "redundant indexes must be dropped by V8");
        assertNotNull(scalarString(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'config' "
                        + "AND column_name = 'created_at'"),
                "config.created_at must exist");
    }

    @Test
    void freshDatabaseDropsOperationRecordAndKeepsDomainTables() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' "
                        + "AND table_name = 'flyway_schema_history'"),
                "flyway_schema_history must record the applied chain");
        for (String table : new String[]{"users", "workspaces", "sessions", "chat_runs", "messages",
                "approval_requests", "approval_history", "mcp_invocations", "mcp_attempts",
                "mcp_dispatch_history", "workspace_jobs", "workspace_job_history",
                "run_checkpoints", "workspace_execution_specs", "context_events"}) {
            assertNotNull(scalarString("SELECT to_regclass('public." + table + "')"),
                    "missing table: " + table);
        }
        for (String table : new String[]{"ledger_operations", "operation_items", "operation_attempts",
                "operation_events", "operation_extensions", "diagnostic_artifacts"}) {
            assertNull(scalarString("SELECT to_regclass('public." + table + "')"),
                    "retired operation-record table still exists: " + table);
        }
        assertEquals(0, scalarInt("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_schema='public' AND table_name='workspace_jobs' "
                + "AND column_name='operation_item_id'"), "WorkspaceJob must not retain the operation-record anchor");
        assertNotNull(scalarString(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'approval_requests' "
                        + "AND column_name = 'grant_consumed_at'"),
                "approval grant consumption column must exist");
    }

    /**
     * PLAN-0761 (BL-555): {@code messages.reasoning} exists, is TEXT, and stays nullable —
     * pre-V150 rows carry no reasoning record and the read side omits the field rather than
     * inventing an empty thinking block.
     */
    @Test
    void v150ReasoningColumnExistsNullableAndUnbackfilled() throws SQLException {
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'messages' "
                        + "AND column_name = 'reasoning'"),
                "messages.reasoning must stay nullable (no backfill by D-215)");
        assertEquals("text", scalarString(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'messages' "
                        + "AND column_name = 'reasoning'"),
                "messages.reasoning is a plain TEXT column, not JSONB");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '150' AND success = true"),
                "V150 must be recorded as applied");
    }






    @Test
    void mcpInvocationApprovalReferenceRemainsNullableSetNullForeignKey() throws SQLException {
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema='public' "
                        + "AND table_name='mcp_invocations' AND column_name='approval_request_id'"));
        String sql = """
                SELECT conf.conrelid::regclass::text AS src_table,
                       src_att.attname AS src_col,
                       conf.confrelid::regclass::text AS ref_table,
                       ref_att.attname AS ref_col
                FROM pg_constraint conf
                JOIN pg_attribute src_att
                     ON src_att.attrelid = conf.conrelid AND src_att.attnum = ANY (conf.conkey)
                JOIN pg_attribute ref_att
                     ON ref_att.attrelid = conf.confrelid AND ref_att.attnum = ANY (conf.confkey)
                WHERE conf.conname = 'fk_mcp_invocations_approval_request'
                  AND conf.contype = 'f'
                """;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), "fk_mcp_invocations_approval_request must exist");
            assertEquals("mcp_invocations", rs.getString("src_table"));
            assertEquals("approval_request_id", rs.getString("src_col"));
            assertEquals("approval_requests", rs.getString("ref_table"));
            assertEquals("request_id", rs.getString("ref_col"));
            assertTrue(!rs.next(), "fk must map exactly one column pair");
        }
        assertEquals("n", scalarString("SELECT confdeltype FROM pg_constraint "
                + "WHERE conname='fk_mcp_invocations_approval_request'"),
                "V51 must keep ON DELETE SET NULL");
    }


    @Test
    void v57AddsApiKeyAndResetsConflictingDevelopmentConnectionData() throws SQLException {
        String upgradeDb = "xihe_cp_upgrade_v57";
        String adminUrl = postgres.jdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.username(), postgres.password());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        String upgradeUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + upgradeDb);

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("56"))
                .load()
                .migrate();

        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID chatRunId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'v57-" + userId + "@test.local', 'hash')");
            // V57 schema: owner_id is still NOT NULL here.
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                + "'::uuid, 'v57-workspace', '" + userId + "'::uuid)");
        executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('" + sessionId
                + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'v57-session')");
            executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('" + branchId
                    + "'::uuid, '" + sessionId + "'::uuid, NOW())");
            executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                    + "request_hash, status, provider_connection_id, connection_revision, origin, branch_id) VALUES ('" + chatRunId
                    + "'::uuid, '" + sessionId + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                    + "'::uuid, 'v57-submit', 'v57-hash', 'accepted', '" + connectionId + "'::uuid, 1, "
                    + "'user_submission', '" + branchId + "'::uuid)");
            executeUpdate(c, "INSERT INTO provider_connections (id, owner_type, owner_id, provider_id, label, "
                    + "encryption_key_version) VALUES ('" + connectionId + "'::uuid, 'USER', '" + userId
                    + "'::uuid::text, 'deepseek', 'old connection', 'v1')");
            executeUpdate(c, "INSERT INTO provider_connection_audit (id, provider_connection_id, owner_type, "
                    + "owner_id, provider_id, action, changed_by, credential_present, credential_last4, "
                    + "connection_revision) VALUES ('" + UUID.randomUUID() + "'::uuid, '" + connectionId
                    + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', 'CREATED', 'seed', true, "
                    + "'1234', 1)");
            executeUpdate(c, "UPDATE sessions SET provider_connection_id = '" + connectionId
                    + "'::uuid, connection_revision = 1");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM provider_connections"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM provider_connection_audit"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM sessions WHERE provider_connection_id IS NOT NULL"));
        }

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("57"))
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '57' AND success = true"), "V57 must be applied");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_connections"),
                    "conflicting development connections are reset, not mapped");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_connection_audit"),
                    "credential suffix audit history is reset");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM sessions WHERE provider_connection_id IS NOT NULL"),
                    "session pins to removed connections are cleared");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM chat_runs WHERE provider_connection_id IS NOT NULL"),
                    "run pins to removed connections are cleared");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_credential_leases"),
                    "credential leases cascade with their removed connection");
            assertEquals("NO", scalarString(c, "SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_name = 'provider_connections' AND column_name = 'connection_key'"));
            assertEquals("NO", scalarString(c, "SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_name = 'provider_connections' AND column_name = 'api_type_id'"));
            assertEquals("NO", scalarString(c, "SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_name = 'provider_connections' AND column_name = 'api_type_version'"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM pg_constraint WHERE conname = "
                    + "'uq_provider_connections_owner_provider_key' AND contype = 'u'"),
                    "new composite unique constraint must exist");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM pg_constraint WHERE conname = "
                    + "'uq_provider_connection_scope'"),
                    "provider-only unique constraint must be removed");
            // Unrelated domain rows remain.
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM users WHERE id = '" + userId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM workspaces WHERE id = '" + workspaceId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM sessions WHERE id = '" + sessionId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM chat_runs WHERE id = '" + chatRunId + "'::uuid"));
        }
    }

    @Test
    void v57FailureRollsBackAndForwardRetrySucceedsAfterRepair() throws Exception {
        String retryDb = "xihe_cp_upgrade_v57_retry";
        String adminUrl = postgres.jdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.username(), postgres.password());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + retryDb);
            statement.executeUpdate("CREATE DATABASE " + retryDb);
        }
        String retryUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + retryDb);
        Flyway.configure()
                .dataSource(retryUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("56"))
                .load()
                .migrate();

        UUID userId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                retryUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'v57retry-" + userId + "@test.local', 'hash')");
            executeUpdate(c, "INSERT INTO provider_connections (id, owner_type, owner_id, provider_id, "
                    + "label, encryption_key_version, credential_ciphertext) VALUES ('" + connectionId
                    + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', 'retry seed', 'v1', "
                    + "'v1:retry-ciphertext-not-a-real-secret')");
            // Conflict for V57's ADD COLUMN connection_key: whole migration must roll back.
            executeUpdate(c, "ALTER TABLE provider_connections ADD COLUMN connection_key VARCHAR(64)");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM provider_connections"));
        }

        Flyway failing = Flyway.configure()
                .dataSource(retryUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("57"))
                .load();
        assertThrows(Exception.class, failing::migrate);

        try (Connection c = DriverManager.getConnection(
                retryUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM provider_connections"),
                    "failed V57 must roll back its DELETE");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM pg_constraint WHERE conname = "
                    + "'uq_provider_connection_scope' AND contype = 'u'"),
                    "failed V57 must roll back its constraint drop");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_name = 'provider_connections' AND column_name = 'api_type_id'"),
                    "no partial V57 column may remain");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '57' AND success = true"));
            // PostgreSQL runs the migration inside one transaction; the failed attempt leaves no
            // partial history entry and no partial schema/data change.
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '57'"),
                    "failed transactional migration must not persist a history row");
        }

        // The schema conflict still exists, so a forward retry cannot silently succeed yet.
        Flyway blocked = Flyway.configure()
                .dataSource(retryUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("57"))
                .load();
        Exception blockedError = assertThrows(Exception.class, blocked::migrate);
        assertTrue(String.valueOf(blockedError.getMessage()).contains("connection_key")
                        || hasCauseMessage(blockedError, "connection_key"),
                "retry must still fail on the unresolved column conflict: " + blockedError.getMessage());

        try (Connection c = DriverManager.getConnection(
                retryUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "ALTER TABLE provider_connections DROP COLUMN connection_key");
        }
        Flyway retry = Flyway.configure()
                .dataSource(retryUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("57"))
                .load();
        retry.repair();
        retry.migrate();

        try (Connection c = DriverManager.getConnection(
                retryUrl, postgres.username(), postgres.password())) {
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_connections"),
                    "forward retry applies the scoped reset");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '57' AND success = true"));
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '57' AND success = false"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM users WHERE id = '" + userId + "'::uuid"),
                    "unrelated rows survive the failed and retried migration");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM pg_constraint WHERE conname = "
                    + "'uq_provider_connections_owner_provider_key' AND contype = 'u'"));
        }
    }

    @Test
    void v57ScopedResetHasBackupAndRestoreRoundTrip() throws Exception {
        String backupDb = "xihe_cp_v57_backup_src";
        String restoreDb = "xihe_cp_v57_backup_restore";
        String adminUrl = postgres.jdbcUrl();
        for (String name : new String[]{backupDb, restoreDb}) {
            try (Connection admin = DriverManager.getConnection(
                    adminUrl, postgres.username(), postgres.password());
                 Statement statement = admin.createStatement()) {
                statement.executeUpdate("DROP DATABASE IF EXISTS " + name);
                statement.executeUpdate("CREATE DATABASE " + name);
            }
        }
        String backupUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + backupDb);
        String restoreUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + restoreDb);
        Flyway.configure()
                .dataSource(backupUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("56"))
                .load()
                .migrate();

        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        UUID chatRunId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        String backupCiphertext = "v1:backup-ciphertext-not-a-real-secret";
        String backupLeaseHash = "lease-hash-backup-not-a-real-token";
        try (Connection c = DriverManager.getConnection(
                backupUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'v57backup-" + userId + "@test.local', 'hash')");
            // V57 schema: owner_id is still NOT NULL here.
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                + "'::uuid, 'v57backup-workspace', '" + userId + "'::uuid)");
        executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('" + sessionId
                + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'v57backup-session')");
            executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('" + branchId
                    + "'::uuid, '" + sessionId + "'::uuid, NOW())");
            executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                    + "request_hash, status, provider_connection_id, connection_revision, origin, branch_id) VALUES ('" + chatRunId
                    + "'::uuid, '" + sessionId + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                    + "'::uuid, 'v57backup-submit', 'v57backup-hash', 'accepted', '" + connectionId
                    + "'::uuid, 1, 'user_submission', '" + branchId + "'::uuid)");
            executeUpdate(c, "INSERT INTO provider_connections (id, owner_type, owner_id, provider_id, label, "
                    + "encryption_key_version, credential_ciphertext, model_discovery, manual_models, revision) "
                    + "VALUES ('" + connectionId + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', "
                    + "'backup connection', 'v1', '" + backupCiphertext + "', 'manual', '[\"restored-model\"]', 3)");
            executeUpdate(c, "INSERT INTO provider_connection_audit (id, provider_connection_id, owner_type, "
                    + "owner_id, provider_id, action, changed_by, credential_present, credential_last4, "
                    + "connection_revision) VALUES ('" + UUID.randomUUID() + "'::uuid, '" + connectionId
                    + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', 'CREATED', 'seed', true, "
                    + "'1234', 1)");
            executeUpdate(c, "INSERT INTO provider_credential_leases (id, lease_hash, provider_connection_id, "
                    + "user_id, workspace_id, session_id, run_id, provider_id, model, expires_at) VALUES ('"
                    + UUID.randomUUID() + "'::uuid, '" + backupLeaseHash + "', '" + connectionId + "'::uuid, '"
                    + userId + "'::uuid, '" + workspaceId + "'::uuid, '" + sessionId + "'::uuid, '"
                    + chatRunId + "'::uuid, 'deepseek', 'model-x', NOW() + INTERVAL '5 minutes')");
            executeUpdate(c, "UPDATE sessions SET provider_connection_id = '" + connectionId
                    + "'::uuid, connection_revision = 1");
            executeUpdate(c, "UPDATE chat_runs SET provider_connection_id = '" + connectionId
                    + "'::uuid");
        }

        // Recoverable in-memory backup of scoped rows: counts, pins and ciphertext hash only.
        int backupConnections;
        int backupAudits;
        int backupLeases;
        String backupSessionPin;
        String backupRunPin;
        String backupCipherHash;
        String backupLeaseHashRow;
        try (Connection c = DriverManager.getConnection(
                backupUrl, postgres.username(), postgres.password())) {
            backupConnections = scalarInt(c, "SELECT count(*) FROM provider_connections");
            backupAudits = scalarInt(c, "SELECT count(*) FROM provider_connection_audit");
            backupLeases = scalarInt(c, "SELECT count(*) FROM provider_credential_leases");
            backupSessionPin = scalarString(c, "SELECT provider_connection_id::text FROM sessions");
            backupRunPin = scalarString(c, "SELECT provider_connection_id::text FROM chat_runs");
            backupCipherHash = sha256Hex(scalarString(c,
                    "SELECT credential_ciphertext FROM provider_connections"));
            backupLeaseHashRow = scalarString(c, "SELECT lease_hash FROM provider_credential_leases");
        }
        assertEquals(1, backupConnections);
        assertEquals(1, backupAudits);
        assertEquals(1, backupLeases);
        assertEquals(connectionId.toString(), backupSessionPin);
        assertEquals(connectionId.toString(), backupRunPin);
        assertEquals(backupLeaseHash, backupLeaseHashRow);

        Flyway.configure()
                .dataSource(backupUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("57"))
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                backupUrl, postgres.username(), postgres.password())) {
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_connections"));
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_connection_audit"));
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM provider_credential_leases"));
            assertNull(scalarString(c, "SELECT provider_connection_id::text FROM sessions"));
            assertNull(scalarString(c, "SELECT provider_connection_id::text FROM chat_runs"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM users WHERE id = '" + userId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM workspaces WHERE id = '" + workspaceId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM sessions WHERE id = '" + sessionId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM chat_runs WHERE id = '" + chatRunId + "'::uuid"));
        }

        // Restore the scoped backup into an independent V56 database; ciphertext stays encrypted.
        Flyway.configure()
                .dataSource(restoreUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("56"))
                .load()
                .migrate();
        try (Connection c = DriverManager.getConnection(
                restoreUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'v57backup-" + userId + "@test.local', 'hash')");
            // V56 schema: owner_id is still NOT NULL here.
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                + "'::uuid, 'v57backup-workspace', '" + userId + "'::uuid)");
        executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('" + sessionId
                + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'v57backup-session')");
            executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('" + branchId
                    + "'::uuid, '" + sessionId + "'::uuid, NOW())");
            executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                    + "request_hash, status, provider_connection_id, connection_revision, origin, branch_id) VALUES ('" + chatRunId
                    + "'::uuid, '" + sessionId + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                    + "'::uuid, 'v57backup-submit', 'v57backup-hash', 'accepted', '" + connectionId
                    + "'::uuid, 1, 'user_submission', '" + branchId + "'::uuid)");
            executeUpdate(c, "INSERT INTO provider_connections (id, owner_type, owner_id, provider_id, label, "
                    + "encryption_key_version, credential_ciphertext, model_discovery, manual_models, revision) "
                    + "VALUES ('" + connectionId + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', "
                    + "'backup connection', 'v1', '" + backupCiphertext + "', 'manual', '[\"restored-model\"]', 3)");
            executeUpdate(c, "INSERT INTO provider_connection_audit (id, provider_connection_id, owner_type, "
                    + "owner_id, provider_id, action, changed_by, credential_present, credential_last4, "
                    + "connection_revision) VALUES ('" + UUID.randomUUID() + "'::uuid, '" + connectionId
                    + "'::uuid, 'USER', '" + userId + "'::uuid::text, 'deepseek', 'CREATED', 'seed', true, "
                    + "'1234', 1)");
            executeUpdate(c, "INSERT INTO provider_credential_leases (id, lease_hash, provider_connection_id, "
                    + "user_id, workspace_id, session_id, run_id, provider_id, model, expires_at) VALUES ('"
                    + UUID.randomUUID() + "'::uuid, '" + backupLeaseHash + "', '" + connectionId + "'::uuid, '"
                    + userId + "'::uuid, '" + workspaceId + "'::uuid, '" + sessionId + "'::uuid, '"
                    + chatRunId + "'::uuid, 'deepseek', 'model-x', NOW() + INTERVAL '5 minutes')");
            executeUpdate(c, "UPDATE sessions SET provider_connection_id = '" + connectionId
                    + "'::uuid, connection_revision = 1");
            executeUpdate(c, "UPDATE chat_runs SET provider_connection_id = '" + connectionId
                    + "'::uuid");

            assertEquals(backupConnections, scalarInt(c, "SELECT count(*) FROM provider_connections"));
            assertEquals(backupAudits, scalarInt(c, "SELECT count(*) FROM provider_connection_audit"));
            assertEquals(backupLeases, scalarInt(c, "SELECT count(*) FROM provider_credential_leases"));
            assertEquals(backupSessionPin, scalarString(c, "SELECT provider_connection_id::text FROM sessions"));
            assertEquals(backupRunPin, scalarString(c, "SELECT provider_connection_id::text FROM chat_runs"));
            assertEquals(backupCipherHash, sha256Hex(scalarString(c,
                    "SELECT credential_ciphertext FROM provider_connections")),
                    "restored ciphertext must be byte-identical to the backup");
            assertEquals(backupLeaseHashRow, scalarString(c,
                    "SELECT lease_hash FROM provider_credential_leases"));
        }
    }

    private static UUID insertUserWithSession(UUID userId) throws SQLException {
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                + "'::uuid, 'fresh-" + userId + "@test.local', 'hash')");
        executeUpdate("INSERT INTO workspaces (id, name) VALUES ('" + workspaceId
                + "'::uuid, 'fresh-ws')");
        executeUpdate("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) VALUES ('"
                + sessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                + "'::uuid, 'fresh-session', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
        return sessionId;
    }




    @Test
    void v41UpgradeFromV33BackfillsOriginsDefaultsAndSessionKind() throws SQLException {
        // Seed pre-origin ChatRun data at V33; V39/V40/V41 backfill current run,
        // Session-kind, and default-grant state while preserving operation extensions.
        String upgradeDb = "xihe_cp_upgrade_v41";
        String adminUrl = postgres.jdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.username(), postgres.password());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        String upgradeUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + upgradeDb);

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("33"))
                .load()
                .migrate();

        UUID userId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID chatRunId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'upgrade-" + userId + "@test.local', 'hash')");
            // V33 schema: the legacy columns/table still exist here (V89 drops them later).
            executeUpdate(c, "INSERT INTO users (id, email, password_hash, role) VALUES ('" + adminId
                    + "'::uuid, 'upgrade-admin-" + adminId + "@test.local', 'hash', 'ADMIN')");
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                    + "'::uuid, 'upgrade-workspace', '" + userId + "'::uuid)");
            executeUpdate(c, "INSERT INTO workspace_users (workspace_id, user_id, role) VALUES ('"
                    + workspaceId + "'::uuid, '" + userId + "'::uuid, 'OWNER')");
        executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('" + sessionId
                + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'upgrade-session')");
            executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                    + "request_hash, status) VALUES ('" + chatRunId + "'::uuid, '" + sessionId + "'::uuid, '"
                    + userId + "'::uuid, '" + workspaceId + "'::uuid, 'old-submit', 'old-hash', 'accepted')");
            executeUpdate(c, "INSERT INTO ledger_operations (id, user_id, kind, source, actor_type, status) "
                    + "VALUES ('" + operationId + "'::uuid, '" + userId
                    + "'::uuid, 'system', 'system', 'system', 'accepted')");
            executeUpdate(c, "INSERT INTO operation_items (id, operation_id, sequence, kind, source, status) "
                    + "VALUES ('" + itemId + "'::uuid, '" + operationId
                    + "'::uuid, 1, 'llm_usage', 'agent', 'completed')");
            executeUpdate(c, "INSERT INTO operation_extensions (id, item_id, extension_kind, schema_version, payload) "
                    + "VALUES ('" + UUID.randomUUID() + "'::uuid, '" + itemId
                    + "'::uuid, 'llm_usage', 1, '{\"totalTokens\": 10}'::jsonb)");
            assertEquals("n", scalarString(c,
                    "SELECT confdeltype FROM pg_constraint WHERE conname = 'fk_operation_extensions_item'"),
                    "V33 state must still declare ON DELETE SET NULL");
        }

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("54"))
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '41' AND success = true"), "V41 must be applied on upgrade");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '42' AND success = true"), "V42 must backfill on upgrade");
            assertEquals("user_submission", scalarString(c,
                    "SELECT origin FROM chat_runs WHERE id = '" + chatRunId + "'::uuid"),
                    "legacy ChatRuns must be backfilled as user submissions");
            assertNull(scalarString(c, "SELECT kind FROM sessions WHERE id = '" + sessionId + "'::uuid"),
                    "legacy root sessions remain un-derived");
            String principalId = scalarString(c,
                    "SELECT agent_principal_id::text FROM sessions WHERE id = '" + sessionId + "'::uuid");
            assertTrue(principalId != null && !principalId.isBlank(),
                    "a ChatRun root Session must be backfilled to a stable principal");
            assertEquals("upgrade-session", scalarString(c,
                    "SELECT name FROM agent_principals WHERE id = '" + principalId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM workspace_agents WHERE principal_id = '"
                    + principalId + "'::uuid AND workspace_id = '" + workspaceId + "'::uuid"));
            assertEquals(scalarString(c, "SELECT permissions::text FROM grants WHERE subject_type = 'agent_principal' "
                    + "AND subject_id = '" + principalId + "'::uuid AND source = 'default'"),
                    scalarString(c, "SELECT agent_permissions_snapshot::text FROM sessions WHERE id = '"
                            + sessionId + "'::uuid"));
            UUID forkSessionId = UUID.randomUUID();
            String snapshotColumn = hasSessionConfigSnapshotColumn(c) ? "config_snapshot, " : "";
            String snapshotValue = hasSessionConfigSnapshotColumn(c)
                    ? "'{\"values\":{},\"digest\":\"\"}'::jsonb, " : "";
            executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title, " + snapshotColumn
                    + "spawned_from_session_id, spawned_from_run_id, spawned_at, kind) VALUES ('"
                    + forkSessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                    + "'::uuid, 'fork-session', " + snapshotValue + "'"
                    + sessionId + "'::uuid, '" + chatRunId + "'::uuid, NOW(), 'fork')");
            assertEquals("fork", scalarString(c,
                    "SELECT kind FROM sessions WHERE id = '" + forkSessionId + "'::uuid"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'default' "
                    + "AND subject_type = 'user' AND subject_id = '" + userId + "'::uuid"),
                    "V41 must bootstrap one default user grant");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'default' "
                    + "AND subject_type = 'agent_principal' AND subject_id = '" + principalId + "'::uuid"),
                    "V42 must move the root Agent default grant to its stable principal");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM grants WHERE subject_type = 'agent'"),
                    "V42 must leave no Session UUID Agent grant subjects");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'default' "
                    + "AND subject_type = 'user' AND subject_id = '" + adminId + "'::uuid "
                    + "AND permissions @> '[{\"actionClass\":\"credential\"}]'::jsonb"),
                    "the ADMIN default matrix includes credential permission (target 54: V64 rewrite not yet run)");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'default' "
                    + "AND subject_type IN ('user', 'agent_principal') "
                    + "AND subject_id IN ('" + userId + "'::uuid, '" + principalId + "'::uuid) "
                    + "AND permissions @> '[{\"actionClass\":\"credential\"}]'::jsonb"),
                    "USER and Agent defaults must omit credential permission");
            assertEquals(3, scalarInt(c, "SELECT count(*) FROM audit_logs "
                    + "WHERE action = 'authorization_default_grant_backfilled'"),
                    "V41 backfilled default grants must be audited");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM audit_logs "
                    + "WHERE action = 'agent_principal_backfilled' AND user_id IS NULL "
                    + "AND workspace_id = '" + workspaceId + "'::uuid"),
                    "V42 principal backfill must be durably audited as a system migration");
            assertThrows(SQLException.class, () -> executeUpdate(c,
                    "INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot, "
                            + "spawned_from_session_id) VALUES ('" + UUID.randomUUID()
                            + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                            + "'::uuid, 'partial-provenance', '{\"values\":{},\"digest\":\"\"}'::jsonb, '"
                            + sessionId + "'::uuid)"),
                    "provenance fields must be all-null or all-present");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM operation_extensions WHERE item_id = '"
                    + itemId + "'::uuid"), "existing extension rows must survive the upgrade");
            assertEquals("c", scalarString(c,
                    "SELECT confdeltype FROM pg_constraint WHERE conname = 'fk_operation_extensions_item'"),
                    "delete rule must be CASCADE after the upgrade");
            executeUpdate(c, "DELETE FROM operation_items WHERE id = '" + itemId + "'::uuid");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM operation_extensions WHERE item_id = '"
                    + itemId + "'::uuid"), "post-upgrade item delete must cascade the extension");

            UUID childSessionA = UUID.randomUUID();
            UUID childSessionB = UUID.randomUUID();
            UUID spawnEventId = UUID.randomUUID();
            if (hasSessionConfigSnapshotColumn(c)) {
                executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) "
                        + "VALUES ('" + childSessionA + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                        + "'::uuid, 'spawn-a', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
                executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) "
                        + "VALUES ('" + childSessionB + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                        + "'::uuid, 'spawn-b', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
            } else {
                executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('"
                        + childSessionA + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                        + "'::uuid, 'spawn-a')");
                executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('"
                        + childSessionB + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                        + "'::uuid, 'spawn-b')");
            }
            // PLAN-0410 V43: chat_runs.branch_id is NOT NULL. Raw SQL bypasses
            // the JPA root-branch bootstrap (production Session writes run
            // through Session @PostPersist), so the fixture adds the root rows.
            UUID branchA = UUID.randomUUID();
            UUID branchB = UUID.randomUUID();
            executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('"
                    + branchA + "'::uuid, '" + childSessionA + "'::uuid, NOW())");
            executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('"
                    + branchB + "'::uuid, '" + childSessionB + "'::uuid, NOW())");
            executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                    + "request_hash, status, origin, branch_id) VALUES ('" + UUID.randomUUID() + "'::uuid, '" + childSessionA
                    + "'::uuid, '" + userId + "'::uuid, '" + workspaceId + "'::uuid, '" + spawnEventId
                    + "', 'spawn-hash', 'accepted', 'spawn', '" + branchA + "'::uuid)");
            assertThrows(SQLException.class, () -> executeUpdate(c,
                    "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                            + "request_hash, status, origin, branch_id) VALUES ('" + UUID.randomUUID() + "'::uuid, '"
                            + childSessionB + "'::uuid, '" + userId + "'::uuid, '" + workspaceId
                            + "'::uuid, '" + spawnEventId
                            + "', 'spawn-hash', 'accepted', 'spawn', '" + branchB + "'::uuid)"),
                    "the partial unique index must deduplicate one parent event across child sessions");
        }
    }

    /**
     * PLAN-0407 V44 delta-only self-check: the V42 structures delivered by
     * PLAN-0374 must remain byte-for-byte intact after V44 (stable UUID
     * principal key, dedicated Workspace binding table with its composite key
     * and both foreign keys). The Session principal FK is retired by V133.
     */
    private static void assertV42PrincipalStructuresIntact(Connection c) throws SQLException {
        assertEquals("uuid", scalarString(c,
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'agent_principals' AND column_name = 'id'"),
                "V44 must not rebuild agent_principals.id");
        assertEquals(1, scalarInt(c,
                "SELECT count(*) FROM pg_constraint WHERE conname = 'agent_principals_pkey' AND contype = 'p'"),
                "V44 must not rebuild the agent_principals primary key");
        // PLAN-0689 V133 删除 sessions.agent_principal_id；该定点属性不再可断言
        assertEquals(1, scalarInt(c,
                "SELECT count(*) FROM pg_constraint WHERE conname = 'pk_workspace_agents' AND contype = 'p'"),
                "V44 must not rebuild the workspace_agents composite key");
        assertEquals(2, scalarInt(c,
                "SELECT count(*) FROM pg_constraint WHERE conname IN "
                        + "('fk_workspace_agents_principal', 'fk_workspace_agents_workspace') AND contype = 'f'"),
                "V44 must keep both workspace_agents foreign keys");
    }

    private static void assertV44DeltaColumns(Connection c) throws SQLException {
        assertEquals("uuid", scalarString(c,
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'operation_items' AND column_name = 'waiting_on_run_id'"),
                "operation_items.waiting_on_run_id must be a UUID column");
        assertEquals("YES", scalarString(c,
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'operation_items' AND column_name = 'waiting_on_run_id'"),
                "the waiting link must be the single nullable durable field");
        assertEquals("timestamp with time zone", scalarString(c,
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'chat_runs' AND column_name = 'terminal_at'"),
                "chat_runs.terminal_at must be a TIMESTAMPTZ column");
        assertEquals("YES", scalarString(c,
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'chat_runs' AND column_name = 'terminal_at'"),
                "pre-V44 runs must keep terminal_at NULL until a terminal transaction writes it");
    }

    private static boolean hasWorkspaceOwnerColumn(Connection c) throws SQLException {
        try (java.sql.PreparedStatement statement = c.prepareStatement(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public'"
                        + " AND table_name = 'workspaces' AND column_name = 'owner_id'")) {
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    private static boolean hasSessionConfigSnapshotColumn(Connection c) throws SQLException {
        try (java.sql.PreparedStatement statement = c.prepareStatement(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public'"
                        + " AND table_name = 'sessions' AND column_name = 'config_snapshot'")) {
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    private static UUID insertV44Fixture(Connection c, UUID userId, String label) throws SQLException {
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        // This helper is used on a V43 upgrade database (owner_id NOT NULL) and on the fresh database
        // (V89 dropped the column), so the shape follows the connection.
        if (hasWorkspaceOwnerColumn(c)) {
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                    + "'::uuid, '" + label + "-ws', '" + userId + "'::uuid)");
        } else {
            executeUpdate(c, "INSERT INTO workspaces (id, name) VALUES ('" + workspaceId
                    + "'::uuid, '" + label + "-ws')");
        }
        if (hasSessionConfigSnapshotColumn(c)) {
            executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot) VALUES ('"
                    + sessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                    + "'::uuid, '" + label + "-session', '{\"values\":{},\"digest\":\"\"}'::jsonb)");
        } else {
            executeUpdate(c, "INSERT INTO sessions (id, workspace_id, user_id, title) VALUES ('" + sessionId
                    + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, '" + label + "-session')");
        }
        executeUpdate(c, "INSERT INTO session_branches (id, session_id, created_at) VALUES ('" + branchId
                + "'::uuid, '" + sessionId + "'::uuid, NOW())");
        executeUpdate(c, "INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key, "
                + "request_hash, status, origin, branch_id) VALUES ('" + runId + "'::uuid, '" + sessionId
                + "'::uuid, '" + userId + "'::uuid, '" + workspaceId + "'::uuid, '" + label + "-run', '"
                + label + "-hash', 'accepted', 'user_submission', '" + branchId + "'::uuid)");
        return runId;
    }

    @Test
    void freshChainKeepsTerminalAndChatRunWaitingFields() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '56' AND success = true"),
                "V56 must be recorded as applied on the fresh chain");
        String indexDef = scalarString(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_chat_runs_waiting_on_run'");
        assertTrue(indexDef.contains("waiting_on_run_id IS NOT NULL"),
                "the waiting link lookup index must be partial: " + indexDef);
        assertV42PrincipalStructuresIntact(connection);

        UUID userId = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId
                + "'::uuid, 'v44-fresh-" + userId + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        UUID runId = insertV44Fixture(connection, userId, "v44-fresh");
        assertEquals(0, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND terminal_at IS NOT NULL"),
                "terminal_at must default to NULL on the fresh chain");

        assertEquals(0, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND waiting_on_run_id IS NOT NULL"),
                "ChatRun waiting link must default to NULL on the fresh chain");

        executeUpdate("UPDATE chat_runs SET terminal_at = '2026-09-25T10:20:30+00:00'::timestamptz "
                + "WHERE id = '" + runId + "'::uuid");
        assertEquals(1, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND terminal_at = '2026-09-25T10:20:30+00:00'::timestamptz"),
                "terminal_at must round-trip a TIMESTAMPTZ value");
        UUID parentRunId = UUID.randomUUID();
        executeUpdate("UPDATE chat_runs SET waiting_on_run_id = '" + parentRunId
                + "'::uuid WHERE id = '" + runId + "'::uuid");
        assertEquals(1, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND waiting_on_run_id = '" + parentRunId + "'::uuid"),
                "ChatRun waiting link must round-trip its parent run id");
    }

    @Test
    void v43ToV44UpgradeAddsDeltaColumnsWithoutRebuildingV42() throws SQLException {
        String upgradeDb = "xihe_cp_upgrade_v44";
        String adminUrl = postgres.jdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.username(), postgres.password());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        String upgradeUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + upgradeDb);

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("43"))
                .load()
                .migrate();

        UUID userId = UUID.randomUUID();
        UUID runId;
        UUID operationId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND table_name = 'operation_items' "
                            + "AND column_name = 'waiting_on_run_id'"),
                    "V43 must not contain the waiting link column yet");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND table_name = 'chat_runs' "
                            + "AND column_name = 'terminal_at'"),
                    "V43 must not contain the terminal timestamp column yet");
            assertV42PrincipalStructuresIntact(c);

            executeUpdate(c, "INSERT INTO users (id, email, password_hash) VALUES ('" + userId
                    + "'::uuid, 'v44-upgrade-" + userId + "@test.local', 'hash')");
            runId = insertV44Fixture(c, userId, "v44-upgrade");
            executeUpdate(c, "INSERT INTO ledger_operations (id, user_id, kind, source, actor_type, status) "
                    + "VALUES ('" + operationId + "'::uuid, '" + userId
                    + "'::uuid, 'system', 'system', 'system', 'accepted')");
            executeUpdate(c, "INSERT INTO operation_items (id, operation_id, sequence, kind, source, status) "
                    + "VALUES ('" + itemId + "'::uuid, '" + operationId
                    + "'::uuid, 1, 'llm_usage', 'agent', 'completed')");
        }

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("44"))
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                            + "WHERE version = '44' AND success = true"),
                    "V44 must be recorded as applied on the upgrade chain");
            assertV44DeltaColumns(c);
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                            + "AND indexname = 'idx_operation_items_waiting_on_run'"),
                    "the partial waiting link index must exist after the upgrade");
            assertV42PrincipalStructuresIntact(c);

            assertEquals(1, scalarInt(c, "SELECT count(*) FROM chat_runs WHERE id = '" + runId
                            + "'::uuid AND terminal_at IS NULL"),
                    "pre-V44 runs must keep terminal_at NULL after the upgrade");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM operation_items WHERE id = '" + itemId
                            + "'::uuid AND waiting_on_run_id IS NULL"),
                    "pre-V44 items must keep waiting_on_run_id NULL after the upgrade");

            executeUpdate(c, "UPDATE chat_runs SET terminal_at = '2026-09-25T11:22:33+00:00'::timestamptz "
                    + "WHERE id = '" + runId + "'::uuid");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM chat_runs WHERE id = '" + runId
                            + "'::uuid AND terminal_at = '2026-09-25T11:22:33+00:00'::timestamptz"),
                    "terminal_at must round-trip on the upgraded database");
            executeUpdate(c, "UPDATE operation_items SET waiting_on_run_id = '" + runId
                    + "'::uuid WHERE id = '" + itemId + "'::uuid");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM operation_items WHERE id = '" + itemId
                            + "'::uuid AND waiting_on_run_id = '" + runId + "'::uuid"),
                    "waiting_on_run_id must round-trip on the upgraded database");
        }
    }

    /**
     * PLAN-0496 round-4（0494 #9「dev 期直接切换并清理」授权）：V41 仍在 bootstrap 中写入
     * 退役单字 {@code credential}；V64 在升级链上把该行改写为三原子 + {@code credential:*}，
     * 使升级终态与当前词表一致（否则 PermissionAtom 读路径对含旧词行 fail-closed）。
     */
    @Test
    void v64RewritesTheRetiredCredentialWordOnUpgrade() throws SQLException {
        String upgradeDb = "xihe_cp_upgrade_v63";
        String adminUrl = postgres.jdbcUrl();
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.username(), postgres.password());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        String upgradeUrl = adminUrl.replace("/" + postgres.databaseName(), "/" + upgradeDb);

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("33"))
                .load()
                .migrate();

        UUID adminId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            // Pre-V41 schema: legacy columns/table are still part of the shape being upgraded.
            executeUpdate(c, "INSERT INTO users (id, email, password_hash, role) VALUES ('" + adminId
                    + "'::uuid, 'v63-upgrade-admin-" + adminId + "@test.local', 'hash', 'ADMIN')");
            executeUpdate(c, "INSERT INTO workspaces (id, name, owner_id) VALUES ('" + workspaceId
                    + "'::uuid, 'v63-workspace', '" + adminId + "'::uuid)");
            executeUpdate(c, "INSERT INTO workspace_users (workspace_id, user_id, role) VALUES ('"
                    + workspaceId + "'::uuid, '" + adminId + "'::uuid, 'OWNER')");
        }

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("41"))
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'default' "
                    + "AND subject_type = 'user' AND subject_id = '" + adminId + "'::uuid "
                    + "AND permissions @> '[{\"actionClass\":\"credential\"}]'::jsonb"),
                    "V41 must bootstrap the legacy single credential word first");
        }

        Flyway.configure()
                .dataSource(upgradeUrl, postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.username(), postgres.password())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM flyway_schema_history "
                    + "WHERE version = '64' AND success = true"), "V64 must run on the upgrade chain");
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM grants "
                    + "WHERE permissions @> '[{\"actionClass\":\"credential\"}]'::jsonb"),
                    "V64 must rewrite the retired word (0494 #9)");
            for (String atom : new String[] {"credential_use", "credential_reveal", "credential_manage"}) {
                // PLAN-0610 V88: the legacy source='default' row is replaced by the materialized
                // preset rows; task-933/V186 then converts that source value from 'preset' to
                // 'assigned' (and the CHECK no longer admits 'preset'), so the V64 rewrite is
                // observed on the post-V186 spelling after the full chain.
                assertEquals(1, scalarInt(c, "SELECT count(*) FROM grants WHERE source = 'assigned' "
                        + "AND subject_type = 'user' AND subject_id = '" + adminId + "'::uuid "
                        + "AND permissions @> '[{\"actionClass\":\"action:" + atom
                        + "\",\"resource\":\"credential:*\"}]'::jsonb"),
                        "the ADMIN default must carry " + atom + " after the V64 rewrite");
            }
        }
    }

    /**
     * PLAN-0630 M2 T1.7 (V105): the durable wake edge — chat_runs.parent_run_id is UUID NULL
     * with no FK (V37/V52 ruling: no cascade through this edge; the ancestor-missing case is
     * judged fail-closed in the service layer), a self-reference CHECK, and a partial index.
     * Historical rows keep NULL = root: no backfill.
     */
    @Test
    void v105ChatRunParentRunEdgeApplied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '105' AND success = true"),
                "V105 must be recorded as applied on the fresh chain");
        assertEquals("uuid", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'chat_runs' AND column_name = 'parent_run_id'"));
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'chat_runs' AND column_name = 'parent_run_id'"),
                "historical runs keep parent_run_id NULL = root (no backfill)");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_chat_runs_parent_run_not_self' "
                        + "AND contype = 'c'"),
                "the self-reference CHECK must exist");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname LIKE 'fk_chat_runs_parent%'"),
                "the wake edge must not declare a FK (no cascade through this edge)");

        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_chat_runs_parent_run'"),
                "the wake-edge lookup index must exist");
        String indexDef = scalarString(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_chat_runs_parent_run'");
        assertTrue(indexDef.contains("parent_run_id IS NOT NULL"),
                "the wake-edge index must be partial: " + indexDef);

        UUID userId = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId
                + "'::uuid, 'v105-" + userId + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        UUID runId = insertV44Fixture(connection, userId, "v105");

        assertEquals(0, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND parent_run_id IS NOT NULL"),
                "a fresh run row keeps parent_run_id NULL = root");

        UUID parentRunId = UUID.randomUUID();
        executeUpdate("UPDATE chat_runs SET parent_run_id = '" + parentRunId
                + "'::uuid WHERE id = '" + runId + "'::uuid");
        assertEquals(1, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND parent_run_id = '" + parentRunId + "'::uuid"),
                "a non-self parent reference must round-trip");

        SQLException selfReference = assertThrows(SQLException.class, () -> executeUpdate(
                "UPDATE chat_runs SET parent_run_id = id WHERE id = '" + runId + "'::uuid"));
        assertTrue(hasCauseMessage(selfReference, "ck_chat_runs_parent_run_not_self"),
                selfReference.getMessage());
        assertEquals(1, scalarInt("SELECT count(*) FROM chat_runs WHERE id = '" + runId
                        + "'::uuid AND parent_run_id = '" + parentRunId + "'::uuid"),
                "a rejected self-reference must leave the row untouched");
    }

    /**
     * PLAN-0647 MVP (D-678, V145): exactly four tenant columns become nullable; the five fail-closed
     * tables keep NOT NULL. V2: the migration carries no INSERT/UPDATE/DELETE and writes no NULL rows.
     */
    @Test
    void v145WorkspaceLessSessionsDropNotNullOnExactlyFourTables() throws Exception {
        for (String table : List.of("sessions", "chat_runs", "context_events", "context_projections")) {
            assertEquals("YES", scalarString("SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = '" + table
                    + "' AND column_name = 'workspace_id'"),
                    table + ".workspace_id must be nullable after V145");
            assertEquals(0, scalarInt("SELECT count(*) FROM " + table + " WHERE workspace_id IS NULL"),
                    table + ": the migration must not write NULL rows (zero backfill)");
        }
        for (String table : List.of("run_checkpoints", "agent_graph_checkpoint_lineages",
                "approval_requests", "context_source_hashes")) {
            assertEquals("NO", scalarString("SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = '" + table
                    + "' AND column_name = 'workspace_id'"),
                    table + ".workspace_id must stay NOT NULL (fail-closed boundary, design §2.4)");
        }
        assertEquals(0, scalarInt("SELECT count(*) FROM information_schema.tables "
                + "WHERE table_schema = 'public' AND table_name = 'agent_memories'"),
                "V267 retired agent_memories; a pure-chat session must never reach memory writes");
        String index = scalarString("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                + "AND indexname = 'idx_sessions_user_active_no_workspace'");
        assertTrue(index.contains("workspace_id IS NULL"),
                "D47-08: the pure-chat list index must be partial: " + index);
        String sql = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/resources/db/migration/V145__plan0647_workspaceless_sessions.sql"));
        String withoutComments = sql.replaceAll("(?m)^\\s*--.*$", "");
        assertFalse(java.util.regex.Pattern.compile("\\b(UPDATE|INSERT|DELETE)\\b")
                .matcher(withoutComments).find(), "V2: the migration file must not contain DML");
    }

    /**
     * PLAN-0646 MVP (D-671) V1/V6: conversation_threads shape + nullable session link + existing rows unchanged.
     */
    @Test
    void v144ConversationThreadShapeAndNullableSessionLink() throws SQLException {
        assertEquals(1, scalarInt("SELECT count(*) FROM information_schema.tables "
                + "WHERE table_schema = 'public' AND table_name = 'conversation_threads'"),
                "V144 must create the thread container");
        assertEquals("NO", scalarString("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'conversation_threads' "
                + "AND column_name = 'scope_type'"), "scope_type is mandatory");
        assertEquals("NO", scalarString("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'conversation_threads' "
                + "AND column_name = 'scope_id'"), "scope_id is mandatory");
        String check = scalarString("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'conversation_threads'::regclass AND contype = 'c'");
        assertTrue(check.contains("'user'") && check.contains("'agent'") && check.contains("'workspace'"),
                "scope_type must admit the frozen third-level triple: " + check);
        assertEquals("YES", scalarString("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'sessions' "
                + "AND column_name = 'conversation_thread_id'"),
                "MVP keeps the session link nullable so existing sessions keep today's behaviour (V1/V6)");
        assertEquals("uuid", scalarString("SELECT data_type FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'sessions' "
                + "AND column_name = 'conversation_thread_id'"));
        assertEquals(0, scalarInt("SELECT count(*) FROM sessions WHERE conversation_thread_id IS NOT NULL"),
                "migration must not attach any existing session to a thread");
        String threadFk = scalarString("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conname = 'fk_sessions_conversation_thread'");
        assertTrue(threadFk.contains("ON DELETE SET NULL"), "thread FK must SET NULL: " + threadFk);
        String threadIndex = scalarString("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                + "AND indexname = 'idx_sessions_conversation_thread'");
        assertTrue(threadIndex.contains("conversation_thread_id IS NOT NULL"),
                "the session link index stays partial (no empty rows): " + threadIndex);

        UUID user = UUID.randomUUID();
        executeUpdate("INSERT INTO users (id, email, password_hash, username) VALUES ('" + user
                + "'::uuid, 'v144-" + user + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        int before = scalarInt("SELECT count(*) FROM conversation_threads");
        SQLException badScope = assertThrows(SQLException.class, () -> executeUpdate(
                "INSERT INTO conversation_threads (id, scope_type, scope_id, created_by_user_id, created_at, updated_at) "
                        + "VALUES ('" + UUID.randomUUID() + "'::uuid, 'team', '" + user + "'::uuid, '" + user
                        + "'::uuid, now(), now())"));
        assertTrue(hasCauseMessage(badScope, "conversation_threads_scope_type_check"),
                "a fourth scope value must be rejected by the DB CHECK: " + badScope.getMessage());
        assertEquals(before, scalarInt("SELECT count(*) FROM conversation_threads"),
                "a rejected scope value must not write a row");

        UUID threadId = UUID.randomUUID();
        executeUpdate("INSERT INTO conversation_threads (id, scope_type, scope_id, created_by_user_id, created_at, updated_at) "
                + "VALUES ('" + threadId + "'::uuid, 'user', '" + user + "'::uuid, '" + user
                + "'::uuid, now(), now())");
        assertEquals(1, scalarInt("SELECT count(*) FROM conversation_threads WHERE id = '" + threadId + "'::uuid"));
    }
}
