package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * V243/JDBC contract tests. The class is skipped only when Docker is not
 * available; a running PostgreSQL with a migration failure is a real failure.
 */
class HarnessHistoryPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate adminJdbc;
    private static JdbcHarnessHistoryStore store;
    private static JdbcHarnessIngressStore ingress;
    private static JdbcHarnessDomainStore domainStore;
    private static InMemoryHarnessRawSnapshotStore rawSnapshots;
    private static String appRole;
    private static String appPassword;

    private UUID workspace;
    private UUID owner;
    private UUID otherWorkspace;

    @TempDir
    Path temp;

    @BeforeAll
    static void migrateAndCreateAppRole() throws SQLException {
        Assumptions.assumeTrue(
                DockerClientFactory.instance().isDockerAvailable(),
                "Docker/Testcontainers is unavailable; PostgreSQL contract test skipped");
        database = TestDatabaseProvider.emptyDatabase("harness1819");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));

        appRole = "harness_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        appPassword = "harness_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE ROLE \"" + appRole + "\" LOGIN PASSWORD '" + appPassword
                    + "' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
            statement.execute("GRANT USAGE ON SCHEMA public TO \"" + appRole + "\"");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE"
                    + " harness_sources, harness_sessions, harness_events,"
                    + " harness_event_chunks, harness_attachment_links,"
                    + " harness_imports, harness_import_items,"
                    + " harness_dsh_v4_sessions, harness_dsh_v4_session_edges,"
                    + " harness_dsh_v4_events, harness_dsh_v4_tasks,"
                    + " harness_dsh_v4_todos, harness_dsh_v4_subagents,"
                    + " harness_dsh_v4_attachments,"
                    + " harness_raw_snapshots, harness_raw_frames TO \"" + appRole + "\"");
            statement.execute("GRANT SELECT ON TABLE files, blob_objects TO \"" + appRole + "\"");
        }

        DataSource appDataSource = new DriverManagerDataSource(
                database.jdbcUrl(), appRole, appPassword);
        store = new JdbcHarnessHistoryStore(
                new JdbcTemplate(appDataSource),
                new DataSourceTransactionManager(appDataSource));
        ingress = new JdbcHarnessIngressStore(
                new JdbcTemplate(appDataSource),
                new DataSourceTransactionManager(appDataSource));
        domainStore = new JdbcHarnessDomainStore(
                new JdbcTemplate(appDataSource),
                new DataSourceTransactionManager(appDataSource));
        rawSnapshots = new InMemoryHarnessRawSnapshotStore();
    }

    @BeforeEach
    void seedWorkspaceAndCleanHistory() {
        adminJdbc.execute("TRUNCATE harness_raw_frames, harness_raw_snapshots,"
                + " harness_dsh_v4_attachments,"
                + " harness_dsh_v4_subagents, harness_dsh_v4_todos,"
                + " harness_dsh_v4_tasks, harness_dsh_v4_events,"
                + " harness_dsh_v4_session_edges, harness_dsh_v4_sessions,"
                + " harness_import_items, harness_imports,"
                + " harness_attachment_links, harness_event_chunks,"
                + " harness_events, harness_sessions, harness_sources, files, blob_objects CASCADE");
        workspace = UUID.randomUUID();
        otherWorkspace = UUID.randomUUID();
        owner = UUID.randomUUID();
        adminJdbc.update("INSERT INTO users (id, email, password_hash, username)"
                        + " VALUES (?, ?, 'x', ?)",
                owner, "harness-" + owner + "@example.test",
                "h-" + owner.toString().substring(0, 20));
        adminJdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "harness-" + workspace);
        adminJdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                otherWorkspace, "harness-other-" + otherWorkspace);
    }

    @Test
    void importsFiveTablesAndRepeatsAreSkipped() {
        seedMaterializedFile(workspace);
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        HarnessImportService service = service(fixture);

        HarnessImportService.ImportReport first =
                service.run(owner.toString(), workspace, false);
        HarnessImportService.ImportReport second =
                service.run(owner.toString(), workspace, false);

        assertEquals(1, first.imported());
        assertEquals(1, first.failed());
        assertEquals(1, second.skipped());
        assertEquals(1, count("harness_sources"));
        assertEquals(1, count("harness_sessions"));
        assertEquals(3, count("harness_events"));
        assertEquals(5, count("harness_event_chunks"));
        assertEquals(4, count("harness_attachment_links"));
        assertEquals("hash-v1", adminJdbc.queryForObject(
                "SELECT source_hash FROM harness_sessions", String.class));
        assertEquals("cursor-1", adminJdbc.queryForObject(
                "SELECT cursor FROM harness_sessions", String.class));
        assertNotNull(adminJdbc.queryForObject(
                "SELECT last_import_at FROM harness_sources", java.sql.Timestamp.class));
    }

    @Test
    void unchangedEventsAreRetainedWhenLaterSourceAddsOne() {
        seedMaterializedFile(workspace);
        HarnessImportFixture fixture = HarnessImportFixture.single();
        HarnessImportService service = service(fixture);

        service.run(owner.toString(), workspace, false);
        fixture.appendEvent("s1", new HarnessSourceAdapter.SourceEvent(
                "e2", 2, "assistant", "message", "second event", null,
                Instant.EPOCH.plusSeconds(2), "hash-e2", List.of()));

        HarnessImportService.ImportReport report =
                service.run(owner.toString(), workspace, false);

        assertEquals(1, report.imported());
        assertEquals(2, count("harness_events"));
        assertEquals(2, adminJdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_events WHERE source_event_id IN ('e1','e2')",
                Integer.class));
    }

    @Test
    void rlsHidesRowsFromAnotherWorkspace() throws SQLException {
        seedMaterializedFile(workspace);
        HarnessImportService service = service(HarnessImportFixture.standard());
        service.run(owner.toString(), workspace, false);

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword)) {
            connection.setAutoCommit(false);
            setWorkspace(connection, otherWorkspace);
            assertEquals(0, countAsApp(connection, "harness_sources"));
            assertEquals(0, countAsApp(connection, "harness_sessions"));
            assertEquals(0, countAsApp(connection, "harness_events"));
            assertEquals(0, countAsApp(connection, "harness_event_chunks"));
            assertEquals(0, countAsApp(connection, "harness_attachment_links"));
            assertEquals(0, countAsApp(connection, "harness_imports"));
            assertEquals(0, countAsApp(connection, "harness_import_items"));
            connection.rollback();
        }
    }

    @Test
    void materializedFileMustBelongToTheCurrentWorkspace() {
        seedMaterializedFile(otherWorkspace);
        HarnessImportService.ImportReport report = service(HarnessImportFixture.standard())
                .run(owner.toString(), workspace, false);

        assertEquals(1, report.failed());
        assertEquals(1, count("harness_sessions"));
        assertEquals(1, rejectedArtifactLinks());
    }

    @Test
    void materializedFileMustBeActive() {
        seedMaterializedFile(workspace);
        adminJdbc.update("UPDATE files SET status = 'deleted', deleted_at = NOW() WHERE id = ?",
                HarnessImportFixture.MATERIALIZED_FILE_ID);

        HarnessImportService.ImportReport report = service(HarnessImportFixture.standard())
                .run(owner.toString(), workspace, false);

        assertEquals(1, report.failed());
        assertEquals(1, count("harness_sessions"));
        assertEquals(1, rejectedArtifactLinks());
    }

    @Test
    void materializedFileMustHaveCommittedBlob() {
        seedMaterializedFile(workspace);
        adminJdbc.update("UPDATE blob_objects b SET status = 'missing'"
                        + " FROM files f WHERE f.blob_id = b.id AND f.id = ?",
                HarnessImportFixture.MATERIALIZED_FILE_ID);

        HarnessImportService.ImportReport report = service(HarnessImportFixture.standard())
                .run(owner.toString(), workspace, false);

        assertEquals(1, report.failed());
        assertEquals(1, count("harness_sessions"));
        assertEquals(1, rejectedArtifactLinks());
    }

    @Test
    void forceRlsIsEnabledOnAllHarnessTables() {
        for (String table : List.of(
                "harness_sources",
                "harness_sessions",
                "harness_events",
                "harness_event_chunks",
                "harness_attachment_links",
                "harness_imports",
                "harness_import_items")) {
            Boolean enabled = adminJdbc.queryForObject(
                    "SELECT relrowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, "public." + table);
            Boolean forced = adminJdbc.queryForObject(
                    "SELECT relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, "public." + table);
            assertTrue(Boolean.TRUE.equals(enabled), table + " must enable RLS");
            assertTrue(Boolean.TRUE.equals(forced), table + " must force RLS");
        }
    }

    @Test
    void rlsRejectsCrossWorkspaceInsert() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), appRole, appPassword)) {
            connection.setAutoCommit(false);
            setWorkspace(connection, workspace);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO harness_sources"
                            + " (id, workspace_id, source_kind, source_id, label, owner_user_id)"
                            + " VALUES (?, ?, 'fixture', 'cross-workspace', 'cross', ?)")) {
                statement.setObject(1, UUID.randomUUID());
                statement.setObject(2, otherWorkspace);
                statement.setObject(3, owner);
                assertThrows(SQLException.class, statement::executeUpdate);
            }
            connection.rollback();
        }
    }

    @Test
    void recordsImportJobDetectionAndFormatDomain() {
        seedMaterializedFile(workspace);
        HarnessImportService.ImportReport report =
                service(HarnessImportFixture.standard()).run(owner.toString(), workspace, false);

        assertEquals(1, report.imported());
        assertEquals(1, report.failed());
        assertEquals(1, count("harness_imports"));
        assertEquals(2, count("harness_import_items"));
        assertEquals("completed_with_failures", adminJdbc.queryForObject(
                "SELECT status FROM harness_imports", String.class));
        assertEquals("fixture.session", adminJdbc.queryForObject(
                "SELECT s.format_family FROM harness_sessions hs"
                        + " JOIN harness_sources s ON s.id = hs.source_id", String.class));
        assertEquals(1, adminJdbc.queryForObject(
                "SELECT source_format_version FROM harness_sessions", Integer.class));
        assertEquals("full", adminJdbc.queryForObject(
                "SELECT completeness FROM harness_sessions", String.class));
        assertEquals("harness_fixture_v1", adminJdbc.queryForObject(
                "SELECT projection_domain FROM harness_sessions", String.class));
    }

    @Test
    void writesDshV4DomainTreeTasksTodosAndCatalogCrosscheck() throws Throwable {
        Path root = temp.resolve("sessions/--H-test--/root");
        HarnessZstdFixture.write(root.resolve("session.v4.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":4,\"id\":\"root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000,"
                        + "\"cwd\":\"H:/work\"}",
                "{\"type\":\"team/task\",\"seq\":1,\"data\":{\"version\":2,"
                        + "\"teamId\":\"team-1\",\"task\":{\"id\":\"t1\","
                        + "\"revision\":1,\"subject\":\"S\",\"status\":\"in_progress\","
                        + "\"blockedBy\":[],\"writeScopes\":[]}}}",
                "{\"type\":\"todo/write\",\"seq\":2,\"data\":{\"todos\":["
                        + "{\"content\":\"one\",\"status\":\"pending\"}]}}",
                "{\"type\":\"subagent/catalog\",\"seq\":3,\"data\":{"
                        + "\"childId\":\"child\",\"label\":\"Worker\"}}");
        Path child = temp.resolve("sessions/--H-test--/child");
        HarnessZstdFixture.write(child.resolve("session.v4.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":4,\"id\":\"child\","
                        + "\"parentSession\":\"root\",\"origin\":\"subagent\","
                        + "\"delegationDepth\":1,\"createdAt\":2000}");

        HarnessImportService.ImportReport report =
                service(new DshHarnessSourceAdapter(temp)).run(owner.toString(), workspace, false);

        assertEquals(2, report.imported());
        assertEquals(2, count("harness_dsh_v4_sessions"));
        assertEquals(1, count("harness_dsh_v4_session_edges"));
        assertEquals(1, count("harness_dsh_v4_tasks"));
        assertEquals(1, count("harness_dsh_v4_todos"));
        assertEquals(1, count("harness_dsh_v4_subagents"));
        assertEquals(Boolean.TRUE, adminJdbc.queryForObject(
                "SELECT edge_matched FROM harness_dsh_v4_subagents", Boolean.class));
        assertEquals("root", adminJdbc.queryForObject(
                "SELECT parent_session_id FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'child'", String.class));
        assertEquals(0, count("sessions"));
        assertEquals(0, count("workspace_tasks"));
        assertEquals(0, count("team_tasks"));
    }

    @Test
    void replayRebuildsDeletedProjectionAndMissingRawFails() throws Throwable {
        Path root = temp.resolve("sessions/--H-test--/replay-root");
        HarnessZstdFixture.write(root.resolve("session.v4.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":4,\"id\":\"replay-root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"team/task\",\"seq\":1,\"data\":{\"version\":2,"
                        + "\"teamId\":\"team-1\",\"task\":{\"id\":\"t1\","
                        + "\"revision\":1,\"subject\":\"S\",\"status\":\"in_progress\","
                        + "\"blockedBy\":[],\"writeScopes\":[]}}}",
                "{\"type\":\"todo/write\",\"seq\":2,\"data\":{\"todos\":["
                        + "{\"content\":\"todo\",\"status\":\"pending\"}]}}",
                "{\"type\":\"approval/asked\",\"seq\":3,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"approval/decided\",\"seq\":4,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"job/registered\",\"seq\":5,\"data\":{\"id\":\"j1\"}}",
                "{\"type\":\"job/settled\",\"seq\":6,\"data\":{\"id\":\"j1\"}}");
        HarnessImportService.ImportReport report =
                service(new DshHarnessSourceAdapter(temp)).run(owner.toString(), workspace, false);
        assertEquals(1, report.imported());
        HarnessRawSnapshotStore.Snapshot before =
                rawSnapshots.find(workspace, "replay-root").orElseThrow();
        assertEquals(2, before.frameCount());
        assertTrue(before.byteSize() > 0);
        assertEquals(7, before.eventCount());

        domainStore.deleteDshV4(workspace, "replay-root");
        assertEquals(0, domainStore.stats(workspace, "replay-root").events());

        HarnessReplayService replay = new HarnessReplayService(
                rawSnapshots, domainStore, mock(AuditLogger.class));
        HarnessReplayService.ReplayResult result =
                replay.replay(workspace, "replay-root", owner.toString());
        assertEquals(7, result.events());
        assertEquals(1, result.tasks());
        assertEquals(1, result.todos());
        assertEquals(before.projectionHash(), result.projectionHash());
        assertEquals(7, domainStore.stats(workspace, "replay-root").events());
        assertEquals(0, count("sessions"));
        assertEquals(0, count("workspace_tasks"));
        assertEquals(0, count("team_tasks"));

        rawSnapshots.remove(workspace, "replay-root");
        HarnessReplayException missing = assertThrows(HarnessReplayException.class,
                () -> replay.replay(workspace, "replay-root", owner.toString()));
        assertEquals("HARNESS_RAW_MISSING", missing.code());
    }

    private HarnessImportService service(HarnessSourceAdapter adapter) {
        return new HarnessImportService(
                store,
                adapter,
                (principal, kind) -> {
                },
                event -> {
                },
                null,
                null,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC),
                60_000L,
                ingress,
                domainStore,
                rawSnapshots);
    }

    private void seedMaterializedFile(UUID fileWorkspace) {
        String sha = (UUID.randomUUID().toString() + UUID.randomUUID())
                .replace("-", "");
        UUID blobId = UUID.randomUUID();
        String storageKey = "objects/" + sha;
        adminJdbc.update(
                "INSERT INTO blob_objects"
                        + " (id, sha256, size_bytes, mime_type, storage_backend, storage_key,"
                        + " storage_format, status, verified_at)"
                        + " VALUES (?, ?, 24, 'application/octet-stream', 'local', ?, 1,"
                        + " 'committed', NOW())",
                blobId, sha, storageKey);
        adminJdbc.update(
                "INSERT INTO files"
                        + " (id, blob_id, owner_user_id, workspace_id, filename, kind, status)"
                        + " VALUES (?, ?, ?, ?, 'artifact.bin', 'harness_attachment', 'active')",
                HarnessImportFixture.MATERIALIZED_FILE_ID, blobId, owner, fileWorkspace);
    }

    private int count(String table) {
        Integer value = adminJdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private int rejectedArtifactLinks() {
        Integer value = adminJdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_attachment_links"
                        + " WHERE status = 'rejected'"
                        + " AND source_ref = 'sessions/s1/artifact.bin'",
                Integer.class);
        return value == null ? 0 : value;
    }

    private static void setWorkspace(Connection connection, UUID workspaceId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT set_config('app.workspace_id', ?, true)")) {
            statement.setString(1, workspaceId.toString());
            statement.execute();
        }
    }

    private static int countAsApp(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            result.next();
            return result.getInt(1);
        }
    }
}
