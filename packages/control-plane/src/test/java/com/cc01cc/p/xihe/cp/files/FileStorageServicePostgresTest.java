package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileStorageServicePostgresTest {

    @TempDir
    static Path tempDir;

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static LocalBlobStore blobs;
    private static BlobStoreRegistry registry;
    private static FileStorageService service;
    private static Path blobRoot;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("file1818");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(database.jdbcUrl(),
                database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        blobRoot = tempDir.resolve("blobs");
        registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(blobRoot, 1024 * 1024)));
        blobs = (LocalBlobStore) registry.requireAvailableStore(
                BlobStorageRoot.DEFAULT_ROOT_ID);
        service = new FileStorageService(registry, new FileStorageRouter(registry), jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
    }

    @BeforeEach
    void cleanRows() throws Exception {
        for (String key : blobs.listObjectKeys()) {
            blobs.delete(key);
        }
        jdbc.execute("TRUNCATE harness_attachment_links, session_draft_files,"
                + " message_attachments, files, blob_objects CASCADE");
    }

    @Test
    void store_deduplicates_physical_bytes_but_keeps_two_logical_files() throws Exception {
        UUID owner = owner();
        byte[] content = "one immutable payload".getBytes(StandardCharsets.UTF_8);
        FileRecord first = service.store(new ByteArrayInputStream(content),
                request(owner, "first.txt"), 1024);
        FileRecord second = service.store(new ByteArrayInputStream(content),
                request(owner, "second.txt"), 1024);

        assertNotEquals(first.id(), second.id());
        assertEquals(first.blobId(), second.blobId());
        assertEquals(1, count("blob_objects"));
        assertEquals(2, count("files"));
        String key = jdbc.queryForObject(
                "SELECT storage_key FROM blob_objects", String.class);
        assertTrue(Files.exists(blobRoot.resolve("objects").resolve(key)));
        assertEquals(1, blobs.listObjectKeys().size());
    }

    @Test
    void canonical_schema_has_typed_bindings_and_no_storage_path() {
        assertEquals(1, tableCount("blob_objects"));
        assertEquals(1, tableCount("files"));
        assertEquals(1, tableCount("message_attachments"));
        assertEquals(1, tableCount("session_draft_files"));
        assertEquals(1, tableCount("harness_attachment_links"));
        assertEquals(0, tableCount("legacy_chat_attachment_files"));
        assertEquals(0, columnCount("files", "storage_path"));
        assertEquals(0, columnCount("legacy_chat_attachment_files", "storage_path"));
    }

    @Test
    void database_failure_leaves_only_a_gc_eligible_object() throws Exception {
        UUID missingOwner = UUID.randomUUID();
        assertThrows(DataAccessException.class, () -> service.store(
                new ByteArrayInputStream("orphan".getBytes(StandardCharsets.UTF_8)),
                request(missingOwner, "orphan.txt"), 1024));

        assertEquals(0, count("blob_objects"));
        assertEquals(0, count("files"));
        assertEquals(1, blobs.listObjectKeys().size());

        FileStorageService.GcResult result = service.collectGarbage(Instant.now().plusSeconds(1));

        assertEquals(0, result.markedBlobs());
        assertEquals(1, result.removedObjects());
        assertFalse(blobs.listObjectKeys().iterator().hasNext());
    }

    @Test
    void soft_delete_makes_the_blob_eligible_for_gc() throws Exception {
        UUID owner = owner();
        FileRecord file = service.store(
                new ByteArrayInputStream("delete me".getBytes(StandardCharsets.UTF_8)),
                request(owner, "delete.txt"), 1024);

        assertFalse(service.softDelete(file.id(), UUID.randomUUID()));
        assertTrue(service.softDelete(file.id(), owner));
        assertEquals("deleted", service.find(file.id()).orElseThrow().status());

        FileStorageService.GcResult result = service.collectGarbage(Instant.now().plusSeconds(1));

        assertEquals(1, result.markedBlobs());
        assertEquals("deleted", jdbc.queryForObject(
                "SELECT status FROM blob_objects", String.class));
        assertFalse(blobs.listObjectKeys().iterator().hasNext());
    }

    @Test
    void gc_waits_for_the_post_delete_grace_period() throws Exception {
        UUID owner = owner();
        FileRecord file = service.store(
                new ByteArrayInputStream("keep briefly".getBytes(StandardCharsets.UTF_8)),
                request(owner, "grace.txt"), 1024);
        assertTrue(service.softDelete(file.id(), owner));

        Instant now = Instant.now();
        jdbc.update("UPDATE blob_objects SET created_at = ?",
                Timestamp.from(now.minusSeconds(3600)));
        jdbc.update("UPDATE files SET deleted_at = ? WHERE id = ?",
                Timestamp.from(now), file.id());

        FileStorageService.GcResult tooEarly = service.collectGarbage(now.minusSeconds(1));
        assertEquals(0, tooEarly.markedBlobs());
        assertEquals("committed", jdbc.queryForObject(
                "SELECT status FROM blob_objects", String.class));
        assertEquals(1, blobs.listObjectKeys().size());

        FileStorageService.GcResult eligible = service.collectGarbage(now.plusSeconds(1));
        assertEquals(1, eligible.markedBlobs());
        assertEquals("deleted", jdbc.queryForObject(
                "SELECT status FROM blob_objects", String.class));
        assertFalse(blobs.listObjectKeys().iterator().hasNext());
    }

    @Test
    void reupload_after_gc_reactivates_the_deleted_blob_row() throws Exception {
        UUID owner = owner();
        byte[] payload = "reuse after gc".getBytes(StandardCharsets.UTF_8);
        FileRecord first = service.store(
                new ByteArrayInputStream(payload), request(owner, "first.txt"), 1024);

        assertTrue(service.softDelete(first.id(), owner));
        assertEquals(1, service.collectGarbage(Instant.now().plusSeconds(1)).markedBlobs());
        assertFalse(service.findContent(first.id()).isPresent());

        FileRecord second = service.store(
                new ByteArrayInputStream(payload), request(owner, "second.txt"), 1024);

        assertEquals(first.blobId(), second.blobId());
        assertEquals("committed", jdbc.queryForObject(
                "SELECT status FROM blob_objects WHERE id = ?", String.class, first.blobId()));
        try (var content = service.open(service.findContent(second.id()).orElseThrow())) {
            assertArrayEquals(payload, content.readAllBytes());
        }
    }

    private static FileStorageService.NewFile request(UUID owner, String filename) {
        return new FileStorageService.NewFile(owner, null, filename, "generated",
                "text/plain", Map.of("source", "file-1818-test"));
    }

    private static UUID owner() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, ?, ?, 'ACTIVE')",
                id, "file-" + id + "@example.test", "x",
                "f-" + id.toString().substring(0, 8));
        return id;
    }

    private static int count(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private static int tableCount(String table) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables"
                        + " WHERE table_schema = 'public' AND table_name = ?",
                Integer.class, table);
        return count == null ? 0 : count;
    }

    private static int columnCount(String table, String column) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
                Integer.class, table, column);
        return count == null ? 0 : count;
    }
}
