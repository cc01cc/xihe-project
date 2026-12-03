package com.cc01cc.p.xihe.cp.files;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileStorageRouterTest {

    @TempDir
    Path tempDir;

    @Test
    void default_root_wins_when_it_has_capacity() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path secondaryPath = Files.createDirectories(tempDir.resolve("secondary"));
        FileStorageRouter router = router(
                BlobStorageRoot.defaultRoot(defaultPath, 100),
                root("secondary", secondaryPath, 100, 100, true));

        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID,
                router.selectForWrite(10).rootId());
    }

    @Test
    void second_root_is_selected_when_default_cannot_fit_the_upper_bound() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path secondaryPath = Files.createDirectories(tempDir.resolve("secondary"));
        FileStorageRouter router = router(
                BlobStorageRoot.defaultRoot(defaultPath, 4),
                root("secondary", secondaryPath, 100, 50, true));

        assertEquals("secondary", router.selectForWrite(5).rootId());
    }

    @Test
    void higher_priority_breaks_ties_between_extra_roots() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path lowPath = Files.createDirectories(tempDir.resolve("low"));
        Path highPath = Files.createDirectories(tempDir.resolve("high"));
        FileStorageRouter router = router(
                BlobStorageRoot.defaultRoot(defaultPath, 1),
                root("low", lowPath, 100, 10, true),
                root("high", highPath, 100, 50, true));

        assertEquals("high", router.selectForWrite(5).rootId());
    }

    @Test
    void unavailable_and_disabled_roots_are_never_selected_or_read() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path offlinePath = tempDir.resolve("offline");
        Path disabledPath = Files.createDirectories(tempDir.resolve("disabled"));
        FileStorageRouter router = router(
                BlobStorageRoot.defaultRoot(defaultPath, 100),
                root("offline", offlinePath, 100, 100, true),
                root("disabled", disabledPath, 100, 200, false));

        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID,
                router.selectForWrite(5).rootId());
        assertFalse(router.isAvailable("offline"));
        assertFalse(router.isAvailable("disabled"));
        FileStorageException offline = assertThrows(FileStorageException.class,
                () -> router.requireRead("offline"));
        assertEquals(FileStorageException.Code.BLOB_ROOT_UNAVAILABLE, offline.code());
        FileStorageException disabled = assertThrows(FileStorageException.class,
                () -> router.requireTarget("disabled", 1));
        assertEquals(FileStorageException.Code.BLOB_ROOT_UNAVAILABLE, disabled.code());
    }

    @Test
    void capacity_failure_is_explicit_when_no_root_can_fit() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        FileStorageRouter router = router(BlobStorageRoot.defaultRoot(defaultPath, 4));

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> router.selectForWrite(5));

        assertEquals(FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                failure.code());
    }

    @Test
    void overlapping_roots_are_rejected() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path nestedPath = defaultPath.resolve("secondary");

        FileStorageException failure = assertThrows(FileStorageException.class,
                () -> router(BlobStorageRoot.defaultRoot(defaultPath, 100),
                        root("secondary", nestedPath, 100, 0, true)));

        assertEquals(FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                failure.code());
    }

    @Test
    void symlinked_root_alias_is_rejected_as_overlap() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path aliasPath = tempDir.resolve("alias");
        try {
            Files.createSymbolicLink(aliasPath, defaultPath);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
            return;
        }
        try {
            FileStorageException failure = assertThrows(FileStorageException.class,
                    () -> router(BlobStorageRoot.defaultRoot(defaultPath, 100),
                            root("alias", aliasPath, 100, 0, true)));
            assertEquals(FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    failure.code());
        } finally {
            Files.deleteIfExists(aliasPath);
        }
    }

    @Test
    void offline_root_can_reconnect_when_the_directory_returns() throws Exception {
        Path defaultPath = Files.createDirectories(tempDir.resolve("default"));
        Path secondaryPath = Files.createDirectories(tempDir.resolve("secondary"));
        Path movedPath = tempDir.resolve("secondary-moved");
        FileStorageRouter router = router(
                BlobStorageRoot.defaultRoot(defaultPath, 4),
                root("secondary", secondaryPath, 100, 50, true));
        BlobStore secondary = router.selectForWrite(5);
        assertEquals("secondary", secondary.rootId());

        Files.move(secondaryPath, movedPath);
        assertFalse(router.isAvailable("secondary"));
        Files.move(movedPath, secondaryPath);
        assertTrue(router.isAvailable("secondary"));
        assertEquals("secondary", router.selectForWrite(5).rootId());
    }

    private static FileStorageRouter router(BlobStorageRoot... roots) {
        BlobStoreRegistry registry = new BlobStoreRegistry(List.of(roots));
        return new FileStorageRouter(registry);
    }

    private static BlobStorageRoot root(
            String rootId, Path path, long quota, int priority, boolean enabled) {
        return new BlobStorageRoot(rootId, "local", path, quota, priority, enabled);
    }
}
