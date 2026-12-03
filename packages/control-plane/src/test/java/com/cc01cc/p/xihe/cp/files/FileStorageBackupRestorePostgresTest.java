package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileStorageBackupRestorePostgresTest {

    @TempDir
    static Path tempDir;

    private static JdbcTemplate jdbc;
    private static DataSource dataSource;
    private static Path defaultRoot;
    private static Path secondaryRoot;
    private static Path movedDefaultRoot;
    private static Path movedSecondaryRoot;
    private static BlobStoreRegistry registry;
    private static FileStorageService storage;
    private static ObjectMapper objectMapper;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("file1818backup");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        defaultRoot = tempDir.resolve("default");
        secondaryRoot = tempDir.resolve("secondary");
        movedDefaultRoot = tempDir.resolve("default-offline");
        movedSecondaryRoot = tempDir.resolve("secondary-offline");
        registry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(defaultRoot, 5),
                root("secondary", secondaryRoot, 1024, 50)));
        objectMapper = new ObjectMapper();
        storage = serviceFor(registry);
    }

    @BeforeEach
    void clean() throws IOException {
        restoreRoots();
        clearRoot(defaultRoot);
        clearRoot(secondaryRoot);
        jdbc.execute("TRUNCATE harness_attachment_links, session_draft_files,"
                + " message_attachments, files, blob_objects CASCADE");
    }

    @AfterEach
    void restoreAfterTest() throws IOException {
        restoreRoots();
    }

    @Test
    void backup_maps_root_ids_to_relative_keys_and_restore_recovers_both_roots()
            throws Exception {
        UUID owner = owner();
        byte[] small = bytes("small");
        byte[] large = bytes("0123456789");
        FileRecord smallFile = storage.store(
                new ByteArrayInputStream(small), request(owner, "small.txt"), small.length);
        FileRecord largeFile = storage.store(
                new ByteArrayInputStream(large), request(owner, "large.txt"), large.length);

        FileStorageService.FileContent smallContent =
                storage.findContent(smallFile.id()).orElseThrow();
        FileStorageService.FileContent largeContent =
                storage.findContent(largeFile.id()).orElseThrow();
        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID, smallContent.storageRootId());
        assertEquals("secondary", largeContent.storageRootId());

        Path backup = tempDir.resolve("backup-" + UUID.randomUUID());
        FileStorageService.BackupResult result = storage.backup(backup);

        assertEquals(2, result.rootCount());
        assertEquals(2, result.objectCount());
        assertEquals(small.length + large.length, result.bytes());
        assertEquals(FileStorageBackupService.MANIFEST_FILE, result.manifestPath());
        Path manifestPath = backup.resolve(FileStorageBackupService.MANIFEST_FILE);
        String manifest = Files.readString(manifestPath, StandardCharsets.UTF_8);
        assertFalse(manifest.contains(tempDir.toAbsolutePath().toString()));
        assertFalse(manifest.contains(defaultRoot.toAbsolutePath().toString()));
        assertFalse(manifest.contains(secondaryRoot.toAbsolutePath().toString()));
        JsonNode parsed = objectMapper.readTree(manifest);
        assertEquals(1, parsed.path("formatVersion").asInt());
        assertEquals("default", parsed.path("roots").get(0).path("rootId").asText());
        assertEquals("secondary", parsed.path("roots").get(1).path("rootId").asText());
        String firstBackupKey = parsed.path("roots").get(0).path("objects")
                .get(0).path("backupKey").asText();
        assertTrue(firstBackupKey.startsWith("roots/default/objects/"));

        String databaseKey = jdbc.queryForObject(
                "SELECT storage_key FROM blob_objects WHERE id = ?",
                String.class, smallFile.blobId());
        assertFalse(Path.of(databaseKey).isAbsolute());
        assertFalse(databaseKey.contains(defaultRoot.getFileName().toString()));

        Files.move(defaultRoot, movedDefaultRoot);
        Files.move(secondaryRoot, movedSecondaryRoot);
        Path restoredDefault = tempDir.resolve("restored-default");
        Path restoredSecondary = tempDir.resolve("restored-secondary");
        FileStorageService.RestoreResult restoreResult = storage.restoreBackup(
                backup,
                Map.of(
                        "default", new FileStorageService.RestoreTarget(restoredDefault, 1024),
                        "secondary", new FileStorageService.RestoreTarget(restoredSecondary, 1024)));

        assertEquals(2, restoreResult.rootCount());
        assertEquals(2, restoreResult.objectCount());
        assertEquals(small.length + large.length, restoreResult.bytes());
        FileStorageService.RestoreResult repeated = storage.restoreBackup(
                backup,
                Map.of(
                        "default", new FileStorageService.RestoreTarget(restoredDefault, 1024),
                        "secondary", new FileStorageService.RestoreTarget(restoredSecondary, 1024)));
        assertEquals(restoreResult, repeated);

        BlobStoreRegistry restoredRegistry = new BlobStoreRegistry(List.of(
                BlobStorageRoot.defaultRoot(restoredDefault, 1024),
                root("secondary", restoredSecondary, 1024, 50)));
        FileStorageService restored = serviceFor(restoredRegistry);
        try (var input = restored.open(restored.findContent(smallFile.id()).orElseThrow())) {
            assertArrayEquals(small, input.readAllBytes());
        }
        try (var input = restored.open(restored.findContent(largeFile.id()).orElseThrow())) {
            assertArrayEquals(large, input.readAllBytes());
        }
    }

    @Test
    void offline_root_fails_the_backup_closed() throws IOException {
        UUID owner = owner();
        storage.store(new ByteArrayInputStream(bytes("0123456789")),
                request(owner, "offline.txt"), 10);
        Files.move(secondaryRoot, movedSecondaryRoot);

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> storage.backup(tempDir.resolve("backup-offline-" + UUID.randomUUID())));

        assertEquals(FileStorageException.Code.BLOB_ROOT_UNAVAILABLE, failure.code());
    }

    @Test
    void restore_refuses_a_target_that_cannot_fit_the_manifest() throws IOException {
        UUID owner = owner();
        storage.store(new ByteArrayInputStream(bytes("0123456789")),
                request(owner, "quota.txt"), 10);
        Path backup = tempDir.resolve("backup-quota-" + UUID.randomUUID());
        storage.backup(backup);

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> storage.restoreBackup(backup, Map.of(
                        "default", new FileStorageService.RestoreTarget(
                                tempDir.resolve("quota-default"), 1024),
                        "secondary", new FileStorageService.RestoreTarget(
                                tempDir.resolve("quota-secondary"), 5))));

        assertEquals(FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                failure.code());
    }

    @Test
    void restore_rejects_absolute_or_traversing_keys_in_the_manifest() throws IOException {
        UUID owner = owner();
        storage.store(new ByteArrayInputStream(bytes("small")),
                request(owner, "tampered.txt"), 5);
        Path backup = tempDir.resolve("backup-tampered-" + UUID.randomUUID());
        storage.backup(backup);
        Path manifestPath = backup.resolve(FileStorageBackupService.MANIFEST_FILE);
        ObjectNode manifest = (ObjectNode) objectMapper.readTree(
                Files.readString(manifestPath, StandardCharsets.UTF_8));
        ObjectNode object = (ObjectNode) manifest.path("roots").get(0)
                .path("objects").get(0);
        object.put("storageKey", "../escape");
        Files.writeString(manifestPath,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest),
                StandardCharsets.UTF_8);

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> storage.restoreBackup(backup, Map.of(
                        "default", new FileStorageService.RestoreTarget(
                                tempDir.resolve("tampered-default"), 1024),
                        "secondary", new FileStorageService.RestoreTarget(
                                tempDir.resolve("tampered-secondary"), 1024))));

        assertEquals(FileStorageException.Code.INVALID_REQUEST, failure.code());
    }

    private static FileStorageService serviceFor(BlobStoreRegistry stores) {
        return new FileStorageService(
                stores, new FileStorageRouter(stores), jdbc,
                new DataSourceTransactionManager(dataSource), objectMapper);
    }

    private static BlobStorageRoot root(
            String rootId, Path path, long quota, int priority) {
        return new BlobStorageRoot(rootId, "local", path, quota, priority, true);
    }

    private static void restoreRoots() throws IOException {
        restoreRoot(defaultRoot, movedDefaultRoot);
        restoreRoot(secondaryRoot, movedSecondaryRoot);
        ChatAttachmentTestData.ensureBlobRoot(defaultRoot);
        ChatAttachmentTestData.ensureBlobRoot(secondaryRoot);
    }

    private static void restoreRoot(Path root, Path moved) throws IOException {
        if (!Files.exists(root) && Files.exists(moved)) {
            Files.move(moved, root);
        }
    }

    private static void clearRoot(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder())
                    .filter(path -> !path.equals(root))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            throw new IllegalStateException(
                                    "Could not clear the test blob root", e);
                        }
                    });
        }
        ChatAttachmentTestData.ensureBlobRoot(root);
    }

    private static UUID owner() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                id, "backup-" + id + "@example.test",
                "b-" + id.toString().substring(0, 8));
        return id;
    }

    private static FileStorageService.NewFile request(UUID owner, String filename) {
        return new FileStorageService.NewFile(
                owner, null, filename, "generated", "text/plain",
                Map.of("source", "file-1818-backup"));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
