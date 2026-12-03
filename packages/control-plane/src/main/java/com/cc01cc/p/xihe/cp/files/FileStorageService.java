package com.cc01cc.p.xihe.cp.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * CP-owned file metadata writer.
 *
 * <p>The physical object is committed before the database transaction starts.
 * A transaction failure therefore leaves only an unreferenced object, which
 * the GC path can remove; a committed row can never point at absent bytes.</p>
 */
@Lazy
@Service
public class FileStorageService {

    public static final long MAX_UPLOAD_BYTES = 500L * 1024 * 1024;
    private static final int GC_BATCH_SIZE = 100;
    private static final Set<String> FILE_KINDS =
            Set.of("chat_attachment", "harness_attachment", "generated");
    private static final Logger logger = LoggerFactory.getLogger(FileStorageService.class);

    private final BlobStore blobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;

    public FileStorageService(
            BlobStore blobs,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper) {
        this.blobs = blobs;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.objectMapper = objectMapper;
    }

    public FileRecord store(InputStream input, NewFile request) {
        return store(input, request, MAX_UPLOAD_BYTES);
    }

    public FileRecord store(InputStream input, NewFile request, long maxBytes) {
        validateNewFile(request);
        if (maxBytes <= 0) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File size limit must be positive");
        }
        StoredBlob stored = blobs.put(input, maxBytes);
        ensurePhysicalContent(stored);
        return transactions.execute(status -> persist(stored, request));
    }

    public FileRecord storeSessionDraft(InputStream input, NewFile request, UUID sessionId,
                                        long maxBytes) {
        validateNewFile(request);
        if (sessionId == null) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "Session is required for a draft file");
        }
        if (maxBytes <= 0) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File size limit must be positive");
        }
        StoredBlob stored = blobs.put(input, maxBytes);
        ensurePhysicalContent(stored);
        return transactions.execute(status -> {
            lockSession(sessionId);
            FileRecord file = persist(stored, request);
            insertDraft(sessionId, file.id(), nextDraftPosition(sessionId));
            return file;
        });
    }

    public Optional<FileRecord> find(UUID fileId) {
        if (fileId == null) {
            return Optional.empty();
        }
        List<FileRecord> rows = jdbc.query(
                "SELECT id, blob_id, owner_user_id, workspace_id, filename, kind, status,"
                        + " metadata::text AS metadata_json, created_at, deleted_at"
                        + " FROM files WHERE id = ?",
                (rs, rowNum) -> new FileRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("blob_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        rs.getObject("workspace_id", UUID.class),
                        rs.getString("filename"),
                        rs.getString("kind"),
                        rs.getString("status"),
                        rs.getString("metadata_json"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("deleted_at") == null
                                ? null : rs.getTimestamp("deleted_at").toInstant()),
                fileId);
        return rows.stream().findFirst();
    }

    public Optional<FileContent> findContent(UUID fileId) {
        if (fileId == null) {
            return Optional.empty();
        }
        List<FileContent> rows = jdbc.query(
                contentSql() + " WHERE f.id = ? AND f.status = 'active'"
                        + " AND b.status = 'committed'",
                (rs, rowNum) -> mapContent(rs),
                fileId);
        return rows.stream().findFirst();
    }

    public List<FileContent> findContents(Collection<UUID> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = List.copyOf(fileIds);
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        return jdbc.query(
                contentSql() + " WHERE f.id IN (" + placeholders + ")"
                        + " AND f.status = 'active' AND b.status = 'committed'",
                (rs, rowNum) -> mapContent(rs),
                ids.toArray());
    }

    public FileRecord copyLogicalFile(FileRecord source, NewFile request) {
        if (source == null || source.blobId() == null) {
            throw new FileStorageException(FileStorageException.Code.FILE_NOT_FOUND,
                    "Source file is required");
        }
        FileContent content = findContent(source.id())
                .orElseThrow(() -> new FileStorageException(
                        FileStorageException.Code.FILE_NOT_FOUND,
                        "Source file content is unavailable"));
        Optional<BlobStat> physical = blobs.stat(content.storageKey());
        if (physical.isEmpty() || physical.get().sizeBytes() != content.sizeBytes()) {
            throw new FileStorageException(FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Source file content does not match its metadata");
        }
        validateNewFile(request);
        UUID fileId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO files"
                        + " (id, blob_id, owner_user_id, workspace_id, filename, kind, status,"
                        + " metadata, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'active', CAST(? AS jsonb), NOW())",
                fileId, source.blobId(), request.ownerUserId(), request.workspaceId(),
                request.filename(), request.kind(), json(request.metadata()));
        return find(fileId).orElseThrow(() -> new IllegalStateException(
                "Copied file row disappeared"));
    }

    public InputStream open(FileContent content) {
        try {
            return blobs.open(content.storageKey());
        } catch (IOException e) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Could not open blob content", e);
        }
    }

    public byte[] readRange(FileContent content, long offset, int length) {
        try {
            return blobs.readRange(content.storageKey(), offset, length);
        } catch (IOException e) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Could not read blob content", e);
        }
    }

    public boolean softDelete(UUID fileId, UUID ownerUserId) {
        if (fileId == null || ownerUserId == null) {
            return false;
        }
        Boolean changed = transactions.execute(status -> jdbc.update(
                "UPDATE files SET status = 'deleted', deleted_at = NOW()"
                        + " WHERE id = ? AND owner_user_id = ? AND status = 'active'",
                fileId, ownerUserId) == 1);
        return Boolean.TRUE.equals(changed);
    }

    public GcResult collectGarbage(Instant orphanedBefore) {
        if (orphanedBefore == null) {
            throw new IllegalArgumentException("GC cutoff is required");
        }
        List<GcCandidate> candidates = transactions.execute(status -> jdbc.query(
                "SELECT b.id, b.storage_backend, b.storage_key"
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
                        rs.getString("storage_key")),
                Timestamp.from(orphanedBefore), Timestamp.from(orphanedBefore),
                GC_BATCH_SIZE));
        int marked = 0;
        for (GcCandidate candidate : candidates == null ? List.<GcCandidate>of() : candidates) {
            if (!"local".equals(candidate.storageBackend())) {
                continue;
            }
            try {
                Boolean changed = transactions.execute(status -> {
                    int updated = jdbc.update(
                            "UPDATE blob_objects b SET status = 'deleted'"
                                    + " WHERE b.id = ? AND b.status IN ('pending', 'committed', 'missing')"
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
        Set<String> liveKeys = new HashSet<>(jdbc.queryForList(
                "SELECT storage_key FROM blob_objects WHERE status <> 'deleted'", String.class));
        try {
            int sweptObjects = blobs.sweepOrphans(liveKeys, orphanedBefore);
            int sweptStaging = blobs.sweepStaging(orphanedBefore);
            return new GcResult(marked, sweptObjects, sweptStaging);
        } catch (IOException e) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "Could not sweep orphaned blob content", e);
        }
    }

    private void deleteMarkedObject(GcCandidate candidate) {
        try {
            blobs.delete(candidate.storageKey());
        } catch (IOException e) {
            logger.warn("Blob GC marked id={} but could not delete content;"
                    + " orphan sweep will retry", candidate.id(), e);
        }
    }

    private FileRecord persist(StoredBlob stored, NewFile request) {
        UUID blobId = ensureBlobRow(stored, request.mimeType());
        UUID fileId = UUID.randomUUID();
        String metadata = json(request.metadata());
        jdbc.update(
                "INSERT INTO files"
                        + " (id, blob_id, owner_user_id, workspace_id, filename, kind, status,"
                        + " metadata, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'active', CAST(? AS jsonb), NOW())",
                fileId, blobId, request.ownerUserId(), request.workspaceId(), request.filename(),
                request.kind(), metadata);
        return find(fileId).orElseThrow(() -> new IllegalStateException(
                "Inserted file row disappeared"));
    }

    private UUID ensureBlobRow(StoredBlob stored, String mimeType) {
        UUID proposedId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO blob_objects"
                        + " (id, sha256, size_bytes, mime_type, storage_backend, storage_key,"
                        + " storage_format, status, verified_at, created_at)"
                        + " VALUES (?, ?, ?, ?, 'local', ?, 1, 'committed', NOW(), NOW())"
                        + " ON CONFLICT (sha256) DO NOTHING",
                proposedId, stored.sha256(), stored.sizeBytes(), mimeType,
                stored.storageKey());
        List<BlobRow> rows = jdbc.query(
                "SELECT id, size_bytes, storage_backend, storage_key, status"
                        + " FROM blob_objects WHERE sha256 = ? FOR UPDATE",
                (rs, rowNum) -> new BlobRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("size_bytes"),
                        rs.getString("storage_backend"),
                        rs.getString("storage_key"),
                        rs.getString("status")),
                stored.sha256());
        if (rows.isEmpty()) {
            throw new IllegalStateException("Blob row was not created");
        }
        BlobRow row = rows.getFirst();
        if (!"local".equals(row.storageBackend())) {
            throw new FileStorageException(FileStorageException.Code.BLOB_BACKEND_UNSUPPORTED,
                    "Blob backend is not the local backend");
        }
        if (row.sizeBytes() != stored.sizeBytes()
                || !stored.storageKey().equals(row.storageKey())) {
            throw new FileStorageException(FileStorageException.Code.BLOB_SIZE_MISMATCH,
                    "Blob metadata does not match its content");
        }
        if ("quarantined".equals(row.status())) {
            throw new FileStorageException(FileStorageException.Code.BLOB_QUARANTINED,
                    "Blob content is quarantined");
        }
        Optional<BlobStat> physical = blobs.stat(stored.storageKey());
        if (physical.isEmpty() || physical.get().sizeBytes() != stored.sizeBytes()) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Blob content disappeared while the file row was being committed");
        }
        jdbc.update(
                "UPDATE blob_objects SET status = 'committed',"
                        + " mime_type = COALESCE(mime_type, ?), verified_at = NOW()"
                        + " WHERE id = ?",
                mimeType, row.id());
        return row.id();
    }

    private void ensurePhysicalContent(StoredBlob stored) {
        Optional<BlobStat> stat = blobs.stat(stored.storageKey());
        if (stat.isEmpty() || stat.get().sizeBytes() != stored.sizeBytes()) {
            throw new FileStorageException(FileStorageException.Code.BLOB_CONTENT_LOST,
                    "Blob content is not present after staging");
        }
    }

    private String json(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata == null ? Map.of() : metadata);
        } catch (Exception e) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File metadata is not valid JSON", e);
        }
    }

    private static void validateNewFile(NewFile request) {
        if (request == null) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File request is required");
        }
        if (request.ownerUserId() == null) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File owner is required");
        }
        if (request.filename() == null || request.filename().isBlank()
                || request.filename().length() > 255
                || request.filename().contains("/") || request.filename().contains("\\")
                || request.filename().codePoints().anyMatch(Character::isISOControl)) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File name is invalid");
        }
        if (!FILE_KINDS.contains(request.kind())) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File kind is invalid");
        }
        if (request.mimeType() != null && request.mimeType().length() > 127) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "File MIME type is too long");
        }
    }

    public record NewFile(
            UUID ownerUserId,
            UUID workspaceId,
            String filename,
            String kind,
            String mimeType,
            Map<String, Object> metadata) {
    }

    public record GcResult(int markedBlobs, int removedObjects, int removedStaging) {
    }

    public record FileContent(
            FileRecord file,
            String sha256,
            long sizeBytes,
            String mimeType,
            String storageKey,
            String storageBackend) {
    }

    public record AttachmentBinding(UUID sessionId, UUID messageId, int position) {
    }

    public record ChatAttachment(FileContent content, AttachmentBinding binding) {
        public UUID fileId() {
            return content.file().id();
        }

        public UUID sessionId() {
            return binding.sessionId();
        }

        public UUID messageId() {
            return binding.messageId();
        }

        public int position() {
            return binding.position();
        }
    }

    private record GcCandidate(UUID id, String storageBackend, String storageKey) {
    }

    private record BlobRow(
            UUID id,
            long sizeBytes,
            String storageBackend,
            String storageKey,
            String status) {
    }

    private void lockSession(UUID sessionId) {
        List<UUID> rows = jdbc.queryForList(
                "SELECT id FROM sessions WHERE id = ? FOR UPDATE", UUID.class, sessionId);
        if (rows.isEmpty()) {
            throw new FileStorageException(FileStorageException.Code.INVALID_REQUEST,
                    "Session not found");
        }
    }

    private int nextDraftPosition(UUID sessionId) {
        Integer next = jdbc.queryForObject(
                "SELECT COALESCE(MAX(position), -1) + 1 FROM session_draft_files"
                        + " WHERE session_id = ?",
                Integer.class, sessionId);
        return next == null ? 0 : next;
    }

    private void insertDraft(UUID sessionId, UUID fileId, int position) {
        jdbc.update(
                "INSERT INTO session_draft_files (session_id, file_id, position)"
                        + " VALUES (?, ?, ?)",
                sessionId, fileId, position);
    }

    private static String contentSql() {
        return "SELECT f.id, f.blob_id, f.owner_user_id, f.workspace_id, f.filename, f.kind,"
                + " f.status, f.metadata::text AS metadata_json, f.created_at, f.deleted_at,"
                + " b.sha256, b.size_bytes, b.mime_type, b.storage_key, b.storage_backend"
                + " FROM files f JOIN blob_objects b ON b.id = f.blob_id";
    }

    private static FileContent mapContent(ResultSet rs) throws java.sql.SQLException {
        return new FileContent(
                new FileRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("blob_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        rs.getObject("workspace_id", UUID.class),
                        rs.getString("filename"),
                        rs.getString("kind"),
                        rs.getString("status"),
                        rs.getString("metadata_json"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("deleted_at") == null
                                ? null : rs.getTimestamp("deleted_at").toInstant()),
                rs.getString("sha256"),
                rs.getLong("size_bytes"),
                rs.getString("mime_type"),
                rs.getString("storage_key"),
                rs.getString("storage_backend"));
    }
}
