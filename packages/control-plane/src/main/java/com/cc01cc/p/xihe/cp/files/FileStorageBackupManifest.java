package com.cc01cc.p.xihe.cp.files;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Validated, host-path-free manifest shared by the CP blob backup and restore paths. */
final class FileStorageBackupManifest {

    static final int FORMAT_VERSION = 1;
    static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    static final Pattern STORAGE_KEY =
            Pattern.compile("^[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{64}$");
    static final Pattern ROOT_ID =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

    private FileStorageBackupManifest() {
    }

    static void validate(BackupManifest manifest) {
        if (manifest == null || manifest.formatVersion() != FORMAT_VERSION
                || manifest.roots() == null || manifest.roots().isEmpty()) {
            throw invalid("Backup manifest format is unsupported");
        }
        Set<String> rootIds = new HashSet<>();
        Set<String> storageKeys = new HashSet<>();
        Set<String> sha256s = new HashSet<>();
        for (RootManifest root : manifest.roots()) {
            if (root == null || root.rootId() == null
                    || !ROOT_ID.matcher(root.rootId()).matches()
                    || !rootDirectory(root.rootId()).equals(root.directory())
                    || !rootIds.add(root.rootId()) || root.objects() == null) {
                throw invalid("Backup manifest contains an invalid root");
            }
            for (ObjectManifest object : root.objects()) {
                if (object == null || object.sizeBytes() < 0
                        || object.sha256() == null
                        || !SHA256.matcher(object.sha256()).matches()
                        || object.storageKey() == null
                        || !STORAGE_KEY.matcher(object.storageKey()).matches()
                        || !keyFor(object.sha256()).equals(object.storageKey())
                        || !object.backupKey().equals(
                                root.directory() + "/objects/" + object.storageKey())
                        || !storageKeys.add(root.rootId() + "|" + object.storageKey())
                        || !sha256s.add(object.sha256())) {
                    throw invalid("Backup manifest contains an invalid object");
                }
            }
        }
    }

    static long requiredBytes(RootManifest root) {
        long total = 0;
        for (ObjectManifest object : root.objects()) {
            try {
                total = Math.addExact(total, object.sizeBytes());
            } catch (ArithmeticException e) {
                throw invalid("Backup manifest size exceeds the supported range");
            }
        }
        return total;
    }

    static String rootDirectory(String rootId) {
        return "roots/" + rootId;
    }

    static String keyFor(String sha256) {
        return sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256;
    }

    private static FileStorageException invalid(String message) {
        return new FileStorageException(FileStorageException.Code.INVALID_REQUEST, message);
    }

    record BackupManifest(
            int formatVersion, String createdAt, List<RootManifest> roots) {
    }

    record RootManifest(
            String rootId, String directory, List<ObjectManifest> objects) {
    }

    record ObjectManifest(
            String storageKey, String backupKey, long sizeBytes, String sha256) {
    }
}
