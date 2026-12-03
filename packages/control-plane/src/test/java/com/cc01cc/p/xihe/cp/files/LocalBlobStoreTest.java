package com.cc01cc.p.xihe.cp.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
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

    private static long countFiles(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            return paths.count();
        }
    }
}
