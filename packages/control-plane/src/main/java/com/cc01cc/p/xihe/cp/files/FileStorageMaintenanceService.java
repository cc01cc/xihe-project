package com.cc01cc.p.xihe.cp.files;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Maintenance operations spanning physical roots and file metadata. */
final class FileStorageMaintenanceService {

    private static final int GC_BATCH_SIZE = 100;
    private static final Logger logger =
            LoggerFactory.getLogger(FileStorageMaintenanceService.class);

    private final BlobStoreRegistry blobStores;
    private final FileStorageRouter storageRouter;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    FileStorageMaintenanceService(
            BlobStoreRegistry blobStores,
            FileStorageRouter storageRouter,
            JdbcTemplate jdbc,
            TransactionTemplate transactions) {
        this.blobStores = blobStores;
        this.storageRouter = storageRouter;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    FileStorageService.GcResult collectGarbage(Instant orphanedBefore) {
        if (orphanedBefore == null) {
            throw new IllegalArgumentException("GC cutoff is required");
        }
        List<GcCandidate> candidates = transactions.execute(status -> jdbc.query(
                "SELECT b.id, b.storage_backend, b.storage_root_id, b.storage_key"
                        + " FROM blob_objects b"
                        + " WHERE b.status IN ('pending', 'committed', 'missing')"
                        + " AND b.created_at < ?"
                        + " AND NOT EXISTS ("
                        + "   SELECT 1 FROM files f"
                        + "   WHERE f.blob_id = b.id AND f.status = 'active'"
                        + " )"
                        + " AND NOT EXISTS ("
                        + "   SELECT 1 FROM files f"
                        + "   WHERE f.blob_id = b.id"
                        + "     AND f.status = 'deleted'"
                        + "     AND f.deleted_at >= ?"
                        + " )"
                        + " ORDER BY b.created_at"
                        + " LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, rowNum) -> new GcCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getString("storage_backend"),
                        rs.getString("storage_root_id"),
                        rs.getString("storage_key")),
                Timestamp.from(orphanedBefore), Timestamp.from(orphanedBefore),
                GC_BATCH_SIZE));
        int marked = 0;
        for (GcCandidate candidate : candidates == null ? List.<GcCandidate>of() : candidates) {
            if (!"local".equals(candidate.storageBackend())) {
                continue;
            }
            if (!storageRouter.isAvailable(candidate.storageRootId())) {
                logger.warn("Blob GC skipped unavailable root id={}", candidate.storageRootId());
                continue;
            }
            try {
                Boolean changed = transactions.execute(status -> {
                    int updated = jdbc.update(
                            "UPDATE blob_objects b SET status = 'deleted'"
                                    + " WHERE b.id = ?"
                                    + " AND b.status IN ('pending', 'committed', 'missing')"
                                    + " AND NOT EXISTS ("
                                    + "   SELECT 1 FROM files f"
                                    + "   WHERE f.blob_id = b.id AND f.status = 'active'"
                                    + " )"
                                    + " AND NOT EXISTS ("
                                    + "   SELECT 1 FROM files f"
                                    + "   WHERE f.blob_id = b.id"
                                    + "     AND f.status = 'deleted'"
                                    + "     AND f.deleted_at >= ?"
                                    + " )",
                            candidate.id(), Timestamp.from(orphanedBefore));
                    return updated == 1;
                });
                if (Boolean.TRUE.equals(changed)) {
                    marked++;
                    deleteMarkedObject(candidate);
                }
            } catch (RuntimeException e) {
                logger.warn("Blob GC will retry candidate id={}", candidate.id(), e);
            }
        }
        Map<String, Set<String>> liveKeysByRoot = liveKeysByRoot();
        int sweptObjects = 0;
        int sweptStaging = 0;
        for (String rootId : storageRouter.availableRootIds()) {
            Set<String> liveKeys = liveKeysByRoot.getOrDefault(rootId, Set.of());
            try {
                BlobStore store = storageRouter.requireRead(rootId);
                sweptObjects += store.sweepOrphans(liveKeys, orphanedBefore);
                sweptStaging += store.sweepStaging(orphanedBefore);
            } catch (IOException e) {
                logger.warn("Blob GC could not sweep root id={} error={}",
                        rootId, e.getClass().getSimpleName());
            }
        }
        return new FileStorageService.GcResult(marked, sweptObjects, sweptStaging);
    }

    void migrateBlob(UUID blobId, String targetRootId) {
        if (blobId == null || targetRootId == null || targetRootId.isBlank()) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "Blob and target root are required");
        }
        MigrationRow row = loadMigrationRow(blobId);
        if (targetRootId.equals(row.storageRootId())) {
            return;
        }
        BlobStore target = storageRouter.requireTarget(targetRootId, row.sizeBytes());
        BlobStore source = storageRouter.requireRead(row.storageRootId());
        Optional<BlobStat> sourceStat = source.stat(row.storageKey());
        if (sourceStat.isEmpty() || sourceStat.get().sizeBytes() != row.sizeBytes()) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Source blob content is not available");
        }
        StoredBlob stored;
        try (InputStream input = source.open(row.storageKey())) {
            stored = put(input, target, row.sizeBytes());
        } catch (IOException e) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Could not read source blob content", e);
        }
        if (!row.sha256().equals(stored.sha256())
                || row.sizeBytes() != stored.sizeBytes()) {
            throw new FileStorageException(FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Migrated blob content does not match its metadata");
        }
        Boolean updated = transactions.execute(status -> jdbc.update(
                "UPDATE blob_objects SET storage_root_id = ?, storage_key = ?, verified_at = NOW()"
                        + " WHERE id = ? AND storage_root_id = ? AND storage_key = ?"
                        + " AND sha256 = ?",
                targetRootId, stored.storageKey(), blobId, row.storageRootId(),
                row.storageKey(), row.sha256()) == 1);
        if (!Boolean.TRUE.equals(updated)) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Blob metadata changed during migration");
        }
        try {
            source.delete(row.storageKey());
        } catch (IOException e) {
            logger.warn("Blob migration left old content for orphan sweep id={}", blobId);
        }
    }

    void removeStorageRoot(String rootId) {
        if (BlobStorageRoot.DEFAULT_ROOT_ID.equals(rootId)) {
            throw new FileStorageException(
                    FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                    "The default blob storage root cannot be removed");
        }
        Integer references = jdbc.queryForObject(
                "SELECT COUNT(*) FROM blob_objects WHERE storage_root_id = ?",
                Integer.class, rootId);
        if (references != null && references > 0) {
            throw new FileStorageException(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                    "Blob storage root still has referenced objects");
        }
        BlobStore store = blobStores.findStore(rootId).orElse(null);
        if (store == null || !store.available()) {
            throw new FileStorageException(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                    "Blob storage root is offline; restore it before removal");
        }
        try {
            if (!store.listObjectKeys().isEmpty()) {
                throw new FileStorageException(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                        "Blob storage root contains physical orphan objects");
            }
        } catch (BlobStoreException e) {
            throw new FileStorageException(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                    "Blob storage root is offline; restore it before removal", e);
        }
        if (!store.available()) {
            throw new FileStorageException(FileStorageException.Code.FILE_STORAGE_ROOT_IN_USE,
                    "Blob storage root is offline; restore it before removal");
        }
        blobStores.removeRoot(rootId);
    }

    private void deleteMarkedObject(GcCandidate candidate) {
        try {
            storageRouter.requireRead(candidate.storageRootId())
                    .delete(candidate.storageKey());
        } catch (IOException | FileStorageException e) {
            logger.warn("Blob GC marked id={} but could not delete content;"
                    + " orphan sweep will retry error={}",
                    candidate.id(), e.getClass().getSimpleName());
        }
    }

    private StoredBlob put(InputStream input, BlobStore store, long maxBytes) {
        try {
            return store.put(input, maxBytes);
        } catch (BlobStoreException e) {
            if (e.code() == BlobStoreException.Code.QUOTA_EXCEEDED) {
                throw new FileStorageException(
                        FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                        "No blob storage root has enough capacity", e);
            }
            throw e;
        }
    }

    private MigrationRow loadMigrationRow(UUID blobId) {
        List<MigrationRow> rows = jdbc.query(
                "SELECT sha256, size_bytes, storage_root_id, storage_key, status"
                        + " FROM blob_objects WHERE id = ?",
                (rs, rowNum) -> new MigrationRow(
                        rs.getString("sha256"),
                        rs.getLong("size_bytes"),
                        rs.getString("storage_root_id"),
                        rs.getString("storage_key"),
                        rs.getString("status")),
                blobId);
        if (rows.isEmpty()) {
            throw new FileStorageException(FileStorageException.Code.FILE_NOT_FOUND,
                    "Blob object was not found");
        }
        MigrationRow row = rows.getFirst();
        if ("quarantined".equals(row.status())) {
            throw new FileStorageException(FileStorageException.Code.BLOB_QUARANTINED,
                    "Blob content is quarantined");
        }
        return row;
    }

    private Map<String, Set<String>> liveKeysByRoot() {
        Map<String, Set<String>> result = new HashMap<>();
        jdbc.query("SELECT storage_root_id, storage_key FROM blob_objects"
                        + " WHERE status <> 'deleted'",
                rs -> {
                    result.computeIfAbsent(rs.getString("storage_root_id"),
                            ignored -> new HashSet<>()).add(rs.getString("storage_key"));
                });
        return result;
    }

    private record GcCandidate(
            UUID id,
            String storageBackend,
            String storageRootId,
            String storageKey) {
    }

    private record MigrationRow(
            String sha256,
            long sizeBytes,
            String storageRootId,
            String storageKey,
            String status) {
    }
}
