package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.files.FileStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL metadata + CP BlobStore bytes for harness raw snapshots. */
@Service
public class JdbcHarnessRawSnapshotStore implements HarnessRawSnapshotStore {

    private static final Logger logger =
            LoggerFactory.getLogger(JdbcHarnessRawSnapshotStore.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final FileStorageService files;

    @Autowired
    public JdbcHarnessRawSnapshotStore(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            FileStorageService files) {
        this(jdbc, new TransactionTemplate(transactionManager), files);
    }

    JdbcHarnessRawSnapshotStore(
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            FileStorageService files) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.files = files;
    }

    @Override
    public void save(SaveRequest request) {
        if (request == null || request.raw() == null) {
            return;
        }
        byte[] bytes = request.raw().bytes();
        UUID fileId = files.store(
                new ByteArrayInputStream(bytes),
                new FileStorageService.NewFile(
                        request.ownerUserId(),
                        request.workspaceId(),
                        filename(request.sourceSessionId()),
                        "harness_attachment",
                        "application/zstd",
                        Map.of(
                                "source", "harness_raw_snapshot",
                                "sourceSessionId", request.sourceSessionId(),
                                "sha256", request.raw().byteHash())),
                Math.max(1, bytes.length)).id();
        transactions.execute(status -> {
            setWorkspace(request.workspaceId());
            UUID snapshotId = UUID.randomUUID();
            UUID id = jdbc.queryForObject(
                    "INSERT INTO harness_raw_snapshots"
                            + " (id, workspace_id, source_id, source_session_id, harness_kind,"
                            + " format_family, format_version, adapter_version, compression,"
                            + " byte_size, byte_hash, frame_count, session_header_json,"
                            + " storage_file_id, projection_hash, event_count, edge_count,"
                            + " task_count, todo_count, subagent_count, status, owner_user_id,"
                            + " updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'zstd-multiframe', ?, ?, ?, ?, ?,"
                            + " ?, ?, ?, ?, ?, ?, 'current', ?, NOW())"
                            + " ON CONFLICT (workspace_id, source_session_id) DO UPDATE SET"
                            + " source_id = EXCLUDED.source_id,"
                            + " harness_kind = EXCLUDED.harness_kind,"
                            + " format_family = EXCLUDED.format_family,"
                            + " format_version = EXCLUDED.format_version,"
                            + " adapter_version = EXCLUDED.adapter_version,"
                            + " byte_size = EXCLUDED.byte_size,"
                            + " byte_hash = EXCLUDED.byte_hash,"
                            + " frame_count = EXCLUDED.frame_count,"
                            + " session_header_json = EXCLUDED.session_header_json,"
                            + " storage_file_id = EXCLUDED.storage_file_id,"
                            + " projection_hash = EXCLUDED.projection_hash,"
                            + " event_count = EXCLUDED.event_count,"
                            + " edge_count = EXCLUDED.edge_count,"
                            + " task_count = EXCLUDED.task_count,"
                            + " todo_count = EXCLUDED.todo_count,"
                            + " subagent_count = EXCLUDED.subagent_count,"
                            + " owner_user_id = EXCLUDED.owner_user_id,"
                            + " status = 'current',"
                            + " deletion_state = 'retained', purged_at = NULL,"
                            + " retain_until = NOW() + INTERVAL '30 days',"
                            + " updated_at = NOW()"
                            + " RETURNING id",
                    UUID.class, snapshotId, request.workspaceId(), request.sourceId(),
                    request.sourceSessionId(), request.format().harnessKind(),
                    request.format().family(), request.format().version(),
                    request.format().adapterVersion(), bytes.length,
                    request.raw().byteHash(), request.raw().frames().size(),
                    request.raw().headerJson(), fileId, request.projectionHash(),
                    request.eventCount(), request.edgeCount(), request.taskCount(),
                    request.todoCount(), request.subagentCount(), request.ownerUserId());
            jdbc.update("DELETE FROM harness_raw_frames"
                    + " WHERE workspace_id = ? AND snapshot_id = ?",
                    request.workspaceId(), id);
            for (Frame frame : HarnessRawSnapshotStore.frames(request.raw())) {
                jdbc.update(
                        "INSERT INTO harness_raw_frames"
                                + " (id, workspace_id, snapshot_id, frame_no, byte_offset,"
                                + " compressed_size, compressed_hash, uncompressed_size,"
                                + " record_count)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        UUID.randomUUID(), request.workspaceId(), id, frame.frameNo(),
                        frame.byteOffset(), frame.compressedSize(), frame.compressedHash(),
                        frame.uncompressedSize(), frame.recordCount());
            }
            return null;
        });
    }

    @Override
    public Optional<Snapshot> find(UUID workspaceId, String sourceSessionId) {
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, workspace_id, source_id, source_session_id, harness_kind,"
                        + " format_family, format_version, adapter_version, compression,"
                        + " byte_size, byte_hash, frame_count, session_header_json,"
                        + " storage_file_id, projection_hash, event_count, edge_count,"
                        + " task_count, todo_count, subagent_count, created_at"
                        + " FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND source_session_id = ?"
                        + " AND deletion_state <> 'purged'",
                (RowMapper<Snapshot>) (rs, rowNum) -> new Snapshot(
                        rs.getObject("id", UUID.class),
                        rs.getObject("workspace_id", UUID.class),
                        rs.getObject("source_id", UUID.class),
                        rs.getString("source_session_id"),
                        rs.getString("harness_kind"),
                        rs.getString("format_family"),
                        rs.getInt("format_version"),
                        rs.getString("adapter_version"),
                        rs.getString("compression"),
                        rs.getLong("byte_size"),
                        rs.getString("byte_hash"),
                        rs.getInt("frame_count"),
                        rs.getString("session_header_json"),
                        rs.getObject("storage_file_id", UUID.class),
                        rs.getString("projection_hash"),
                        rs.getInt("event_count"),
                        rs.getInt("edge_count"),
                        rs.getInt("task_count"),
                        rs.getInt("todo_count"),
                        rs.getInt("subagent_count"),
                        instant(rs, "created_at")),
                workspaceId, sourceSessionId).stream().findFirst());
    }

    @Override
    public byte[] readBytes(UUID workspaceId, UUID storageFileId) {
        if (storageFileId == null) {
            throw new HarnessReplayException("HARNESS_RAW_MISSING", "raw snapshot has no file");
        }
        FileStorageService.FileContent content = files.findContent(storageFileId)
                .orElseThrow(() -> new HarnessReplayException(
                        "HARNESS_RAW_MISSING", "raw snapshot blob is missing"));
        if (!workspaceId.equals(content.file().workspaceId())) {
            throw new HarnessReplayException(
                    "HARNESS_RAW_MISSING", "raw snapshot belongs to another workspace");
        }
        try (java.io.InputStream input = files.open(content)) {
            return input.readAllBytes();
        } catch (java.io.IOException error) {
            throw new HarnessReplayException(
                    "HARNESS_RAW_MISSING", "raw snapshot blob cannot be read");
        }
    }

    @Override
    public List<Frame> frames(UUID workspaceId, UUID snapshotId) {
        if (snapshotId == null) {
            return List.of();
        }
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT frame_no, byte_offset, compressed_size, compressed_hash,"
                        + " uncompressed_size, record_count"
                        + " FROM harness_raw_frames"
                        + " WHERE workspace_id = ? AND snapshot_id = ?"
                        + " ORDER BY frame_no",
                (rs, rowNum) -> new Frame(
                        rs.getInt("frame_no"), rs.getLong("byte_offset"),
                        rs.getInt("compressed_size"), rs.getString("compressed_hash"),
                        rs.getInt("uncompressed_size"), rs.getInt("record_count")),
                workspaceId, snapshotId));
    }

    @Override
    public void markReplayed(UUID workspaceId, String sourceSessionId, Instant at) {
        inWorkspace(workspaceId, ignored -> jdbc.update(
                "UPDATE harness_raw_snapshots SET last_replayed_at = ?, updated_at = NOW(),"
                        + " deletion_state = CASE WHEN deletion_state = 'blocked'"
                        + " THEN 'retained' ELSE deletion_state END"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                Timestamp.from(at), workspaceId, sourceSessionId));
    }

    @Override
    public Optional<Retention> retention(UUID workspaceId, String sourceSessionId) {
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_session_id, storage_file_id, owner_user_id,"
                        + " retain_until, deletion_state, purged_at"
                        + " FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                (rs, rowNum) -> new Retention(
                        rs.getObject("id", UUID.class),
                        rs.getString("source_session_id"),
                        rs.getObject("storage_file_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        instant(rs, "retain_until"),
                        rs.getString("deletion_state"),
                        instant(rs, "purged_at")),
                workspaceId, sourceSessionId).stream().findFirst());
    }

    @Override
    public List<UUID> workspacesForRetentionSweep() {
        return jdbc.queryForList(
                "SELECT id FROM workspaces WHERE deleted_at IS NULL ORDER BY id",
                UUID.class);
    }

    @Override
    public List<Retention> retainedDue(UUID workspaceId, Instant now, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_session_id, storage_file_id, owner_user_id,"
                        + " retain_until, deletion_state, purged_at"
                        + " FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND deletion_state = 'retained'"
                        + " AND retain_until <= ?"
                        + " ORDER BY retain_until, id LIMIT ?",
                (rs, rowNum) -> new Retention(
                        rs.getObject("id", UUID.class),
                        rs.getString("source_session_id"),
                        rs.getObject("storage_file_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        instant(rs, "retain_until"),
                        rs.getString("deletion_state"),
                        instant(rs, "purged_at")),
                workspaceId, Timestamp.from(now), limit));
    }

    @Override
    public void markBlocked(UUID workspaceId, String sourceSessionId, Instant at) {
        inWorkspace(workspaceId, ignored -> jdbc.update(
                "UPDATE harness_raw_snapshots SET deletion_state = 'blocked',"
                        + " updated_at = ?"
                        + " WHERE workspace_id = ? AND source_session_id = ?"
                        + " AND deletion_state = 'retained'",
                Timestamp.from(at), workspaceId, sourceSessionId));
    }

    @Override
    public boolean purge(UUID workspaceId, String sourceSessionId, Instant at) {
        Retention retention = transactions.execute(status -> {
            setWorkspace(workspaceId);
            List<Retention> rows = jdbc.query(
                    "SELECT id, source_session_id, storage_file_id, owner_user_id,"
                            + " retain_until, deletion_state, purged_at"
                            + " FROM harness_raw_snapshots"
                            + " WHERE workspace_id = ? AND source_session_id = ?"
                            + " AND deletion_state = 'retained' FOR UPDATE",
                    (rs, rowNum) -> new Retention(
                            rs.getObject("id", UUID.class),
                            rs.getString("source_session_id"),
                            rs.getObject("storage_file_id", UUID.class),
                            rs.getObject("owner_user_id", UUID.class),
                            instant(rs, "retain_until"),
                            rs.getString("deletion_state"),
                            instant(rs, "purged_at")),
                    workspaceId, sourceSessionId);
            if (rows.isEmpty()) {
                return null;
            }
            Retention found = rows.getFirst();
            jdbc.update(
                    "UPDATE harness_raw_snapshots SET deletion_state = 'purged',"
                            + " purged_at = ?, storage_file_id = NULL, updated_at = ?"
                            + " WHERE workspace_id = ? AND id = ?",
                    Timestamp.from(at), Timestamp.from(at), workspaceId, found.snapshotId());
            jdbc.update("DELETE FROM harness_raw_frames"
                            + " WHERE workspace_id = ? AND snapshot_id = ?",
                    workspaceId, found.snapshotId());
            return found;
        });
        if (retention == null) {
            return false;
        }
        softDeleteBlob(retention.storageFileId(), retention.ownerUserId());
        return true;
    }

    private void softDeleteBlob(UUID fileId, UUID ownerUserId) {
        if (fileId == null) {
            return;
        }
        UUID owner = ownerUserId;
        if (owner == null) {
            owner = files.findContent(fileId)
                    .map(content -> content.file().ownerUserId())
                    .orElse(null);
        }
        if (owner == null || !files.softDelete(fileId, owner)) {
            logger.warn("harness raw blob {} could not be soft-deleted (owner={})",
                    fileId, owner);
        }
    }

    private static String filename(String sourceSessionId) {
        String safe = sourceSessionId == null ? "session"
                : sourceSessionId.replaceAll("[^A-Za-z0-9._-]", "_");
        String name = "harness-" + safe + "-raw.zstd";
        return name.length() <= 255 ? name : name.substring(0, 255);
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private void setWorkspace(UUID workspaceId) {
        jdbc.queryForObject(
                "SELECT set_config('app.workspace_id', ?, true)",
                String.class, workspaceId.toString());
    }

    private <T> T inWorkspace(UUID workspaceId, JdbcWork<T> work) {
        return transactions.execute(status -> {
            setWorkspace(workspaceId);
            return work.run(jdbc);
        });
    }

    @FunctionalInterface
    private interface JdbcWork<T> {
        T run(JdbcTemplate jdbc);
    }
}
