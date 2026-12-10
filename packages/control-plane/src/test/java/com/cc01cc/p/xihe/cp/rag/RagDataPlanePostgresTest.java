package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.audit.entity.AuditLog;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import tools.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * True PostgreSQL + pgvector coverage for the CP RAG data plane.
 *
 * <p>The data source runs as a non-superuser, non-owner role so FORCE RLS is
 * exercised instead of bypassed by Testcontainers' administrator account.</p>
 */
class RagDataPlanePostgresTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID PROVIDER_CONNECTION = UUID.randomUUID();
    private static TestDatabaseProvider.DatabaseRef database;
    private static RagDataService service;
    private static JdbcTemplate adminJdbc;
    private static String appRole;
    private static String appPassword;
    private static RagEmbeddingCredentialPort credentials;
    private static RagEmbeddingPort embeddings;

    @BeforeAll
    static void migrateAndBuildService() throws SQLException {
        database = TestDatabaseProvider.emptyDatabase("rag1728");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
        adminJdbc.update("INSERT INTO users (id, email, password_hash, username)"
                        + " VALUES (?, ?, 'x', 'rag1728')",
                USER, "rag1728@test.local");

        appRole = "rag_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        appPassword = "rag_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE \"" + appRole + "\" LOGIN PASSWORD '" + appPassword
                    + "' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
            statement.execute("GRANT USAGE ON SCHEMA public TO \"" + appRole + "\"");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON document_chunks TO \""
                    + appRole + "\"");
            statement.execute("GRANT INSERT ON audit_logs TO \"" + appRole + "\"");
        }

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), appRole, appPassword);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        RagEmbeddingProfilePort profiles = mock(RagEmbeddingProfilePort.class);
        when(profiles.resolveForRag(any(), any())).thenAnswer(invocation ->
                profile(invocation.getArgument(1)));
        credentials = mock(RagEmbeddingCredentialPort.class);
        when(credentials.issueRagLease(any(), any(), any(), any(), any()))
                .thenReturn("lease-" + UUID.randomUUID());

        when(credentials.issueRagLease(any(), any(), any(), isNull(), any()))
                .thenReturn("run-lease");
        embeddings = mock(RagEmbeddingPort.class);
        when(embeddings.embed(any(), any(), any())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(2);
            return texts.stream().map(text -> vector()).toList();
        });
        when(embeddings.embedForRun(any(), any(), any(), any())).thenReturn(List.of(vector()));
        RagSettingsPort settings = mock(RagSettingsPort.class);
        AuditLogRepository auditRows = mock(AuditLogRepository.class);
        when(auditRows.save(any(AuditLog.class))).thenAnswer(invocation -> {
            AuditLog row = invocation.getArgument(0);
            jdbc.update(
                    "INSERT INTO audit_logs"
                            + " (id, user_id, workspace_id, action, resource_type, resource_id,"
                            + " details, created_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, NOW())",
                    UUID.randomUUID(),
                    uuid(row.getUserId()),
                    uuid(row.getWorkspaceId()),
                    row.getAction(),
                    row.getResourceType(),
                    row.getResourceId(),
                    row.getDetails());
            return row;
        });
        RagAudit audit = new RagAudit(
                new AuditLogger(false, auditRows),
                new DataSourceTransactionManager(dataSource));
        service = new RagDataService(
                profiles,
                credentials,
                embeddings,
                new RagWorkspaceTransaction(jdbc, new DataSourceTransactionManager(dataSource)),
                audit,
                settings,
                new ObjectMapper());
    }

    @Test
    void ingestSearchStatsDeleteRunThroughOneRestrictedRole() {
        UUID workspace = UUID.randomUUID();
        seedWorkspace(workspace);

        Map<String, Object> ingest = service.ingest(
                USER,
                workspace,
                "notes.txt",
                "alpha section for the CP RAG data plane".getBytes(StandardCharsets.UTF_8),
                1000,
                200);
        String docId = String.valueOf(ingest.get("docId"));
        assertEquals("ok", ingest.get("status"));
        assertEquals(1, ingest.get("chunks"));

        Map<String, Object> stats = service.stats(USER, workspace);
        assertEquals(1, stats.get("totalDocuments"));
        assertEquals(docId, ((Map<?, ?>) ((List<?>) stats.get("documents")).getFirst()).get("id"));

        Map<String, Object> search = service.search(
                USER, workspace, new RagDataService.SearchRequest("alpha", 5, 0.0));
        List<?> results = (List<?>) search.get("results");
        assertEquals(1, results.size());
        assertEquals(docId, ((Map<?, ?>) results.getFirst()).get("docId"));
        assertEquals(1.0, ((Number) ((Map<?, ?>) results.getFirst()).get("score")).doubleValue());

        UUID otherWorkspace = UUID.randomUUID();
        seedWorkspace(otherWorkspace);
        assertEquals(0, service.stats(USER, otherWorkspace).get("totalDocuments"));
        assertEquals(List.of(), service.search(
                USER, otherWorkspace, new RagDataService.SearchRequest("alpha", 5, 0.0))
                .get("results"));
        RagProblem missing = assertThrows(RagProblem.class,
                () -> service.delete(USER, otherWorkspace, docId));
        assertEquals("RAG_DOCUMENT_NOT_FOUND", missing.getCode());

        assertEquals(Map.of("deleted", true), service.delete(USER, workspace, docId));
        assertEquals(0, service.stats(USER, workspace).get("totalDocuments"));
        List<String> actions = adminJdbc.queryForList(
                "SELECT action FROM audit_logs WHERE workspace_id = ? ORDER BY created_at",
                String.class,
                workspace);
        assertTrue(actions.containsAll(
                List.of("rag.ingest", "rag.search", "rag.stats", "rag.delete")));
        String details = String.join(" ",
                adminJdbc.queryForList(
                        "SELECT details FROM audit_logs WHERE workspace_id = ?",
                        String.class,
                        workspace));
        assertFalse(details.contains("alpha section"));
        assertFalse(details.contains("1.0,0.0"));
    }

    @Test
    void rlsFailsClosedWithoutWorkspaceAndRejectsCrossWorkspaceReads() throws SQLException {
        UUID workspace = UUID.randomUUID();
        UUID otherWorkspace = UUID.randomUUID();
        UUID doc = UUID.randomUUID();

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword)) {
            connection.setAutoCommit(false);
            assertThrows(SQLException.class, () -> insert(connection, workspace, doc));
            connection.rollback();

            try (PreparedStatement configure = connection.prepareStatement(
                    "SELECT set_config('app.workspace_id', ?, true)")) {
                configure.setString(1, workspace.toString());
                configure.execute();
            }
            insert(connection, workspace, doc);
            assertEquals(1, countVisible(connection, workspace, doc));
            assertEquals(0, countVisible(connection, otherWorkspace, doc));
            connection.rollback();
        }

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword);
             Statement metadata = connection.createStatement()) {
            try (ResultSet row = metadata.executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class"
                            + " WHERE oid = 'public.document_chunks'::regclass")) {
                assertTrue(row.next());
                assertTrue(row.getBoolean(1));
                assertTrue(row.getBoolean(2));
            }
            try (ResultSet owner = metadata.executeQuery(
                    "SELECT pg_get_userbyid(relowner) FROM pg_class"
                            + " WHERE oid = 'public.document_chunks'::regclass")) {
                assertTrue(owner.next());
                assertEquals(database.username(), owner.getString(1));
            }
            try (ResultSet index = metadata.executeQuery(
                    "SELECT indexdef FROM pg_indexes"
                            + " WHERE tablename = 'document_chunks'"
                            + " AND indexname = 'document_chunks_embedding_hnsw_idx'")) {
                assertTrue(index.next());
                assertTrue(index.getString(1).contains("hnsw"));
                assertTrue(index.getString(1).contains("vector_cosine_ops"));
            }
            try (ResultSet legacyRole = metadata.executeQuery(
                    "SELECT 1 FROM pg_roles WHERE rolname = 'xihe_agent_rag'")) {
                assertFalse(legacyRole.next());
            }
        }
    }

    @Test
    void runSearchBindsLeaseToRunAndWorkspace() {
        UUID workspace = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        seedWorkspace(workspace);
        service.searchForRun(run, USER, workspace, "search", 5, 0.0);
        verify(credentials).issueRagLease(any(), eq(USER.toString()), eq(workspace.toString()),
                isNull(), eq(run.toString()));
        verify(embeddings).embedForRun(any(), eq("run-lease"), eq(List.of("search")), eq(run.toString()));
    }

    private static void seedWorkspace(UUID workspace) {
        adminJdbc.update("INSERT INTO workspaces (id, name, host_path) VALUES (?, ?, ?)",
                workspace, "rag-" + workspace, "H:/zeotmp/rag1728/" + workspace);
    }

    private static UUID uuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }

    private static void insert(Connection connection, UUID workspace, UUID doc) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO document_chunks"
                        + " (id, content, embedding, metadata, workspace_id, connection_owner_type,"
                        + " connection_owner_id, provider_connection_id, api_type_id,"
                        + " api_type_version, model_id, dimension, doc_id, filename)"
                        + " VALUES (?, 'text', CAST(? AS vector), CAST('{}' AS jsonb), ?,"
                        + " 'USER', ?, ?, 'dashscope-multimodal-embedding', 1,"
                        + " 'tongyi-embedding-vision-flash-2026-03-06', 768, ?, 'notes.txt')")) {
            insert.setObject(1, UUID.randomUUID());
            insert.setString(2, vectorLiteral());
            insert.setObject(3, workspace);
            insert.setString(4, USER.toString());
            insert.setObject(5, UUID.randomUUID());
            insert.setObject(6, doc);
            insert.executeUpdate();
        }
    }

    private static int countVisible(Connection connection, UUID workspace, UUID doc)
            throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM document_chunks WHERE workspace_id = ? AND doc_id = ?")) {
            count.setObject(1, workspace);
            count.setObject(2, doc);
            try (ResultSet row = count.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    private static RagEmbeddingProfile profile(UUID workspace) {
        return new RagEmbeddingProfile(
                workspace,
                USER,
                "USER",
                USER.toString(),
                PROVIDER_CONNECTION.toString(),
                "dashscope-qwen",
                "embedding-main",
                1,
                "dashscope-multimodal-embedding",
                1,
                "tongyi-embedding-vision-flash-2026-03-06",
                768,
                "user",
                "user",
                "profile");
    }

    private static float[] vector() {
        float[] value = new float[768];
        value[0] = 1.0f;
        return value;
    }

    private static String vectorLiteral() {
        StringBuilder builder = new StringBuilder(768 * 2).append('[');
        for (int i = 0; i < 768; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(i == 0 ? "1" : "0");
        }
        return builder.append(']').toString();
    }
}
