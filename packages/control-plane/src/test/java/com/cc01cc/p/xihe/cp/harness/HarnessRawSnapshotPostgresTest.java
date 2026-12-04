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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Real PostgreSQL + LocalBlobStore contract for raw snapshots and replay. */
class HarnessRawSnapshotPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static LocalBlobStore blobs;
    private static FileStorageService files;
    private static JdbcHarnessRawSnapshotStore rawSnapshots;
    private static JdbcHarnessDomainStore domains;
    private static Path blobRoot;

    @TempDir
    static Path tempDir;

    private UUID workspace;
    private UUID owner;
    private UUID sourceId;

    @BeforeAll
    static void migrate() {
        Assumptions.assumeTrue(
                DockerClientFactory.instance().isDockerAvailable(),
                "Docker/Testcontainers is unavailable; PostgreSQL contract test skipped");
        database = TestDatabaseProvider.emptyDatabase("harness1886");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        blobRoot = tempDir.resolve("blobs");
        BlobStoreRegistry registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(blobRoot, 64 * 1024 * 1024)));
        blobs = (LocalBlobStore) registry.requireAvailableStore(
                BlobStorageRoot.DEFAULT_ROOT_ID);
        files = new FileStorageService(registry, new FileStorageRouter(registry), jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
        rawSnapshots = new JdbcHarnessRawSnapshotStore(
                jdbc, new DataSourceTransactionManager(dataSource), files);
        domains = new JdbcHarnessDomainStore(
                jdbc, new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void seed() throws Exception {
        for (String key : blobs.listObjectKeys()) {
            blobs.delete(key);
        }
        jdbc.execute("TRUNCATE harness_raw_frames, harness_raw_snapshots,"
                + " harness_dsh_v4_attachments, harness_dsh_v4_subagents,"
                + " harness_dsh_v4_todos, harness_dsh_v4_tasks, harness_dsh_v4_events,"
                + " harness_dsh_v4_session_edges, harness_dsh_v4_sessions,"
                + " harness_import_items, harness_imports,"
                + " harness_attachment_links, harness_event_chunks, harness_events,"
                + " harness_sessions, harness_sources, files, blob_objects CASCADE");
        workspace = UUID.randomUUID();
        owner = UUID.randomUUID();
        sourceId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username)"
                + " VALUES (?, ?, 'x', ?)",
                owner, "raw-" + owner + "@example.test",
                "raw-" + owner.toString().substring(0, 20));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "raw-" + workspace);
        jdbc.update("INSERT INTO harness_sources"
                        + " (id, workspace_id, source_kind, source_id, label, owner_user_id)"
                        + " VALUES (?, ?, 'dsh', 'dsh-blob-test', 'DSH', ?)",
                sourceId, workspace, owner);
    }

    @Test
    void rawBytesLandInBlobStoreAndReplayWorksAfterSourceDeletion() throws Throwable {
        Path source = tempDir.resolve("source/session.v4.jsonl.zstd");
        HarnessZstdFixture.write(source,
                "{\"type\":\"session\",\"version\":4,\"id\":\"blob-root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"team/task\",\"seq\":1,\"data\":{\"version\":2,"
                        + "\"teamId\":\"team-1\",\"task\":{\"id\":\"t1\","
                        + "\"revision\":1,\"subject\":\"S\",\"status\":\"in_progress\","
                        + "\"blockedBy\":[],\"writeScopes\":[]}}}",
                "{\"type\":\"todo/write\",\"seq\":2,\"data\":{\"todos\":["
                        + "{\"content\":\"todo\",\"status\":\"pending\"}]}}");
        byte[] bytes = Files.readAllBytes(source);
        List<HarnessZstd.Frame> frames = HarnessZstd.frames(
                bytes, DshHarnessSourceAdapter.MAX_OUTPUT_BYTES);
        DshV4Domain domain = new DshV4DomainReader().readFrames(
                frames.stream().map(HarnessZstd.Frame::uncompressed).toList(), "blob-root");
        HarnessRawSnapshotStore.SaveRequest request = new HarnessRawSnapshotStore.SaveRequest(
                workspace, sourceId, owner, "blob-root",
                HarnessFormatRegistry.of(List.of(new DshHarnessSourceAdapter(tempDir)))
                        .matrix().getFirst(),
                new HarnessSourceAdapter.RawSnapshot(
                        bytes, HarnessProjectionHash.sha256(bytes),
                        "{\"type\":\"session\",\"version\":4,\"id\":\"blob-root\"}",
                        frames.stream().map(frame -> new HarnessSourceAdapter.RawFrame(
                                frame.frameNo(), frame.byteOffset(), frame.compressed().length,
                                HarnessProjectionHash.sha256(frame.compressed()),
                                frame.uncompressed().length, recordCount(frame))).toList()),
                domain.events().size(), domain.edges().size(), domain.tasks().size(),
                domain.todos().size(), domain.subagents().size(),
                HarnessProjectionHash.dshV4(domain));
        rawSnapshots.save(request);

        assertEquals(1, count("harness_raw_snapshots"));
        assertEquals(1, count("blob_objects"));
        assertEquals(1, count("files"));
        assertEquals(1, blobs.listObjectKeys().size());
        String storageKey = jdbc.queryForObject(
                "SELECT b.storage_key FROM blob_objects b JOIN files f ON f.blob_id = b.id",
                String.class);
        assertTrue(Files.exists(blobRoot.resolve("objects").resolve(storageKey)));
        assertEquals(0, columnCount("harness_raw_snapshots", "bytes"));
        assertEquals("harness_attachment", jdbc.queryForObject(
                "SELECT kind FROM files", String.class));

        domains.apply(workspace, sourceId, domain);
        Files.delete(source);
        domains.deleteDshV4(workspace, "blob-root");
        HarnessReplayService replay = new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class));
        HarnessReplayService.ReplayResult result =
                replay.replay(workspace, "blob-root", owner.toString());
        assertEquals(domain.events().size(), result.events());
        assertEquals(1, result.tasks());
        assertEquals(1, result.todos());
        assertEquals(request.projectionHash(), result.projectionHash());
        assertEquals(domain.events().size(), domains.stats(workspace, "blob-root").events());
    }

    @Test
    void missingRawAndRetentionRulesFailClosed() throws Throwable {
        Path source = tempDir.resolve("source2/session.v4.jsonl.zstd");
        HarnessZstdFixture.write(source,
                "{\"type\":\"session\",\"version\":4,\"id\":\"blob-root\","
                        + "\"delegationDepth\":0}");
        byte[] bytes = Files.readAllBytes(source);
        List<HarnessZstd.Frame> frames = HarnessZstd.frames(
                bytes, DshHarnessSourceAdapter.MAX_OUTPUT_BYTES);
        DshV4Domain domain = new DshV4DomainReader().readFrames(
                frames.stream().map(HarnessZstd.Frame::uncompressed).toList(), "blob-root");
        rawSnapshots.save(new HarnessRawSnapshotStore.SaveRequest(
                workspace, sourceId, owner, "blob-root",
                HarnessFormatRegistry.of(List.of(new DshHarnessSourceAdapter(tempDir)))
                        .matrix().getFirst(),
                new HarnessSourceAdapter.RawSnapshot(
                        bytes, HarnessProjectionHash.sha256(bytes), "{\"type\":\"session\"}",
                        List.of(new HarnessSourceAdapter.RawFrame(
                                1, 0, frames.getFirst().compressed().length,
                                HarnessProjectionHash.sha256(frames.getFirst().compressed()),
                                frames.getFirst().uncompressed().length,
                                recordCount(frames.getFirst())))),
                domain.events().size(), 0, 0, 0, 0, HarnessProjectionHash.dshV4(domain)));
        domains.apply(workspace, sourceId, domain);

        HarnessReplayService replay = new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class));
        jdbc.update("UPDATE harness_raw_snapshots SET storage_file_id = NULL");
        HarnessReplayException missing = assertThrows(HarnessReplayException.class,
                () -> replay.replay(workspace, "blob-root", owner.toString()));
        assertEquals("HARNESS_RAW_MISSING", missing.code());
        UUID fileId = jdbc.queryForObject("SELECT id FROM files", UUID.class);
        jdbc.update("UPDATE harness_raw_snapshots SET storage_file_id = ?", fileId);

        HarnessRawRetentionService retention = new HarnessRawRetentionService(
                rawSnapshots, domains, mock(AuditLogger.class));
        HarnessReplayException active = assertThrows(HarnessReplayException.class,
                () -> retention.cleanup(
                        workspace, "blob-root", owner.toString(), false, Instant.now()));
        assertEquals("HARNESS_RAW_RETENTION_ACTIVE", active.code());

        domains.deleteDshV4(workspace, "blob-root");
        HarnessReplayException rebuild = assertThrows(HarnessReplayException.class,
                () -> retention.cleanup(
                        workspace, "blob-root", owner.toString(), true, Instant.now()));
        assertEquals("HARNESS_RAW_REQUIRED_FOR_REBUILD", rebuild.code());

        domains.apply(workspace, sourceId, domain);
        HarnessRawRetentionService.CleanupResult purged = retention.cleanup(
                workspace, "blob-root", owner.toString(), true, Instant.now());
        assertTrue(purged.purged());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT deletion_state, storage_file_id, purged_at"
                        + " FROM harness_raw_snapshots WHERE source_session_id = 'blob-root'");
        assertEquals("purged", row.get("deletion_state"));
        assertNull(row.get("storage_file_id"));
        assertNotNull(row.get("purged_at"));
        assertEquals(0, count("harness_raw_frames"));
        assertEquals("deleted", jdbc.queryForObject(
                "SELECT status FROM files", String.class));
        HarnessReplayException gone = assertThrows(HarnessReplayException.class,
                () -> replay.replay(workspace, "blob-root", owner.toString()));
        assertEquals("HARNESS_RAW_MISSING", gone.code());
    }

    @Test
    void frameMetadataMismatchAndMissingFramesFailClosed() throws Throwable {
        saveStandardSnapshot("frame-check");
        HarnessReplayService replay = new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class));
        int events = domains.stats(workspace, "frame-check").events();

        jdbc.update("UPDATE harness_raw_frames SET compressed_hash = 'tampered'"
                + " WHERE frame_no = 1");
        HarnessReplayException hash = assertThrows(HarnessReplayException.class,
                () -> replay.replay(workspace, "frame-check", owner.toString()));
        assertEquals("HARNESS_REPLAY_MISMATCH", hash.code());
        assertTrue(hash.getMessage().contains("compressed hash mismatch"));
        assertEquals(events, domains.stats(workspace, "frame-check").events());

        jdbc.update("DELETE FROM harness_raw_frames WHERE frame_no = 1");
        HarnessReplayException missing = assertThrows(HarnessReplayException.class,
                () -> replay.replay(workspace, "frame-check", owner.toString()));
        assertEquals("HARNESS_REPLAY_MISMATCH", missing.code());
        assertTrue(missing.getMessage().contains("frame count mismatch"));
        assertEquals(events, domains.stats(workspace, "frame-check").events());
    }

    @Test
    void retentionSweepTombstonesAndSoftDeletesBlob() throws Throwable {
        saveStandardSnapshot("sweep");
        jdbc.update("UPDATE harness_raw_snapshots SET retain_until ="
                + " NOW() - INTERVAL '1 day' WHERE source_session_id = 'sweep'");
        HarnessRawRetentionService retention = new HarnessRawRetentionService(
                rawSnapshots, domains, mock(AuditLogger.class));

        HarnessRawRetentionService.SweepResult first = retention.sweep(Instant.now());

        assertTrue(first.purged() >= 1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT deletion_state, storage_file_id, purged_at"
                        + " FROM harness_raw_snapshots WHERE source_session_id = 'sweep'");
        assertEquals("purged", row.get("deletion_state"));
        assertNull(row.get("storage_file_id"));
        assertNotNull(row.get("purged_at"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_raw_frames WHERE snapshot_id ="
                        + " (SELECT id FROM harness_raw_snapshots"
                        + " WHERE source_session_id = 'sweep')", Integer.class));
        assertEquals("deleted", jdbc.queryForObject(
                "SELECT status FROM files", String.class));
        HarnessReplayException gone = assertThrows(HarnessReplayException.class,
                () -> new HarnessReplayService(rawSnapshots, domains, mock(AuditLogger.class))
                        .replay(workspace, "sweep", owner.toString()));
        assertEquals("HARNESS_RAW_MISSING", gone.code());

        HarnessRawRetentionService.SweepResult second = retention.sweep(Instant.now());
        assertEquals(0, second.purged());

        saveStandardSnapshot("sweep");
        assertEquals("retained", jdbc.queryForObject(
                "SELECT deletion_state FROM harness_raw_snapshots"
                        + " WHERE source_session_id = 'sweep'", String.class));
        assertEquals(1, new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class))
                .replay(workspace, "sweep", owner.toString()).tasks());
    }

    @Test
    void retentionSweepBlocksWhenProjectionIsMissing() throws Throwable {
        saveStandardSnapshot("blocked-sweep");
        domains.deleteDshV4(workspace, "blocked-sweep");
        jdbc.update("UPDATE harness_raw_snapshots SET retain_until ="
                + " NOW() - INTERVAL '1 day' WHERE source_session_id = 'blocked-sweep'");
        HarnessRawRetentionService retention = new HarnessRawRetentionService(
                rawSnapshots, domains, mock(AuditLogger.class));

        HarnessRawRetentionService.SweepResult result = retention.sweep(Instant.now());

        assertTrue(result.blocked() >= 1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT deletion_state, storage_file_id FROM harness_raw_snapshots"
                        + " WHERE source_session_id = 'blocked-sweep'");
        assertEquals("blocked", row.get("deletion_state"));
        assertNotNull(row.get("storage_file_id"));
        assertEquals("active", jdbc.queryForObject(
                "SELECT status FROM files", String.class));

        HarnessReplayService.ReplayResult replayed = new HarnessReplayService(
                rawSnapshots, domains, mock(AuditLogger.class))
                .replay(workspace, "blocked-sweep", owner.toString());
        assertEquals(1, replayed.tasks());
        assertEquals("retained", jdbc.queryForObject(
                "SELECT deletion_state FROM harness_raw_snapshots"
                        + " WHERE source_session_id = 'blocked-sweep'", String.class));
    }

    private void saveStandardSnapshot(String sourceSessionId) throws Throwable {
        Path source = tempDir.resolve(sourceSessionId + "/session.v4.jsonl.zstd");
        HarnessZstdFixture.write(source,
                "{\"type\":\"session\",\"version\":4,\"id\":\"" + sourceSessionId + "\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"team/task\",\"seq\":1,\"data\":{\"version\":2,"
                        + "\"teamId\":\"team-1\",\"task\":{\"id\":\"t1\","
                        + "\"revision\":1,\"subject\":\"S\",\"status\":\"in_progress\","
                        + "\"blockedBy\":[],\"writeScopes\":[]}}}",
                "{\"type\":\"todo/write\",\"seq\":2,\"data\":{\"todos\":["
                        + "{\"content\":\"todo\",\"status\":\"pending\"}]}}");
        byte[] bytes = Files.readAllBytes(source);
        List<HarnessZstd.Frame> frames = HarnessZstd.frames(
                bytes, DshHarnessSourceAdapter.MAX_OUTPUT_BYTES);
        DshV4Domain domain = new DshV4DomainReader().readFrames(
                frames.stream().map(HarnessZstd.Frame::uncompressed).toList(),
                sourceSessionId);
        rawSnapshots.save(new HarnessRawSnapshotStore.SaveRequest(
                workspace, sourceId, owner, sourceSessionId,
                HarnessFormatRegistry.of(List.of(new DshHarnessSourceAdapter(tempDir)))
                        .matrix().getFirst(),
                new HarnessSourceAdapter.RawSnapshot(
                        bytes, HarnessProjectionHash.sha256(bytes),
                        "{\"type\":\"session\",\"version\":4,\"id\":\""
                                + sourceSessionId + "\"}",
                        frames.stream().map(frame -> new HarnessSourceAdapter.RawFrame(
                                frame.frameNo(), frame.byteOffset(),
                                frame.compressed().length,
                                HarnessProjectionHash.sha256(frame.compressed()),
                                frame.uncompressed().length, recordCount(frame))).toList()),
                domain.events().size(), domain.edges().size(), domain.tasks().size(),
                domain.todos().size(), domain.subagents().size(),
                HarnessProjectionHash.dshV4(domain)));
        domains.apply(workspace, sourceId, domain);
    }

    private static int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private static int recordCount(HarnessZstd.Frame frame) {
        return (int) Arrays.stream(new String(frame.uncompressed(), StandardCharsets.UTF_8)
                        .split("\n", -1))
                .map(String::stripTrailing)
                .filter(line -> !line.isBlank())
                .count();
    }

    private static int columnCount(String table, String column) {
        Integer value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
                Integer.class, table, column);
        return value == null ? 0 : value;
    }
}
