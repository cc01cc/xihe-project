package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.files.FileStorageService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL metadata + CP BlobStore bytes for harness raw snapshots. */
@Service
public class JdbcHarnessRawSnapshotStore implements HarnessRawSnapshotStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final FileStorageService files;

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
                            + " status = 'current', updated_at = NOW()"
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
                        + " WHERE workspace_id = ? AND source_session_id = ?",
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
    public void markReplayed(UUID workspaceId, String sourceSessionId, Instant at) {
        inWorkspace(workspaceId, ignored -> jdbc.update(
                "UPDATE harness_raw_snapshots SET last_replayed_at = ?, updated_at = NOW()"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                Timestamp.from(at), workspaceId, sourceSessionId));
    }

    @Override
    public Optional<Retention> retention(UUID workspaceId, String sourceSessionId) {
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, storage_file_id, owner_user_id, retain_until, deletion_state"
                        + " FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                (rs, rowNum) -> new Retention(
                        rs.getObject("id", UUID.class),
                        rs.getObject("storage_file_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        instant(rs, "retain_until"),
                        rs.getString("deletion_state")),
                workspaceId, sourceSessionId).stream().findFirst());
    }

    @Override
    public boolean purge(UUID workspaceId, String sourceSessionId) {
        Retention retention = retention(workspaceId, sourceSessionId).orElse(null);
        if (retention == null) {
            return false;
        }
        inWorkspace(workspaceId, ignored -> jdbc.update(
                "DELETE FROM harness_raw_snapshots"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                workspaceId, sourceSessionId));
        if (retention.storageFileId() != null && retention.ownerUserId() != null) {
            files.softDelete(retention.storageFileId(), retention.ownerUserId());
        }
        return true;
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
