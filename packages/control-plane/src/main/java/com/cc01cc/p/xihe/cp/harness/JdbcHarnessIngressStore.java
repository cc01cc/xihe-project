package com.cc01cc.p.xihe.cp.harness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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

    private static String value(Enum<?> value) {
        return value == null ? null : value.name().toLowerCase(java.util.Locale.ROOT);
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
