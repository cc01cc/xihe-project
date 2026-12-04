package com.cc01cc.p.xihe.cp.harness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL persistence for the five-store harness history slice.
 *
 * <p>Every operation is workspace-scoped and starts with
 * {@code app.workspace_id}, so the RLS policies in V243 are the access
 * boundary rather than an application-only filter.</p>
 */
@Service
public class JdbcHarnessHistoryStore implements HarnessHistoryStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcHarnessHistoryStore(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public Optional<HarnessSource> findSource(
            UUID workspaceId, String sourceKind, String sourceId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_kind, source_id, label, owner_user_id, visibility, created_at,"
                        + " last_import_at"
                        + " FROM harness_sources"
                        + " WHERE workspace_id = ? AND source_kind = ? AND source_id = ?",
                (RowMapper<HarnessSource>) (rs, rowNum) -> new HarnessSource(
                        rs.getObject("id", UUID.class),
                        rs.getString("source_kind"),
                        rs.getString("source_id"),
                        rs.getString("label"),
                        rs.getObject("owner_user_id", UUID.class).toString(),
                        visibility(rs.getString("visibility")),
                        instant(rs, "created_at"),
                        instant(rs, "last_import_at")),
                workspaceId, sourceKind, sourceId).stream().findFirst());
    }

    @Override
    public HarnessSource ensureSource(UUID workspaceId, NewSource source) {
        return ensureSource(workspaceId, source, null);
    }

    @Override
    public HarnessSource ensureSource(
            UUID workspaceId, NewSource source, SourceFormat format) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> {
            UUID sourceRowId = UUID.randomUUID();
            jdbc.update(
                    "INSERT INTO harness_sources"
                            + " (id, workspace_id, source_kind, source_id, label, owner_user_id,"
                            + " visibility, created_at, last_import_at,"
                            + " format_family, detected_format_version, adapter_version,"
                            + " detection_confidence, detection_evidence, last_detected_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, 'private', NOW(), NULL,"
                            + " ?, ?, ?, ?, ?, NOW())"
                            + " ON CONFLICT (workspace_id, source_kind, source_id)"
                            + " DO UPDATE SET label = EXCLUDED.label,"
                            + " owner_user_id = EXCLUDED.owner_user_id,"
                            + " format_family = COALESCE(EXCLUDED.format_family,"
                            + " harness_sources.format_family),"
                            + " detected_format_version = COALESCE("
                            + " EXCLUDED.detected_format_version,"
                            + " harness_sources.detected_format_version),"
                            + " adapter_version = COALESCE(EXCLUDED.adapter_version,"
                            + " harness_sources.adapter_version),"
                            + " detection_confidence = COALESCE("
                            + " EXCLUDED.detection_confidence,"
                            + " harness_sources.detection_confidence),"
                            + " detection_evidence = COALESCE(EXCLUDED.detection_evidence,"
                            + " harness_sources.detection_evidence),"
                            + " last_detected_at = NOW()",
                    sourceRowId, workspaceId, source.sourceKind(), source.sourceId(),
                    source.label(), principalId(source.ownerPrincipalId()),
                    format == null ? null : format.formatFamily(),
                    format == null ? null : format.formatVersion(),
                    format == null ? null : format.adapterVersion(),
                    format == null ? null : format.detectionConfidence(),
                    format == null ? null : format.detectionEvidence());
            return jdbc.query(
                    "SELECT id, source_kind, source_id, label, owner_user_id, visibility, created_at,"
                            + " last_import_at"
                            + " FROM harness_sources"
                            + " WHERE workspace_id = ? AND source_kind = ? AND source_id = ?",
                    (RowMapper<HarnessSource>) (rs, rowNum) -> new HarnessSource(
                            rs.getObject("id", UUID.class),
                            rs.getString("source_kind"),
                            rs.getString("source_id"),
                            rs.getString("label"),
                            rs.getObject("owner_user_id", UUID.class).toString(),
                            visibility(rs.getString("visibility")),
                            instant(rs, "created_at"),
                            instant(rs, "last_import_at")),
                    workspaceId, source.sourceKind(), source.sourceId())
                    .stream().findFirst()
                    .orElseThrow(() -> new IllegalStateException("Harness source disappeared"));
        });
    }

    @Override
    public Optional<HarnessSession> findSession(
            UUID workspaceId, UUID sourceId, String sourceSessionId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_id, source_session_id, title, cwd_label, started_at, ended_at,"
                        + " source_hash, cursor, owner_user_id, visibility, last_imported_at"
                        + " FROM harness_sessions"
                        + " WHERE workspace_id = ? AND source_id = ? AND source_session_id = ?",
                (RowMapper<HarnessSession>) (rs, rowNum) -> session(rs),
                workspaceId, sourceId, sourceSessionId).stream().findFirst());
    }

    @Override
    public List<HarnessSession> listSessions(UUID workspaceId, UUID sourceId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_id, source_session_id, title, cwd_label, started_at, ended_at,"
                        + " source_hash, cursor, owner_user_id, visibility, last_imported_at"
                        + " FROM harness_sessions"
                        + " WHERE workspace_id = ? AND source_id = ?"
                        + " ORDER BY source_session_id",
                (RowMapper<HarnessSession>) (rs, rowNum) -> session(rs),
                workspaceId, sourceId));
    }

    @Override
    public List<HarnessSession> listSessions(UUID workspaceId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_id, source_session_id, title, cwd_label, started_at, ended_at,"
                        + " source_hash, cursor, owner_user_id, visibility, last_imported_at"
                        + " FROM harness_sessions"
                        + " WHERE workspace_id = ?"
                        + " ORDER BY last_imported_at DESC NULLS LAST, source_session_id",
                (RowMapper<HarnessSession>) (rs, rowNum) -> session(rs),
                workspaceId));
    }

    @Override
    public Optional<HarnessSession> findSession(UUID workspaceId, UUID sessionId) {
        requireWorkspace(workspaceId);
        if (sessionId == null) {
            return Optional.empty();
        }
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_id, source_session_id, title, cwd_label, started_at, ended_at,"
                        + " source_hash, cursor, owner_user_id, visibility, last_imported_at"
                        + " FROM harness_sessions"
                        + " WHERE workspace_id = ? AND id = ?",
                (RowMapper<HarnessSession>) (rs, rowNum) -> session(rs),
                workspaceId, sessionId).stream().findFirst());
    }

    @Override
    public Optional<SourceIdentity> sourceIdentity(UUID workspaceId, UUID sessionId) {
        requireWorkspace(workspaceId);
        if (sessionId == null) {
            return Optional.empty();
        }
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT s.source_kind, s.format_family,"
                        + " COALESCE(hs.source_format_version,"
                        + " s.detected_format_version) AS format_version,"
                        + " COALESCE(hs.adapter_version, s.adapter_version)"
                        + " AS adapter_version"
                        + " FROM harness_sessions hs"
                        + " JOIN harness_sources s ON s.id = hs.source_id"
                        + " AND s.workspace_id = hs.workspace_id"
                        + " WHERE hs.workspace_id = ? AND hs.id = ?",
                (rs, rowNum) -> {
                    Number version = (Number) rs.getObject("format_version");
                    return new SourceIdentity(
                            rs.getString("source_kind"),
                            rs.getString("format_family"),
                            version == null ? null : version.intValue(),
                            rs.getString("adapter_version"));
                },
                workspaceId, sessionId).stream().findFirst());
    }

    @Override
    public void applySession(UUID workspaceId, SessionBatch batch) {
        requireWorkspace(workspaceId);
        inWorkspace(workspaceId, ignored -> {
            upsertSession(workspaceId, batch);
            for (EventBatch eventBatch : batch.events()) {
                upsertEvent(workspaceId, eventBatch.event());
                deleteEventChunks(workspaceId, eventBatch.event().id());
                deleteEventAttachmentLinks(workspaceId, eventBatch.event().id());
                for (HarnessEventChunk chunk : eventBatch.chunks()) {
                    insertChunk(workspaceId, chunk);
                }
                for (HarnessAttachmentLink link : eventBatch.attachments()) {
                    insertAttachmentLink(workspaceId, link);
                }
            }
            jdbc.update(
                    "UPDATE harness_sources SET last_import_at = ?"
                            + " WHERE workspace_id = ? AND id = ?",
                    timestamp(batch.session().lastImportedAt()),
                    workspaceId,
                    batch.session().sourceId());
            return null;
        });
    }

    @Override
    public Optional<HarnessEvent> findEvent(
            UUID workspaceId, UUID sessionId, String sourceEventId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, session_id, source_event_id, sequence, role, event_type,"
                        + " content_text, tool_name, occurred_at, content_hash, raw_file_id"
                        + " FROM harness_events"
                        + " WHERE workspace_id = ? AND session_id = ? AND source_event_id = ?",
                (RowMapper<HarnessEvent>) (rs, rowNum) -> event(rs),
                workspaceId, sessionId, sourceEventId).stream().findFirst());
    }

    @Override
    public List<HarnessEvent> listEvents(UUID workspaceId, UUID sessionId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, session_id, source_event_id, sequence, role, event_type,"
                        + " content_text, tool_name, occurred_at, content_hash, raw_file_id"
                        + " FROM harness_events"
                        + " WHERE workspace_id = ? AND session_id = ?"
                        + " ORDER BY sequence",
                (RowMapper<HarnessEvent>) (rs, rowNum) -> event(rs),
                workspaceId, sessionId));
    }

    @Override
    public List<HarnessEventChunk> listChunks(UUID workspaceId, UUID eventId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, event_id, chunk_no, chunk_text"
                        + " FROM harness_event_chunks"
                        + " WHERE workspace_id = ? AND event_id = ?"
                        + " ORDER BY chunk_no",
                (RowMapper<HarnessEventChunk>) (rs, rowNum) -> new HarnessEventChunk(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getInt("chunk_no"),
                        rs.getString("chunk_text")),
                workspaceId, eventId));
    }

    @Override
    public List<HarnessAttachmentLink> listAttachmentLinks(UUID workspaceId, UUID eventId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, harness_event_id, file_id, source_kind, source_ref, original_name,"
                        + " mime_type, size_bytes, status"
                        + " FROM harness_attachment_links"
                        + " WHERE workspace_id = ? AND harness_event_id = ?"
                        + " ORDER BY source_kind, source_ref",
                (RowMapper<HarnessAttachmentLink>) (rs, rowNum) -> new HarnessAttachmentLink(
                        rs.getObject("id", UUID.class),
                        rs.getObject("harness_event_id", UUID.class),
                        rs.getObject("file_id", UUID.class),
                        attachmentSourceKind(rs.getString("source_kind")),
                        rs.getString("source_ref"),
                        rs.getString("original_name"),
                        rs.getString("mime_type"),
                        rs.getLong("size_bytes"),
                        attachmentStatus(rs.getString("status"))),
                workspaceId, eventId));
    }

    @Override
    public boolean isMaterializedFileUsable(UUID workspaceId, UUID fileId) {
        requireWorkspace(workspaceId);
        if (fileId == null) {
            return false;
        }
        return inWorkspace(workspaceId, ignored -> !jdbc.queryForList(
                "SELECT 1 FROM files f JOIN blob_objects b ON b.id = f.blob_id"
                        + " WHERE f.id = ? AND f.workspace_id = ?"
                        + " AND f.status = 'active' AND b.status = 'committed'",
                Integer.class, fileId, workspaceId).isEmpty());
    }

    private void upsertSession(UUID workspaceId, SessionBatch batch) {
        HarnessSession session = batch.session();
        SessionFormat format = batch.format() == null
                ? SessionFormat.empty() : batch.format();
        jdbc.update(
                "INSERT INTO harness_sessions"
                        + " (id, workspace_id, source_id, source_session_id, title, cwd_label,"
                        + " started_at, ended_at, source_hash, cursor, owner_user_id, visibility,"
                        + " last_imported_at, created_at, source_format_version, adapter_version,"
                        + " normalized_schema_version, completeness, projection_domain)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (workspace_id, id) DO UPDATE SET"
                        + " source_id = EXCLUDED.source_id,"
                        + " source_session_id = EXCLUDED.source_session_id,"
                        + " title = EXCLUDED.title, cwd_label = EXCLUDED.cwd_label,"
                        + " started_at = EXCLUDED.started_at, ended_at = EXCLUDED.ended_at,"
                        + " source_hash = EXCLUDED.source_hash, cursor = EXCLUDED.cursor,"
                        + " owner_user_id = EXCLUDED.owner_user_id,"
                        + " visibility = EXCLUDED.visibility,"
                        + " last_imported_at = EXCLUDED.last_imported_at,"
                        + " source_format_version = EXCLUDED.source_format_version,"
                        + " adapter_version = EXCLUDED.adapter_version,"
                        + " normalized_schema_version = EXCLUDED.normalized_schema_version,"
                        + " completeness = EXCLUDED.completeness,"
                        + " projection_domain = EXCLUDED.projection_domain",
                session.id(), workspaceId, session.sourceId(), session.sourceSessionId(),
                session.title(), session.cwdLabel(), timestamp(session.startedAt()),
                timestamp(session.endedAt()), session.sourceHash(), session.cursor(),
                principalId(session.ownerPrincipalId()),
                session.visibility().name().toLowerCase(Locale.ROOT),
                timestamp(session.lastImportedAt()),
                format.formatVersion(),
                format.adapterVersion(),
                format.normalizedSchemaVersion(),
                format.completeness() == null ? "full" : format.completeness(),
                format.projectionDomain());
    }

    private void deleteEventChunks(UUID workspaceId, UUID eventId) {
        jdbc.update(
                "DELETE FROM harness_event_chunks"
                        + " WHERE workspace_id = ? AND event_id = ?",
                workspaceId, eventId);
    }

    private void deleteEventAttachmentLinks(UUID workspaceId, UUID eventId) {
        jdbc.update(
                "DELETE FROM harness_attachment_links"
                        + " WHERE workspace_id = ? AND harness_event_id = ?",
                workspaceId, eventId);
    }

    private void upsertEvent(UUID workspaceId, HarnessEvent event) {
        jdbc.update(
                "INSERT INTO harness_events"
                        + " (id, workspace_id, session_id, source_event_id, sequence, role,"
                        + " event_type, content_text, tool_name, occurred_at, content_hash,"
                        + " raw_file_id)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (workspace_id, session_id, source_event_id) DO UPDATE SET"
                        + " sequence = EXCLUDED.sequence, role = EXCLUDED.role,"
                        + " event_type = EXCLUDED.event_type,"
                        + " content_text = EXCLUDED.content_text,"
                        + " tool_name = EXCLUDED.tool_name,"
                        + " occurred_at = EXCLUDED.occurred_at,"
                        + " content_hash = EXCLUDED.content_hash,"
                        + " raw_file_id = EXCLUDED.raw_file_id",
                event.id(), workspaceId, event.sessionId(), event.sourceEventId(),
                event.sequence(), event.role(), event.eventType(), event.contentText(),
                event.toolName(), timestamp(event.occurredAt()), event.contentHash(),
                event.rawFileId());
    }

    private void insertChunk(UUID workspaceId, HarnessEventChunk chunk) {
        jdbc.update(
                "INSERT INTO harness_event_chunks"
                        + " (id, workspace_id, event_id, chunk_no, chunk_text)"
                        + " VALUES (?, ?, ?, ?, ?)",
                chunk.id(), workspaceId, chunk.eventId(), chunk.chunkNo(), chunk.text());
    }

    private void insertAttachmentLink(UUID workspaceId, HarnessAttachmentLink link) {
        jdbc.update(
                "INSERT INTO harness_attachment_links"
                        + " (id, workspace_id, harness_event_id, file_id, source_kind, source_ref,"
                        + " original_name, mime_type, size_bytes, status)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                link.id(), workspaceId, link.eventId(), link.fileId(),
                link.sourceKind().name().toLowerCase(Locale.ROOT),
                link.sourceRef(), link.originalName(), link.mimeType(), link.sizeBytes(),
                link.status().name().toLowerCase(Locale.ROOT));
    }

    private static HarnessSession session(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new HarnessSession(
                rs.getObject("id", UUID.class),
                rs.getObject("source_id", UUID.class),
                rs.getString("source_session_id"),
                rs.getString("title"),
                rs.getString("cwd_label"),
                instant(rs, "started_at"),
                instant(rs, "ended_at"),
                rs.getString("source_hash"),
                rs.getString("cursor"),
                rs.getObject("owner_user_id", UUID.class).toString(),
                visibility(rs.getString("visibility")),
                instant(rs, "last_imported_at"));
    }

    private static HarnessEvent event(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new HarnessEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getString("source_event_id"),
                rs.getLong("sequence"),
                rs.getString("role"),
                rs.getString("event_type"),
                rs.getString("content_text"),
                rs.getString("tool_name"),
                instant(rs, "occurred_at"),
                rs.getString("content_hash"),
                rs.getObject("raw_file_id", UUID.class));
    }

    private static Instant instant(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Visibility visibility(String value) {
        return Visibility.valueOf(value.toUpperCase(Locale.ROOT));
    }

    private static AttachmentSourceKind attachmentSourceKind(String value) {
        return AttachmentSourceKind.valueOf(value.toUpperCase(Locale.ROOT));
    }

    private static AttachmentStatus attachmentStatus(String value) {
        return AttachmentStatus.valueOf(value.toUpperCase(Locale.ROOT));
    }

    private static UUID principalId(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException error) {
            throw new IllegalArgumentException("Harness owner must be a UUID", error);
        }
    }

    private static void requireWorkspace(UUID workspaceId) {
        if (workspaceId == null) {
            throw new IllegalArgumentException("workspaceId is required");
        }
    }

    private <T> T inWorkspace(UUID workspaceId, JdbcWork<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject(
                    "SELECT set_config('app.workspace_id', ?, true)",
                    String.class,
                    workspaceId.toString());
            return work.run(jdbc);
        });
    }

    @FunctionalInterface
    private interface JdbcWork<T> {
        T run(JdbcTemplate jdbc);
    }
}
