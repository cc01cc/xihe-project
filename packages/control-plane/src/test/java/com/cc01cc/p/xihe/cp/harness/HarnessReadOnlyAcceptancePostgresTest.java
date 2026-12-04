package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.files.BlobStorageRoot;
import com.cc01cc.p.xihe.cp.files.BlobStoreRegistry;
import com.cc01cc.p.xihe.cp.files.FileStorageRouter;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.LocalBlobStore;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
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
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * task-1887 independent read-only acceptance against PostgreSQL, CP files and
 * the real DSH adapter. The class is skipped only when Docker is unavailable.
 */
class HarnessReadOnlyAcceptancePostgresTest {

    private static final List<String> NATIVE_TABLES = List.of(
            "sessions",
            "messages",
            "chat_runs",
            "session_participants",
            "workspace_tasks",
            "team_tasks");

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static LocalBlobStore blobs;
    private static FileStorageService files;
    private static JdbcHarnessHistoryStore history;
    private static JdbcHarnessIngressStore ingress;
    private static JdbcHarnessDomainStore domains;
    private static JdbcHarnessRawSnapshotStore rawSnapshots;

    @TempDir
    static Path tempDir;

    private UUID owner;
    private UUID workspace;

    @BeforeAll
    static void migrateAndWireStorage() {
        Assumptions.assumeTrue(
                DockerClientFactory.instance().isDockerAvailable(),
                "Docker/Testcontainers is unavailable; task-1887 PostgreSQL acceptance skipped");
        database = TestDatabaseProvider.emptyDatabase("harness1887");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);

        Path blobRoot = tempDir.resolve("blobs");
        BlobStoreRegistry registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(blobRoot, 64L * 1024 * 1024)));
        blobs = (LocalBlobStore) registry.requireAvailableStore(
                BlobStorageRoot.DEFAULT_ROOT_ID);
        files = new FileStorageService(
                registry,
                new FileStorageRouter(registry),
                jdbc,
                new DataSourceTransactionManager(dataSource),
                new ObjectMapper());
        history = new JdbcHarnessHistoryStore(
                jdbc, new DataSourceTransactionManager(dataSource));
        ingress = new JdbcHarnessIngressStore(
                jdbc, new DataSourceTransactionManager(dataSource));
        domains = new JdbcHarnessDomainStore(
                jdbc, new DataSourceTransactionManager(dataSource));
        rawSnapshots = new JdbcHarnessRawSnapshotStore(
                jdbc, new DataSourceTransactionManager(dataSource), files);
    }

    @BeforeEach
    void reset() throws Exception {
        for (String key : blobs.listObjectKeys()) {
            blobs.delete(key);
        }
        jdbc.execute("TRUNCATE harness_raw_frames, harness_raw_snapshots,"
                + " harness_dsh_v4_attachments, harness_dsh_v4_subagents,"
                + " harness_dsh_v4_todos, harness_dsh_v4_tasks,"
                + " harness_dsh_v4_events, harness_dsh_v4_session_edges,"
                + " harness_dsh_v4_sessions, harness_import_items, harness_imports,"
                + " harness_attachment_links, harness_event_chunks, harness_events,"
                + " harness_sessions, harness_sources, files, blob_objects CASCADE");
        owner = UUID.randomUUID();
        workspace = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username)"
                        + " VALUES (?, ?, 'x', ?)",
                owner, "accept-" + owner + "@example.test",
                "accept-" + owner.toString().substring(0, 18));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "accept-" + workspace);
    }

    @Test
    void importsDshDomainAndReplaysWithoutWritingNativeState() throws Throwable {
        Path source = tempDir.resolve("source");
        writeDshSession(source, "root", "", 0, rootEvents());
        writeDshSession(source, "child", "root", 1,
                "{\"type\":\"user/message\",\"seq\":1,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"child work\"}]}}");
        writeDshSession(source, "grandchild", "child", 2,
                "{\"type\":\"user/message\",\"seq\":1,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"grandchild work\"}]}}");

        Map<String, Integer> nativeBefore = nativeCounts();
        HarnessImportService.ImportReport report = service(source)
                .run(owner.toString(), workspace, false);

        assertEquals(3, report.imported(), report.toString());
        assertNativeCounts(nativeBefore);
        assertEquals(3, count("harness_sessions"));
        assertEquals(3, count("harness_dsh_v4_sessions"));
        assertEquals(2, count("harness_dsh_v4_session_edges"));
        assertEquals(2, count("harness_dsh_v4_tasks"));
        assertEquals(1, count("harness_dsh_v4_todos"));
        assertEquals(1, count("harness_dsh_v4_subagents"));
        assertEquals(3, count("harness_raw_snapshots"));
        assertTrue(count("harness_dsh_v4_events") > 0);

        assertEquals("root", jdbc.queryForObject(
                "SELECT parent_session_id FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'child'", String.class));
        assertEquals("child", jdbc.queryForObject(
                "SELECT parent_session_id FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'grandchild'", String.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT delegation_depth FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'child'", Integer.class));
        assertEquals(2, jdbc.queryForObject(
                "SELECT delegation_depth FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'grandchild'", Integer.class));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT edge_matched FROM harness_dsh_v4_subagents"
                        + " WHERE child_session_id = 'child'", Boolean.class));

        assertEquals(2, jdbc.queryForObject(
                "SELECT revision FROM harness_dsh_v4_tasks WHERE task_id = 't1'",
                Integer.class));
        assertEquals("in_progress", jdbc.queryForObject(
                "SELECT status FROM harness_dsh_v4_tasks WHERE task_id = 't1'",
                String.class));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT deleted FROM harness_dsh_v4_tasks WHERE task_id = 't2'",
                Boolean.class));
        assertEquals("latest", jdbc.queryForObject(
                "SELECT content FROM harness_dsh_v4_todos"
                        + " WHERE session_id = (SELECT id FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'root')",
                String.class));
        assertEquals(6, jdbc.queryForObject(
                "SELECT snapshot_seq FROM harness_dsh_v4_todos"
                        + " WHERE session_id = (SELECT id FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'root')",
                Integer.class));

        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_dsh_v4_events e"
                        + " JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + " WHERE s.source_session_id = 'root'"
                        + " AND e.event_type IN ('approval/asked','approval/decided')",
                Integer.class));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_dsh_v4_events e"
                        + " JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + " WHERE s.source_session_id = 'root'"
                        + " AND e.event_type IN ('job/registered','job/settled')",
                Integer.class));
        String changes = jdbc.queryForObject(
                "SELECT e.data_json FROM harness_dsh_v4_events e"
                        + " JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + " WHERE s.source_session_id = 'root'"
                        + " AND e.event_type = 'workspace/changes'",
                String.class);
        assertNotNull(changes);
        assertTrue(changes.contains("\"turn\""));
        assertFalse(changes.contains("\"diffs\""));
        String tool = jdbc.queryForObject(
                "SELECT e.data_json FROM harness_dsh_v4_events e"
                        + " JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + " WHERE s.source_session_id = 'root'"
                        + " AND e.event_type = 'tool/ptc-dispatch'",
                String.class);
        assertNotNull(tool);
        assertTrue(tool.contains("\"diffs\""));

        assertEquals(1, count("harness_raw_snapshots"
                , " WHERE source_session_id = 'root'"));
        HarnessRawSnapshotStore.Snapshot rootSnapshot =
                rawSnapshots.find(workspace, "root").orElseThrow();
        assertTrue(rootSnapshot.frameCount() >= 2);
        assertEquals(rootSnapshot.frameCount(), jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_raw_frames f"
                        + " JOIN harness_raw_snapshots s ON s.id = f.snapshot_id"
                        + " WHERE s.source_session_id = 'root'",
                Integer.class));
        List<Map<String, Object>> locators = jdbc.queryForList(
                "SELECT e.source_seq, e.frame_no, e.line_no FROM harness_dsh_v4_events e"
                        + " JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + " WHERE s.source_session_id = 'root'"
                        + " AND e.event_type <> 'session'");
        assertFalse(locators.isEmpty());
        for (Map<String, Object> locator : locators) {
            assertTrue(((Number) locator.get("source_seq")).longValue() > 0);
            assertTrue(((Number) locator.get("frame_no")).intValue() > 0);
            assertTrue(((Number) locator.get("line_no")).intValue() > 0);
        }

        HarnessDomainStore.ProjectionStats original =
                domains.stats(workspace, "root");
        domains.deleteDshV4(workspace, "root");
        assertEquals(0, domains.stats(workspace, "root").sessions());
        HarnessReplayService.ReplayResult replay = new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class))
                .replay(workspace, "root", owner.toString());
        assertEquals(original.sessions(), replay.sessions());
        assertEquals(original.edges(), replay.edges());
        assertEquals(original.events(), replay.events());
        assertEquals(original.tasks(), replay.tasks());
        assertEquals(original.todos(), replay.todos());
        assertEquals(original.subagents(), replay.subagents());
        assertEquals(rootSnapshot.projectionHash(), replay.projectionHash());
        assertNativeCounts(nativeBefore);

        jdbc.update("UPDATE harness_raw_snapshots SET byte_hash = ?"
                        + " WHERE workspace_id = ? AND source_session_id = 'root'",
                "tampered", workspace);
        HarnessReplayException mismatch = assertThrows(
                HarnessReplayException.class,
                () -> new HarnessReplayService(
                        rawSnapshots, domains, mock(AuditLogger.class))
                        .replay(workspace, "root", owner.toString()));
        assertEquals("HARNESS_REPLAY_MISMATCH", mismatch.code());
        assertEquals(original.events(), domains.stats(workspace, "root").events());

        jdbc.update("DELETE FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND source_session_id = 'root'",
                workspace);
        HarnessReplayException missing = assertThrows(
                HarnessReplayException.class,
                () -> new HarnessReplayService(
                        rawSnapshots, domains, mock(AuditLogger.class))
                        .replay(workspace, "root", owner.toString()));
        assertEquals("HARNESS_RAW_MISSING", missing.code());
        assertNativeCounts(nativeBefore);
    }

    @Test
    void unsupportedMajorVersionWritesIngressOnlyAndNoProjection() throws Throwable {
        Path source = tempDir.resolve("v5-source");
        HarnessZstdFixture.write(
                source.resolve("sessions/session-v5/session.v5.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":5,\"id\":\"v5-root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"user/message\",\"seq\":1,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"unsupported\"}]}}");

        Map<String, Integer> nativeBefore = nativeCounts();
        HarnessImportService.ImportReport report = service(source)
                .run(owner.toString(), workspace, false);

        assertEquals(1, report.failed(), report.toString());
        assertEquals("HARNESS_FORMAT_UNSUPPORTED",
                report.outcomes().getFirst().errorCode());
        assertEquals(0, count("harness_sessions"));
        assertEquals(0, count("harness_events"));
        assertEquals(0, count("harness_dsh_v4_sessions"));
        assertEquals(0, count("harness_raw_snapshots"));
        assertEquals(1, count("harness_imports"));
        assertEquals(1, count("harness_import_items"));
        assertEquals(5, jdbc.queryForObject(
                "SELECT format_version FROM harness_import_items",
                Integer.class));
        assertNativeCounts(nativeBefore);
    }

    @Test
    void v5ProbeLeavesAnExistingV4DomainReadOnly() throws Throwable {
        Path v4Source = tempDir.resolve("v4-source");
        writeDshSession(v4Source, "root-v4", "", 0,
                "{\"type\":\"user/message\",\"seq\":1,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"v4 only\"}]}}");
        HarnessImportService.ImportReport v4 = service(v4Source)
                .run(owner.toString(), workspace, false);
        assertEquals(1, v4.imported(), v4.toString());
        String sessionId = jdbc.queryForObject(
                "SELECT id::text FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'root-v4'", String.class);
        Integer eventCount = count("harness_dsh_v4_events",
                " WHERE session_id = '" + sessionId + "'");
        assertEquals(2, eventCount);

        Path v5Source = tempDir.resolve("other-v5-source");
        HarnessZstdFixture.write(
                v5Source.resolve("sessions/session-v5/session.v5.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":5,\"id\":\"v5-root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"user/message\",\"seq\":1,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"must not land\"}]}}");
        HarnessImportService.ImportReport v5 = service(v5Source)
                .run(owner.toString(), workspace, false);

        assertEquals(1, v5.failed(), v5.toString());
        assertEquals("HARNESS_FORMAT_UNSUPPORTED",
                v5.outcomes().getFirst().errorCode());
        assertEquals(sessionId, jdbc.queryForObject(
                "SELECT id::text FROM harness_dsh_v4_sessions"
                        + " WHERE source_session_id = 'root-v4'", String.class));
        assertEquals(eventCount, count("harness_dsh_v4_events"
                , " WHERE session_id = '" + sessionId + "'"));
        assertEquals(0, count("harness_dsh_v4_sessions"
                , " WHERE source_session_id = 'v5-root'"));
    }

    @Test
    void crossHarnessSearchKeepsSourceIdentityAndReadsBodyOnlyExplicitly()
            throws Throwable {
        HarnessImportService fixtureImport = new HarnessImportService(
                history,
                HarnessImportFixture.single(),
                (principal, kind) -> {
                },
                event -> {
                },
                null,
                null,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        assertEquals(1, fixtureImport.run(owner.toString(), workspace, false).imported());

        Path dshSource = tempDir.resolve("search-source");
        writeDshSession(dshSource, "search-root", "", 0,
                "{\"type\":\"session/title\",\"seq\":1,\"data\":{\"title\":\"Root search\"}}",
                "{\"type\":\"user/message\",\"seq\":2,\"data\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"dsh body\"}]}}");
        assertEquals(1, service(dshSource).run(owner.toString(), workspace, false).imported());

        HarnessHistoryReader reader = new HarnessHistoryReader(history);
        List<HarnessHistoryReader.SessionSearchHit> fixtureHits =
                reader.search(workspace, owner.toString(), "event");
        assertEquals(1, fixtureHits.size());
        assertTrue(fixtureHits.getFirst().eventBodyMatched());
        assertEquals(1, fixtureHits.getFirst().matchedEventCount());
        assertEquals("fixture", fixtureHits.getFirst().sourceKind());
        assertEquals("fixture.session", fixtureHits.getFirst().formatFamily());
        assertEquals(1, fixtureHits.getFirst().formatVersion());
        List<HarnessHistoryReader.SessionSearchHit> dshHits =
                reader.search(workspace, owner.toString(), "Root search");
        assertEquals(1, dshHits.size());
        assertEquals("dsh", dshHits.getFirst().sourceKind());
        assertEquals(4, dshHits.getFirst().formatVersion());
        assertFalse(dshHits.getFirst().eventBodyMatched());
        assertEquals(
                Set.of("session", "sourceKind", "formatFamily", "formatVersion",
                        "eventBodyMatched", "matchedEventCount"),
                Set.of(java.util.Arrays.stream(
                                HarnessHistoryReader.SessionSearchHit.class
                                        .getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName)
                        .toArray(String[]::new)));

        List<Map<String, Object>> sources = jdbc.queryForList(
                "SELECT hs.id::text AS session_id, hs.source_session_id,"
                        + " s.source_kind, hs.source_format_version"
                        + " FROM harness_sessions hs"
                        + " JOIN harness_sources s ON s.id = hs.source_id");
        assertEquals(2, sources.size());
        assertTrue(sources.stream().anyMatch(row ->
                "fixture".equals(row.get("source_kind"))
                        && Integer.valueOf(1).equals(row.get("source_format_version"))));
        assertTrue(sources.stream().anyMatch(row ->
                "dsh".equals(row.get("source_kind"))
                        && Integer.valueOf(4).equals(row.get("source_format_version"))));

        Map<String, Object> fixtureRow = sources.stream()
                .filter(row -> "fixture".equals(row.get("source_kind")))
                .findFirst().orElseThrow();
        HarnessHistoryReader.SessionDetail fixtureDetail = reader.read(
                workspace, UUID.fromString((String) fixtureRow.get("session_id")),
                owner.toString()).orElseThrow();
        assertTrue(fixtureDetail.events().stream()
                .anyMatch(event -> event.event().contentText().contains("single event")));
        assertTrue(reader.search(workspace, UUID.randomUUID().toString(), "event").isEmpty());
    }

    private HarnessImportService service(Path source) {
        return new HarnessImportService(
                history,
                new DshHarnessSourceAdapter(source),
                (principal, kind) -> {
                },
                event -> {
                },
                null,
                null,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC),
                60_000L,
                ingress,
                domains,
                rawSnapshots);
    }

    private Map<String, Integer> nativeCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : NATIVE_TABLES) {
            counts.put(table, count(table));
        }
        return counts;
    }

    private void assertNativeCounts(Map<String, Integer> expected) {
        assertEquals(expected, nativeCounts(), "external history changed XH native rows");
    }

    private int count(String table) {
        return count(table, "");
    }

    private int count(String table, String suffix) {
        Integer value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + table + suffix, Integer.class);
        return value == null ? 0 : value;
    }

    private static void writeDshSession(
            Path root, String id, String parent, int depth, String... events)
            throws Throwable {
        List<String> lines = new ArrayList<>();
        lines.add("{\"type\":\"session\",\"version\":4,\"id\":\"" + id + "\","
                + (parent.isBlank() ? "" : "\"parentSession\":\"" + parent + "\","
                        + "\"origin\":\"subagent\",")
                + "\"delegationDepth\":" + depth + ",\"createdAt\":1000,"
                + "\"cwd\":\"H:/work\"}");
        lines.addAll(List.of(events));
        HarnessZstdFixture.write(root.resolve("sessions/session-" + id
                + "/session.v4.jsonl.zstd"), lines.toArray(String[]::new));
    }

    private static String[] rootEvents() {
        return new String[] {
                "{\"type\":\"session/title\",\"seq\":1,\"data\":{\"title\":\"Root work\"}}",
                task(2, "t1", 1, "pending"),
                task(3, "t1", 2, "in_progress"),
                task(4, "t2", 1, "deleted"),
                "{\"type\":\"todo/write\",\"seq\":5,\"data\":{\"todos\":["
                        + "{\"content\":\"old\",\"status\":\"pending\"}]}}",
                "{\"type\":\"todo/write\",\"seq\":6,\"data\":{\"todos\":["
                        + "{\"content\":\"latest\",\"status\":\"completed\"}]}}",
                "{\"type\":\"subagent/catalog\",\"seq\":7,\"data\":{"
                        + "\"childId\":\"child\",\"label\":\"Worker\",\"mode\":\"builder\"}}",
                "{\"type\":\"approval/asked\",\"seq\":8,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"approval/decided\",\"seq\":9,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"job/registered\",\"seq\":10,\"data\":{\"id\":\"j1\"}}",
                "{\"type\":\"job/settled\",\"seq\":11,\"data\":{\"id\":\"j1\"}}",
                "{\"type\":\"workspace/changes\",\"seq\":12,\"data\":{\"turn\":7}}",
                "{\"type\":\"tool/ptc-dispatch\",\"seq\":13,\"data\":{\"name\":\"edit\","
                        + "\"meta\":{\"diffs\":[{\"path\":\"a.txt\"}],"
                        + "\"files\":[\"a.txt\"]}}}",
                "{\"type\":\"assistant/message\",\"seq\":14,\"data\":{\"message\":{"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}}}"
        };
    }

    private static String task(
            long seq, String taskId, long revision, String status) {
        return "{\"type\":\"team/task\",\"seq\":" + seq + ",\"data\":{\"version\":2,"
                + "\"teamId\":\"team-1\",\"task\":{\"id\":\"" + taskId + "\","
                + "\"revision\":" + revision + ",\"subject\":\"S\","
                + "\"description\":\"D\",\"status\":\"" + status + "\","
                + "\"blockedBy\":[],\"writeScopes\":[]}}}";
    }
}
