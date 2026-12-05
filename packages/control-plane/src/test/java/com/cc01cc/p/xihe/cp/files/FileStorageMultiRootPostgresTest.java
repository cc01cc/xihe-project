package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import tools.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileStorageMultiRootPostgresTest {

    @TempDir
    static Path tempDir;

    private static JdbcTemplate jdbc;
    private static FileStorageService storage;
    private static BlobStoreRegistry registry;
    private static FileStorageRouter router;
    private static DataSource dataSource;
    private static Path defaultRoot;
    private static Path secondaryRoot;
    private static Path spareRoot;
    private static Path offlineRoot;

    @BeforeAll
    static void migrate() throws Exception {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("file1818multi");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        defaultRoot = Files.createDirectories(tempDir.resolve("default"));
        secondaryRoot = Files.createDirectories(tempDir.resolve("secondary"));
        spareRoot = Files.createDirectories(tempDir.resolve("spare"));
        offlineRoot = tempDir.resolve("secondary-offline");
        registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(defaultRoot, 6),
                root("secondary", secondaryRoot, 1024, 50),
                root("spare", spareRoot, 1024, 0)));
        router = new FileStorageRouter(registry);
        storage = new FileStorageService(
                registry, router, jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
    }

    @BeforeEach
    void clean() throws Exception {
        restoreSecondary();
        for (BlobStorageRoot root : registry.roots()) {
            registry.findStore(root.rootId()).ifPresent(store -> {
                if (!store.available()) {
                    return;
                }
                try {
                    for (String key : store.listObjectKeys()) {
                        store.delete(key);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("Could not clear test blobs", e);
                }
            });
        }
        jdbc.execute("TRUNCATE harness_attachment_links, session_draft_files,"
                + " message_attachments, files, blob_objects CASCADE");
    }

    @Test
    void default_root_is_used_first_and_second_root_takes_capacity_fallback() throws Exception {
        UUID owner = owner();
        FileRecord small = storage.store(
                new ByteArrayInputStream(bytes("small")), request(owner, "small.txt"), 5);
        FileRecord large = storage.store(
                new ByteArrayInputStream(bytes("0123456789")), request(owner, "large.txt"), 10);

        FileStorageService.FileContent smallContent =
                storage.findContent(small.id()).orElseThrow();
        FileStorageService.FileContent largeContent =
                storage.findContent(large.id()).orElseThrow();
        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID, smallContent.storageRootId());
        assertEquals("secondary", largeContent.storageRootId());
        assertTrue(Files.exists(defaultRoot.resolve("objects")
                .resolve(smallContent.storageKey())));
        assertTrue(Files.exists(secondaryRoot.resolve("objects")
                .resolve(largeContent.storageKey())));
        assertEquals(1, objectCount(defaultRoot));
        assertEquals(1, objectCount(secondaryRoot));
    }

    @Test
    void offline_root_fails_closed_and_recovers_without_fallback() throws Exception {
        UUID owner = owner();
        byte[] payload = bytes("secondary-content");
        FileRecord file = storage.store(
                new ByteArrayInputStream(payload), request(owner, "offline.txt"), 32);
        FileStorageService.FileContent content = storage.findContent(file.id()).orElseThrow();
        assertEquals("secondary", content.storageRootId());

        Files.move(secondaryRoot, offlineRoot);
        FileStorageException unavailable = assertThrows(FileStorageException.class,
                () -> storage.open(content));
        assertEquals(FileStorageException.Code.BLOB_ROOT_UNAVAILABLE, unavailable.code());

        restoreSecondary();
        try (var input = storage.open(storage.findContent(file.id()).orElseThrow())) {
            assertArrayEquals(payload, input.readAllBytes());
        }
    }

    @Test
    void gc_skips_offline_root_and_preserves_metadata_until_it_returns() throws Exception {
        UUID owner = owner();
        FileRecord file = storage.store(
                new ByteArrayInputStream(bytes("gc-secondary")), request(owner, "gc.txt"), 32);
        assertTrue(storage.softDelete(file.id(), owner));
        Instant now = Instant.now();
        jdbc.update("UPDATE blob_objects SET created_at = ?",
                Timestamp.from(now.minusSeconds(3600)));
        jdbc.update("UPDATE files SET deleted_at = ? WHERE id = ?",
                Timestamp.from(now), file.id());

        Files.move(secondaryRoot, offlineRoot);
        FileStorageService.GcResult skipped =
                storage.collectGarbage(now.plusSeconds(1));
        assertEquals(0, skipped.markedBlobs());
        assertEquals("committed", jdbc.queryForObject(
                "SELECT status FROM blob_objects", String.class));
        assertTrue(Files.exists(offlineRoot.resolve("objects").resolve(
                jdbc.queryForObject("SELECT storage_key FROM blob_objects", String.class))));

        restoreSecondary();
        FileStorageService.GcResult collected =
                storage.collectGarbage(now.plusSeconds(2));
        assertEquals(1, collected.markedBlobs());
        assertEquals("deleted", jdbc.queryForObject(
                "SELECT status FROM blob_objects", String.class));
        assertEquals(0, objectCount(secondaryRoot));
    }

    @Test
    void migration_copies_verifies_updates_metadata_and_deletes_the_old_object() throws Exception {
        UUID owner = owner();
        byte[] payload = bytes("move");
        FileRecord file = storage.store(
                new ByteArrayInputStream(payload), request(owner, "move.txt"), 5);
        FileStorageService.FileContent before = storage.findContent(file.id()).orElseThrow();
        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID, before.storageRootId());
        Path oldObject = defaultRoot.resolve("objects").resolve(before.storageKey());
        assertTrue(Files.exists(oldObject));

        storage.migrateBlob(file.blobId(), "secondary");

        FileStorageService.FileContent after = storage.findContent(file.id()).orElseThrow();
        assertEquals("secondary", after.storageRootId());
        assertFalse(Files.exists(oldObject));
        assertTrue(Files.exists(secondaryRoot.resolve("objects").resolve(after.storageKey())));
        try (var input = storage.open(after)) {
            assertArrayEquals(payload, input.readAllBytes());
        }
    }

    @Test
    void root_with_references_cannot_be_removed_but_an_empty_root_can() throws Exception {
        UUID owner = owner();
        storage.store(new ByteArrayInputStream(bytes("0123456789")),
                request(owner, "referenced.txt"), 10);

        FileStorageException inUse = assertThrows(FileStorageException.class,
                () -> storage.removeStorageRoot("secondary"));
        assertEquals(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE, inUse.code());
        FileStorageException defaultRootFailure = assertThrows(FileStorageException.class,
                () -> storage.removeStorageRoot(BlobStorageRoot.DEFAULT_ROOT_ID));
        assertEquals(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                defaultRootFailure.code());

        storage.removeStorageRoot("spare");
        assertFalse(router.isAvailable("spare"));
    }

    @Test
    void offline_root_with_physical_objects_cannot_be_removed_until_restored() throws Exception {
        Path testSpare = tempDir.resolve("spare-offline-test");
        Path movedSpare = tempDir.resolve("spare-offline-test-moved");
        Files.createDirectories(testSpare);
        BlobStoreRegistry testRegistry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(defaultRoot, 6),
                root("secondary", secondaryRoot, 1024, 50),
                root("spare", testSpare, 1024, 0)));
        FileStorageRouter testRouter = new FileStorageRouter(testRegistry);
        FileStorageService testStorage = new FileStorageService(
                testRegistry, testRouter, jdbc,
                new DataSourceTransactionManager(dataSource), new ObjectMapper());
        String storageKey = "aa/bb/" + "a".repeat(64);
        Path physicalObject = testSpare.resolve("objects").resolve(storageKey);
        Files.createDirectories(physicalObject.getParent());
        Files.writeString(physicalObject, "orphan", StandardCharsets.UTF_8);
        Files.move(testSpare, movedSpare);

        FileStorageException refused = assertThrows(FileStorageException.class,
                () -> testStorage.removeStorageRoot("spare"));
        assertEquals(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE, refused.code());
        assertTrue(refused.getMessage().contains("offline"));
        assertFalse(testRouter.isAvailable("spare"));
        assertTrue(testRegistry.root("spare").isPresent());

        Files.move(movedSpare, testSpare);
        BlobStore restoredStore = testRegistry.findStore("spare").orElseThrow();
        try (var input = restoredStore.open(storageKey)) {
            assertArrayEquals(bytes("orphan"), input.readAllBytes());
        }
        restoredStore.delete(storageKey);
        testStorage.removeStorageRoot("spare");
        assertFalse(testRouter.isAvailable("spare"));
    }

    @Test
    void capacity_refusal_is_explicit_and_does_not_consume_the_stream() {
        UUID owner = owner();
        byte[] payload = bytes("too-large");
        ByteArrayInputStream input = new ByteArrayInputStream(payload);

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> storage.store(input, request(owner, "large.bin"), 4096));

        assertEquals(FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                failure.code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM blob_objects", Integer.class));
        assertEquals(payload.length, input.available());
    }

    private static BlobStorageRoot root(
            String rootId, Path path, long quota, int priority) {
        return new BlobStorageRoot(rootId, "local", path, quota, priority, true);
    }

    private void restoreSecondary() throws Exception {
        if (Files.exists(offlineRoot) && !Files.exists(secondaryRoot)) {
            Files.move(offlineRoot, secondaryRoot);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static ByteArrayInputStream stream(String value) {
        return new ByteArrayInputStream(bytes(value));
    }

    private static FileStorageService.NewFile request(UUID owner, String filename) {
        return new FileStorageService.NewFile(
                owner, null, filename, "generated", "application/octet-stream",
                Map.of("source", "file-1818-multi-root"));
    }

    private static UUID owner() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                id, "file-" + id + "@example.test", "f-" + id.toString().substring(0, 8));
        return id;
    }

    private static long objectCount(Path root) throws Exception {
        Path objects = root.resolve("objects");
        try (var paths = Files.walk(objects)) {
            return paths.filter(Files::isRegularFile).count();
        }
    }
}
