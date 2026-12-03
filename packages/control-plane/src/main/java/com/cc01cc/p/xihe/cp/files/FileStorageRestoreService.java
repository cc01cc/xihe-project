package com.cc01cc.p.xihe.cp.files;

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Restores a CP blob backup to explicitly mapped, instance-owned physical roots. */
final class FileStorageRestoreService {

    private static final int BUFFER_SIZE = 64 * 1024;

    private final ObjectMapper objectMapper;

    FileStorageRestoreService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    FileStorageService.RestoreResult restore(
            Path backupDirectory, Map<String, FileStorageService.RestoreTarget> targets) {
        Path sourceRoot = prepareRestoreSource(backupDirectory);
        FileStorageBackupManifest.BackupManifest manifest = readManifest(sourceRoot);
        FileStorageBackupManifest.validate(manifest);
        if (targets == null) {
            throw invalid("Restore targets are required");
        }
        Set<String> manifestRootIds = manifest.roots().stream()
                .map(FileStorageBackupManifest.RootManifest::rootId)
                .collect(Collectors.toSet());
        if (!manifestRootIds.equals(targets.keySet())) {
            throw invalid("Restore targets must map every manifest root exactly once");
        }

        List<PreparedTarget> prepared = prepareTargets(manifest, targets);
        rejectOverlappingRestorePaths(sourceRoot, prepared);
        int objectCount = 0;
        long totalBytes = 0;
        for (FileStorageBackupManifest.RootManifest root : manifest.roots()) {
            PreparedTarget target = prepared.stream()
                    .filter(candidate -> candidate.rootId().equals(root.rootId()))
                    .findFirst()
                    .orElseThrow(() -> invalid("Restore target is missing"));
            for (FileStorageBackupManifest.ObjectManifest object : root.objects()) {
                Path backupObject = sourceRoot.resolve(root.directory())
                        .resolve("objects").resolve(object.storageKey()).normalize();
                requireContained(backupObject, sourceRoot);
                requireRegularFile(backupObject);
                if (fileSize(backupObject) != object.sizeBytes()) {
                    throw new FileStorageException(
                            FileStorageException.Code.BLOB_SIZE_MISMATCH,
                            "Backup object size does not match its manifest");
                }
                try (InputStream input = Files.newInputStream(
                        backupObject, LinkOption.NOFOLLOW_LINKS)) {
                    StoredBlob stored = put(target.store(), input, object.sizeBytes());
                    requireStoredObject(stored, object);
                } catch (IOException e) {
                    throw ioFailure("Could not read a backup object", e);
                }
                verifyStoredObject(target.store(), object);
                objectCount++;
                totalBytes += object.sizeBytes();
            }
        }
        return new FileStorageService.RestoreResult(
                manifest.roots().size(), objectCount, totalBytes);
    }

    private FileStorageBackupManifest.BackupManifest readManifest(Path backupRoot) {
        Path manifestPath = backupRoot.resolve(FileStorageBackupService.MANIFEST_FILE);
        requireRegularFile(manifestPath);
        try {
            return objectMapper.readValue(
                    Files.readString(manifestPath, StandardCharsets.UTF_8),
                    FileStorageBackupManifest.BackupManifest.class);
        } catch (tools.jackson.core.JacksonException e) {
            throw new FileStorageException(
                    FileStorageException.Code.INVALID_REQUEST,
                    "Backup manifest is not valid JSON", e);
        } catch (IOException e) {
            throw ioFailure("Could not read the backup manifest", e);
        }
    }

    private static List<PreparedTarget> prepareTargets(
            FileStorageBackupManifest.BackupManifest manifest,
            Map<String, FileStorageService.RestoreTarget> targets) {
        List<PreparedTarget> prepared = new ArrayList<>();
        for (FileStorageBackupManifest.RootManifest root : manifest.roots()) {
            FileStorageService.RestoreTarget target = targets.get(root.rootId());
            if (target == null || target.path() == null
                    || !target.path().isAbsolute() || target.quotaBytes() <= 0) {
                throw invalid("Restore target is invalid");
            }
            Path path = target.path().toAbsolutePath().normalize();
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(path)
                    || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))) {
                throw invalid("Restore target must be a real directory");
            }
            LocalBlobStore store = new LocalBlobStore(
                    root.rootId(), path, target.quotaBytes());
            if (store.remainingCapacityBytes()
                    < FileStorageBackupManifest.requiredBytes(root)) {
                throw new FileStorageException(
                        FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                        "Restore target does not have enough capacity");
            }
            prepared.add(new PreparedTarget(root.rootId(), path, store));
        }
        return prepared;
    }

    private static void rejectOverlappingRestorePaths(
            Path backupRoot, List<PreparedTarget> targets) {
        List<String> paths = new ArrayList<>();
        for (PreparedTarget target : targets) {
            String path = normalized(target.path());
            if (overlaps(path, normalized(backupRoot))) {
                throw invalid("Restore target must not overlap the backup directory");
            }
            for (String existing : paths) {
                if (overlaps(path, existing)) {
                    throw new FileStorageException(
                            FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                            "Restore target roots must not overlap");
                }
            }
            paths.add(path);
        }
    }

    private static void verifyStoredObject(
            BlobStore store, FileStorageBackupManifest.ObjectManifest object) {
        try (InputStream input = store.open(object.storageKey())) {
            MessageDigest digest = sha256();
            long total = 0;
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read == 0) {
                    continue;
                }
                total += read;
                digest.update(buffer, 0, read);
            }
            String sha256 = java.util.HexFormat.of().formatHex(digest.digest());
            if (total != object.sizeBytes() || !sha256.equals(object.sha256())) {
                throw new FileStorageException(
                        FileStorageException.Code.BLOB_SIZE_MISMATCH,
                        "Restored blob content does not match the manifest");
            }
        } catch (IOException e) {
            throw ioFailure("Could not verify restored blob content", e);
        }
    }

    private static void requireStoredObject(
            StoredBlob stored, FileStorageBackupManifest.ObjectManifest object) {
        if (!stored.sha256().equals(object.sha256())
                || stored.sizeBytes() != object.sizeBytes()
                || !stored.storageKey().equals(object.storageKey())) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Restored blob identity does not match the manifest");
        }
    }

    private static Path prepareRestoreSource(Path backupDirectory) {
        if (backupDirectory == null) {
            throw invalid("Backup directory is required");
        }
        Path path = backupDirectory.toAbsolutePath().normalize();
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(path)) {
            throw invalid("Backup directory is unavailable");
        }
        try {
            return path.toRealPath();
        } catch (IOException e) {
            throw ioFailure("Could not resolve the backup directory", e);
        }
    }

    private static void requireRegularFile(Path path) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(path)) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Backup object is missing or is not a regular file");
        }
    }

    private static long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw ioFailure("Could not read a backup object size", e);
        }
    }

    private static StoredBlob put(BlobStore store, InputStream input, long maxBytes) {
        try {
            return store.put(input, maxBytes);
        } catch (BlobStoreException e) {
            if (e.code() == BlobStoreException.Code.QUOTA_EXCEEDED) {
                throw new FileStorageException(
                        FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                        "Restore target does not have enough capacity", e);
            }
            throw e;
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

    private static FileStorageException invalid(String message) {
        return new FileStorageException(FileStorageException.Code.INVALID_REQUEST, message);
    }

    private static FileStorageException ioFailure(String message, Exception cause) {
        return new FileStorageException(
                FileStorageException.Code.BLOB_CONTENT_LOST, message, cause);
    }

    private record PreparedTarget(String rootId, Path path, LocalBlobStore store) {
    }
}
