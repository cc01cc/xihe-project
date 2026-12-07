package com.cc01cc.p.xihe.cp.harness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PostgreSQL ingress ledger for harness imports.
 *
 * <p>Every statement runs after {@code set_config('app.workspace_id', ...)}
 * so V255 FORCE RLS is the access boundary. Job rows contain detection and
 * counters only, never message bodies or attachment bytes.</p>
 */
@Service
public class JdbcHarnessIngressStore implements HarnessIngressStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcHarnessIngressStore(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public UUID startImport(Start start) {
        requireWorkspace(start.workspaceId());
        return inWorkspace(start.workspaceId(), ignored -> {
            UUID importId = UUID.randomUUID();
            HarnessFormatRegistry.AdapterFormat format = start.declaredFormat();
            jdbc.update(
                    "INSERT INTO harness_imports"
                            + " (id, workspace_id, source_kind, source_id, owner_user_id,"
                            + " status, dry_run, format_family, format_version, adapter_version,"
                            + " normalized_schema_version, projection_domain)"
                            + " VALUES (?, ?, ?, ?, ?, 'running', ?, ?, ?, ?, ?, ?)",
                    importId, start.workspaceId(), start.sourceKind(), start.sourceId(),
                    principalId(start.ownerPrincipalId()), start.dryRun(),
                    format == null ? null : format.family(),
                    format == null ? null : format.version(),
                    format == null ? null : format.adapterVersion(),
                    format == null ? null : format.normalizedSchemaVersion(),
                    format == null ? null : format.projectionDomain());
            return importId;
        });
    }

    @Override
    public void finishImport(UUID workspaceId, UUID importId, Finish finish) {
        requireWorkspace(workspaceId);
        if (importId == null) {
            return;
        }
        inWorkspace(workspaceId, ignored -> {
            jdbc.update(
                    "UPDATE harness_imports SET status = ?, listed_count = ?,"
                            + " imported_count = ?, skipped_count = ?, failed_count = ?,"
                            + " error_code = ?, finished_at = NOW()"
                            + " WHERE workspace_id = ? AND id = ?",
                    finish.status(), finish.listed(), finish.imported(), finish.skipped(),
                    finish.failed(), finish.errorCode(), workspaceId, importId);
            return null;
        });
    }

    @Override
    public void recordItem(UUID workspaceId, UUID importId, Item item) {
        requireWorkspace(workspaceId);
        if (importId == null) {
            return;
        }
        HarnessFormatRegistry.Detection detection = item.detection();
        HarnessFormatRegistry.Resolution resolution = item.resolution();
        inWorkspace(workspaceId, ignored -> {
            jdbc.update(
                    "INSERT INTO harness_import_items"
                            + " (id, workspace_id, import_id, source_session_id, status, cursor,"
                            + " completeness, format_family, format_version, adapter_version,"
                            + " normalized_schema_version, projection_domain,"
                            + " detection_confidence, detection_evidence,"
                            + " event_count, chunk_count, attachment_count,"
                            + " error_code, error_detail, finished_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())"
                            + " ON CONFLICT (workspace_id, import_id, source_session_id)"
                            + " DO UPDATE SET status = EXCLUDED.status, cursor = EXCLUDED.cursor,"
                            + " completeness = EXCLUDED.completeness,"
                            + " format_family = EXCLUDED.format_family,"
                            + " format_version = EXCLUDED.format_version,"
                            + " adapter_version = EXCLUDED.adapter_version,"
                            + " normalized_schema_version = EXCLUDED.normalized_schema_version,"
                            + " projection_domain = EXCLUDED.projection_domain,"
                            + " detection_confidence = EXCLUDED.detection_confidence,"
                            + " detection_evidence = EXCLUDED.detection_evidence,"
                            + " event_count = EXCLUDED.event_count,"
                            + " chunk_count = EXCLUDED.chunk_count,"
                            + " attachment_count = EXCLUDED.attachment_count,"
                            + " error_code = EXCLUDED.error_code,"
                            + " error_detail = EXCLUDED.error_detail,"
                            + " finished_at = NOW()",
                    UUID.randomUUID(), workspaceId, importId, item.sourceSessionId(),
                    item.status(), item.cursor(),
                    value(item.completeness()),
                    detection == null ? null : detection.formatFamily(),
                    detection == null ? null : detection.formatVersion(),
                    resolution == null || resolution.adapterVersion().isBlank()
                            ? null : resolution.adapterVersion(),
                    resolution == null || resolution.normalizedSchemaVersion().isBlank()
                            ? null : resolution.normalizedSchemaVersion(),
                    resolution == null || resolution.projectionDomain().isBlank()
                            ? null : resolution.projectionDomain(),
                    detection == null ? null : detection.confidence().name().toLowerCase(
                            java.util.Locale.ROOT),
                    detection == null ? null : detection.evidence(),
                    item.eventCount(), item.chunkCount(), item.attachmentCount(),
                    item.errorCode(), item.errorDetail());
            return null;
        });
    }

    @Override
    public void updateSourceDetection(
            UUID workspaceId,
            UUID sourceRowId,
            HarnessFormatRegistry.Detection detection,
            HarnessFormatRegistry.Resolution resolution) {
        requireWorkspace(workspaceId);
        if (sourceRowId == null || detection == null) {
            return;
        }
        inWorkspace(workspaceId, ignored -> {
            jdbc.update(
                    "UPDATE harness_sources SET format_family = ?,"
                            + " detected_format_version = ?, adapter_version = ?,"
                            + " detection_confidence = ?, detection_evidence = ?,"
                            + " last_detected_at = NOW()"
                            + " WHERE workspace_id = ? AND id = ?",
                    detection.formatFamily(),
                    detection.formatVersion() > 0 ? detection.formatVersion() : null,
                    resolution == null || resolution.adapterVersion().isBlank()
                            ? null : resolution.adapterVersion(),
                    detection.confidence().name().toLowerCase(java.util.Locale.ROOT),
                    detection.evidence(),
                    workspaceId, sourceRowId);
            return null;
        });
    }

    @Override
    public List<ItemView> listRecentItems(
            UUID workspaceId, String viewerPrincipalId, int limit) {
        requireWorkspace(workspaceId);
        if (viewerPrincipalId == null || viewerPrincipalId.isBlank()) {
            return List.of();
        }
        int bounded = Math.max(1, Math.min(limit, 200));
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT i.id, i.import_id, h.source_kind, h.source_id,"
                        + " h.owner_user_id, i.source_session_id, i.status, i.completeness,"
                        + " i.format_family, i.format_version, i.adapter_version,"
                        + " i.normalized_schema_version, i.projection_domain,"
                        + " i.detection_confidence, i.detection_evidence,"
                        + " i.event_count, i.chunk_count, i.attachment_count,"
                        + " i.error_code, i.error_detail, i.started_at, i.finished_at"
                        + " FROM harness_import_items i"
                        + " JOIN harness_imports h ON h.workspace_id = i.workspace_id"
                        + " AND h.id = i.import_id"
                        + " WHERE i.workspace_id = ? AND h.owner_user_id = ?::uuid"
                        + " ORDER BY i.started_at DESC, i.id DESC"
                        + " LIMIT ?",
                (rs, rowNum) -> new ItemView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("import_id", UUID.class),
                        rs.getString("source_kind"),
                        rs.getString("source_id"),
                        rs.getObject("owner_user_id", UUID.class).toString(),
                        rs.getString("source_session_id"),
                        rs.getString("status"),
                        rs.getString("completeness"),
                        rs.getString("format_family"),
                        integer(rs, "format_version"),
                        rs.getString("adapter_version"),
                        rs.getString("normalized_schema_version"),
                        rs.getString("projection_domain"),
                        rs.getString("detection_confidence"),
                        rs.getString("detection_evidence"),
                        rs.getInt("event_count"),
                        rs.getInt("chunk_count"),
                        rs.getInt("attachment_count"),
                        rs.getString("error_code"),
                        rs.getString("error_detail"),
                        instant(rs, "started_at"),
                        instant(rs, "finished_at")),
                workspaceId, viewerPrincipalId, bounded));
    }

    private static String value(Enum<?> value) {
        return value == null ? null : value.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static Integer integer(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        Number value = (Number) rs.getObject(column);
        return value == null ? null : value.intValue();
    }

    private static Instant instant(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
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
