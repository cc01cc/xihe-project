package com.cc01cc.p.xihe.cp.files;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalBlobStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void put_deduplicates_content_and_leaves_no_staging_file() throws Exception {
        LocalBlobStore store = new LocalBlobStore(tempDir.resolve("blobs"), 1024);
        byte[] content = "same content".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        StoredBlob first = store.put(new ByteArrayInputStream(content), 1024);
        StoredBlob second = store.put(new ByteArrayInputStream(content), 1024);

        assertEquals(first, second);
        assertEquals(1, store.listObjectKeys().size());
        assertArrayEquals(content, store.open(first.storageKey()).readAllBytes());
        assertArrayEquals("same".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                store.readRange(first.storageKey(), 0, 4));
        assertEquals(0, countFiles(tempDir.resolve("blobs").resolve("staging")));
    }

    @Test
    void put_rejects_oversized_content_and_cleans_staging() throws Exception {
        LocalBlobStore store = new LocalBlobStore(tempDir.resolve("blobs"), 1024);

        BlobStoreException failure = assertThrows(BlobStoreException.class,
                () -> store.put(new ByteArrayInputStream("too large".getBytes()), 3));

        assertEquals(BlobStoreException.Code.TOO_LARGE, failure.code());
        assertEquals(List.of(), store.listObjectKeys());
        assertEquals(0, countFiles(tempDir.resolve("blobs").resolve("staging")));
    }

    @Test
    void put_enforces_total_quota_with_a_stable_error() throws Exception {
        LocalBlobStore store = new LocalBlobStore(tempDir.resolve("blobs"), 6);
        store.put(new ByteArrayInputStream("abcd".getBytes()), 6);

        BlobStoreException failure = assertThrows(BlobStoreException.class,
                () -> store.put(new ByteArrayInputStream("efgh".getBytes()), 6));

        assertEquals(BlobStoreException.Code.QUOTA_EXCEEDED, failure.code());
        assertEquals(1, store.listObjectKeys().size());
    }

    @Test
    void keys_are_confined_to_the_configured_root() throws Exception {
        LocalBlobStore store = new LocalBlobStore(tempDir.resolve("blobs"), 1024);

        assertThrows(BlobStoreException.class, () -> store.open("../escape"));
        assertThrows(BlobStoreException.class, () -> store.delete("aa/bb/../../escape"));
        assertFalse(store.delete("aa/bb/" + "0".repeat(64)));
        assertFalse(store.stat("aa/bb/" + "0".repeat(64)).isPresent());
    }

    @Test
    void linked_object_segments_are_rejected() throws Exception {
        Path root = tempDir.resolve("blobs");
        LocalBlobStore store = new LocalBlobStore(root, 1024);
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path link = root.resolve("objects").resolve("aa");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
            return;
        }
        try {
            BlobStoreException failure = assertThrows(BlobStoreException.class,
                    () -> store.open("aa/bb/" + "0".repeat(64)));
            assertEquals(BlobStoreException.Code.INVALID_KEY, failure.code());
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void sweep_removes_only_old_unreferenced_objects() throws Exception {
        Path root = tempDir.resolve("blobs");
        LocalBlobStore store = new LocalBlobStore(root, 1024);
        StoredBlob keep = store.put(new ByteArrayInputStream("keep".getBytes()), 1024);
        StoredBlob orphan = store.put(new ByteArrayInputStream("orphan".getBytes()), 1024);
        Path keepPath = root.resolve("objects").resolve(keep.storageKey());
        Path orphanPath = root.resolve("objects").resolve(orphan.storageKey());
        Instant old = Instant.now().minusSeconds(3600);
        Files.setLastModifiedTime(keepPath, java.nio.file.attribute.FileTime.from(old));
        Files.setLastModifiedTime(orphanPath, java.nio.file.attribute.FileTime.from(old));

        int removed = store.sweepOrphans(Set.of(keep.storageKey()), Instant.now());

        assertEquals(1, removed);
        assertTrue(Files.exists(keepPath));
        assertFalse(Files.exists(orphanPath));
    }

    @Test
    void sweep_staging_removes_only_old_parts() throws Exception {
        Path staging = tempDir.resolve("blobs").resolve("staging");
        LocalBlobStore store = new LocalBlobStore(tempDir.resolve("blobs"), 1024);
        Path oldPart = Files.createFile(staging.resolve("old.part"));
        Path freshPart = Files.createFile(staging.resolve("fresh.part"));
        Files.setLastModifiedTime(oldPart, java.nio.file.attribute.FileTime.from(
                Instant.now().minusSeconds(3600)));

        int removed = store.sweepStaging(Instant.now().minusSeconds(1800));

        assertEquals(1, removed);
        assertFalse(Files.exists(oldPart));
        assertTrue(Files.exists(freshPart));
    }

    @Test
    void instance_roots_keep_upload_download_gc_and_backup_isolated() throws Exception {
        Path instances = tempDir.resolve("instances");
        Path firstRoot = instances.resolve("first").resolve("data").resolve("blobs");
        Path secondRoot = instances.resolve("second").resolve("data").resolve("blobs");
        LocalBlobStore first = new LocalBlobStore(firstRoot, 1024);
        LocalBlobStore second = new LocalBlobStore(secondRoot, 1024);

        StoredBlob firstBlob = first.put(
                new ByteArrayInputStream("first-instance".getBytes()), 1024);
        StoredBlob secondBlob = second.put(
                new ByteArrayInputStream("second-instance".getBytes()), 1024);

        assertArrayEquals("first-instance".getBytes(),
                first.open(firstBlob.storageKey()).readAllBytes());
        assertArrayEquals("second-instance".getBytes(),
                second.open(secondBlob.storageKey()).readAllBytes());
        assertThrows(BlobStoreException.class,
                () -> first.open(secondBlob.storageKey()));
        assertTrue(first.stat(secondBlob.storageKey()).isEmpty());

        Path firstBackup = tempDir.resolve("backup-first");
        copyTree(firstRoot, firstBackup);
        assertTrue(Files.exists(firstBackup.resolve("objects").resolve(firstBlob.storageKey())));
        assertFalse(Files.exists(firstBackup.resolve("objects").resolve(secondBlob.storageKey())));

        Path firstObject = firstRoot.resolve("objects").resolve(firstBlob.storageKey());
        Files.setLastModifiedTime(firstObject, java.nio.file.attribute.FileTime.from(
                Instant.now().minusSeconds(3600)));
        assertEquals(1, first.sweepOrphans(Set.of(), Instant.now()));
        assertFalse(Files.exists(firstObject));
        assertTrue(Files.exists(secondRoot.resolve("objects").resolve(secondBlob.storageKey())));
        assertTrue(Files.exists(firstBackup.resolve("objects").resolve(firstBlob.storageKey())));

        LocalBlobStore smallFirst = new LocalBlobStore(
                instances.resolve("small-first").resolve("data").resolve("blobs"), 6);
        LocalBlobStore smallSecond = new LocalBlobStore(
                instances.resolve("small-second").resolve("data").resolve("blobs"), 6);
        smallFirst.put(new ByteArrayInputStream("123456".getBytes()), 6);
        smallSecond.put(new ByteArrayInputStream("abcdef".getBytes()), 6);
        assertThrows(BlobStoreException.class,
                () -> smallFirst.put(new ByteArrayInputStream("x".getBytes()), 6));
        assertEquals(1, smallSecond.listObjectKeys().size());
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path relative = source.relativize(path);
                Path destination = target.resolve(relative);
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static long countFiles(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            return paths.count();
        }
    }
}
