package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Durable ingress ledger for one harness import run.
 *
 * <p>This is the XH-owned access layer, not a projection domain. It records
 * the job, per-session detection and outcome so an unsupported or unverified
 * format leaves evidence without writing normalized rows.</p>
 */
public interface HarnessIngressStore {

    UUID startImport(Start start);

    void finishImport(UUID workspaceId, UUID importId, Finish finish);

    void recordItem(UUID workspaceId, UUID importId, Item item);

    void updateSourceDetection(UUID workspaceId, UUID sourceRowId,
            HarnessFormatRegistry.Detection detection,
            HarnessFormatRegistry.Resolution resolution);

    /**
     * Latest per-session detection/outcome rows for the browse face. These rows
     * explain {@code metadata_only}, {@code unverified} and failed imports even
     * when no normalized session row exists. Defaults to empty for stores that
     * do not persist the ingress ledger.
     */
    default List<ItemView> listRecentItems(
            UUID workspaceId, String viewerPrincipalId, int limit) {
        return List.of();
    }

    record Start(
            UUID workspaceId,
            String sourceKind,
            String sourceId,
            String ownerPrincipalId,
            boolean dryRun,
            HarnessFormatRegistry.AdapterFormat declaredFormat) {
    }

    record Finish(
            String status,
            int listed,
            int imported,
            int skipped,
            int failed,
            String errorCode) {
    }

    record Item(
            String sourceSessionId,
            String status,
            String cursor,
            HarnessFormatRegistry.Completeness completeness,
            HarnessFormatRegistry.Detection detection,
            HarnessFormatRegistry.Resolution resolution,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            String errorCode,
            String errorDetail) {
    }

    record ItemView(
            UUID id,
            UUID importId,
            String sourceKind,
            String sourceId,
            String ownerPrincipalId,
            String sourceSessionId,
            String status,
            String completeness,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String projectionDomain,
            String detectionConfidence,
            String detectionEvidence,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            String errorCode,
            String errorDetail,
            Instant startedAt,
            Instant finishedAt) {

        public boolean metadataOnly() {
            return "metadata_only".equalsIgnoreCase(completeness)
                    || "metadata_only".equalsIgnoreCase(status)
                    || "unverified".equalsIgnoreCase(detectionConfidence);
        }
    }
}
