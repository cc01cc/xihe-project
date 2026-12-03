package com.cc01cc.p.xihe.cp.files;

import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Instance-scoped physical backup for CP-owned blob roots.
 *
 * <p>The manifest contains only stable root ids and relative object keys. It never
 * contains a host path, so restore can map a root id to a new drive or directory.
 * Database backup/restore remains the caller's responsibility; this service only
 * materializes and verifies the bytes named by {@code blob_objects}.</p>
 */
final class FileStorageBackupService {

    static final String MANIFEST_FILE = "backup-manifest.json";

    private static final int BUFFER_SIZE = 64 * 1024;

    private final BlobStoreRegistry blobStores;
    private final FileStorageRouter storageRouter;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final FileStorageRestoreService restoreService;

    FileStorageBackupService(
            BlobStoreRegistry blobStores,
            FileStorageRouter storageRouter,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper) {
        this.blobStores = blobStores;
        this.storageRouter = storageRouter;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.restoreService = new FileStorageRestoreService(objectMapper);
    }

    FileStorageService.BackupResult backup(Path destination) {
        Path backupRoot = prepareBackupDirectory(destination);
        rejectBackupInsideStorageRoot(backupRoot);
        Map<String, List<BlobRow>> rowsByRoot = groupRows(loadCommittedRows());
        rejectUnknownRoots(rowsByRoot.keySet());

        Path staging = prepareDirectory(backupRoot.resolve(".staging"));
        List<FileStorageBackupManifest.RootManifest> manifestRoots = new ArrayList<>();
        long totalBytes = 0;
        int objectCount = 0;
        try {
            for (BlobStorageRoot root : backupRoots(rowsByRoot.keySet())) {
                BlobStore store = storageRouter.requireRead(root.rootId());
                if (!store.available()) {
                    throw unavailable();
                }
                Path objectDirectory = prepareDirectory(
                        backupRoot.resolve("roots").resolve(root.rootId()).resolve("objects"));
                List<FileStorageBackupManifest.ObjectManifest> objects = new ArrayList<>();
                for (BlobRow row : rowsByRoot.getOrDefault(root.rootId(), List.of())) {
                    Path objectPath = objectDirectory.resolve(row.storageKey()).normalize();
                    requireContained(objectPath, objectDirectory);
                    copyObject(store, row, objectPath, staging);
                    objects.add(new FileStorageBackupManifest.ObjectManifest(
                            row.storageKey(),
                            FileStorageBackupManifest.rootDirectory(root.rootId())
                                    + "/objects/" + row.storageKey(),
                            row.sizeBytes(),
                            row.sha256()));
                    totalBytes += row.sizeBytes();
                    objectCount++;
                }
                manifestRoots.add(new FileStorageBackupManifest.RootManifest(
                        root.rootId(),
                        FileStorageBackupManifest.rootDirectory(root.rootId()),
                        List.copyOf(objects)));
            }
            writeManifest(backupRoot, staging, new FileStorageBackupManifest.BackupManifest(
                    FileStorageBackupManifest.FORMAT_VERSION,
                    Instant.now().toString(),
                    List.copyOf(manifestRoots)));
        } finally {
            deleteEmptyDirectory(staging);
        }
        return new FileStorageService.BackupResult(
                manifestRoots.size(), objectCount, totalBytes, MANIFEST_FILE);
    }

    FileStorageService.RestoreResult restore(
            Path backupDirectory, Map<String, FileStorageService.RestoreTarget> targets) {
        return restoreService.restore(backupDirectory, targets);
    }

    private List<BlobStorageRoot> backupRoots(Set<String> referencedRoots) {
        return blobStores.roots().stream()
                .filter(root -> root.enabled() || referencedRoots.contains(root.rootId()))
                .toList();
    }

    private List<BlobRow> loadCommittedRows() {
        return jdbc.query(
                "SELECT sha256, size_bytes, storage_backend, storage_root_id, storage_key"
                        + " FROM blob_objects WHERE status = 'committed'"
                        + " ORDER BY storage_root_id, storage_key",
                (rs, rowNum) -> {
                    BlobRow row = new BlobRow(
                            rs.getString("sha256"),
                            rs.getLong("size_bytes"),
                            rs.getString("storage_backend"),
                            rs.getString("storage_root_id"),
                            rs.getString("storage_key"));
                    validateBlobRow(row);
                    return row;
                });
    }

    private static void validateBlobRow(BlobRow row) {
        if (!"local".equals(row.storageBackend())) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_BACKEND_UNSUPPORTED,
                    "Backup only supports the local blob backend");
        }
        if (row.sizeBytes() < 0 || row.sha256() == null
                || !FileStorageBackupManifest.SHA256.matcher(row.sha256()).matches()
                || row.storageRootId() == null
                || !FileStorageBackupManifest.ROOT_ID.matcher(row.storageRootId()).matches()
                || row.storageKey() == null
                || !FileStorageBackupManifest.STORAGE_KEY.matcher(row.storageKey()).matches()
                || !FileStorageBackupManifest.keyFor(row.sha256()).equals(row.storageKey())) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Blob metadata is not a valid root-relative object");
        }
    }

    private static Map<String, List<BlobRow>> groupRows(List<BlobRow> rows) {
        Map<String, List<BlobRow>> result = new LinkedHashMap<>();
        for (BlobRow row : rows) {
            result.computeIfAbsent(row.storageRootId(), ignored -> new ArrayList<>()).add(row);
        }
        return result;
    }

    private void rejectUnknownRoots(Set<String> referencedRoots) {
        Set<String> configured = new HashSet<>();
        for (BlobStorageRoot root : blobStores.roots()) {
            configured.add(root.rootId());
        }
        for (String rootId : referencedRoots) {
            if (!configured.contains(rootId)) {
                throw unavailable();
            }
        }
    }

    private static void copyObject(
            BlobStore source, BlobRow row, Path destination, Path staging) {
        Optional<BlobStat> stat = source.stat(row.storageKey());
        if (stat.isEmpty()) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Blob content is missing from its storage root");
        }
        if (stat.get().sizeBytes() != row.sizeBytes()) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Blob content size does not match its metadata");
        }
        Path staged = staging.resolve("object-" + UUID.randomUUID() + ".part");
        try {
            MessageDigest digest = sha256();
            long total = 0;
            try (InputStream input = source.open(row.storageKey());
                    FileChannel output = FileChannel.open(
                            staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (read == 0) {
                        continue;
                    }
                    total += read;
                    if (total > row.sizeBytes()) {
                        throw new FileStorageException(
                                FileStorageException.Code.BLOB_SIZE_MISMATCH,
                                "Blob content exceeds its metadata size");
                    }
                    digest.update(buffer, 0, read);
                    writeFully(output, ByteBuffer.wrap(buffer, 0, read));
                }
                output.force(true);
            }
            String copiedSha256 = java.util.HexFormat.of().formatHex(digest.digest());
            if (total != row.sizeBytes() || !copiedSha256.equals(row.sha256())) {
                throw new FileStorageException(
                        FileStorageException.Code.BLOB_SIZE_MISMATCH,
                        "Blob content does not match its metadata digest");
            }
            Files.createDirectories(destination.getParent());
            moveAtomically(staged, destination);
            if (fileSize(destination) != row.sizeBytes()) {
                throw new FileStorageException(
                        FileStorageException.Code.BLOB_SIZE_MISMATCH,
                        "Backup object size changed after the copy");
            }
        } catch (IOException e) {
            throw ioFailure("Could not copy a blob into the backup", e);
        } finally {
            deleteQuietly(staged);
        }
    }

    private void writeManifest(
            Path backupRoot, Path staging, FileStorageBackupManifest.BackupManifest manifest) {
        Path staged = staging.resolve("manifest-" + UUID.randomUUID() + ".json");
        try {
            byte[] json = objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsBytes(manifest);
            writeFile(staged, json);
            moveAtomically(staged, backupRoot.resolve(MANIFEST_FILE));
        } catch (tools.jackson.core.JacksonException e) {
            throw new FileStorageException(
                    FileStorageException.Code.INVALID_REQUEST,
                    "Backup manifest could not be serialized", e);
        } catch (IOException e) {
            throw ioFailure("Could not write the backup manifest", e);
        } finally {
            deleteQuietly(staged);
        }
    }

    private void rejectBackupInsideStorageRoot(Path backupRoot) {
        for (BlobStorageRoot root : blobStores.roots()) {
            if (overlaps(normalized(backupRoot), normalized(root.path()))) {
                throw invalid("Backup directory must not overlap a blob storage root");
            }
        }
    }

    private static Path prepareBackupDirectory(Path destination) {
        if (destination == null) {
            throw invalid("Backup destination is required");
        }
        Path path = destination.toAbsolutePath().normalize();
        try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(path)
                        || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw invalid("Backup destination must be a real directory");
                }
                try (var entries = Files.list(path)) {
                    if (entries.findAny().isPresent()) {
                        throw invalid("Backup destination must be empty");
                    }
                }
            } else {
                Files.createDirectories(path);
            }
            return path.toRealPath();
        } catch (IOException e) {
            throw ioFailure("Could not prepare the backup destination", e);
        }
    }

    private static Path prepareDirectory(Path path) {
        try {
            Files.createDirectories(path);
            if (Files.isSymbolicLink(path)
                    || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw invalid("Backup path contains a link or non-directory");
            }
            return path.toRealPath();
        } catch (IOException e) {
            throw ioFailure("Could not prepare a backup directory", e);
        }
    }

    private static long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw ioFailure("Could not read a backup object size", e);
        }
    }

    private static void writeFile(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(
                path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writeFully(channel, ByteBuffer.wrap(bytes));
            channel.force(true);
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            throw new FileStorageException(
                    FileStorageException.Code.INVALID_REQUEST,
                    "Backup destination does not support atomic moves", e);
        }
    }

    private static void requireContained(Path candidate, Path base) {
        String child = normalized(candidate);
        String parent = normalized(base);
        if (!child.equals(parent) && !child.startsWith(parent + "/")) {
            throw invalid("Path escapes its configured directory");
        }
    }

    private static boolean overlaps(String first, String second) {
        return first.equals(second)
                || first.startsWith(second + "/")
                || second.startsWith(first + "/");
    }

    private static String normalized(Path path) {
        Path resolved = path.toAbsolutePath().normalize();
        try {
            if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
                resolved = resolved.toRealPath();
            }
        } catch (IOException e) {
            throw ioFailure("Could not resolve a storage path", e);
        }
        return resolved.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            if (path != null) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // An incomplete backup is rejected by the absence of its manifest.
        }
    }

    private static void deleteEmptyDirectory(Path path) {
        try {
            if (path != null) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // A leftover empty staging directory is not a second backup truth.
        }
    }

    private static FileStorageException invalid(String message) {
        return new FileStorageException(FileStorageException.Code.INVALID_REQUEST, message);
    }

    private static FileStorageException unavailable() {
        return new FileStorageException(
                FileStorageException.Code.BLOB_ROOT_UNAVAILABLE,
                "Blob storage root is unavailable");
    }

    private static FileStorageException ioFailure(String message, Exception cause) {
        return new FileStorageException(
                FileStorageException.Code.BLOB_CONTENT_LOST, message, cause);
    }

    private record BlobRow(
            String sha256, long sizeBytes, String storageBackend,
            String storageRootId, String storageKey) {
    }
}
