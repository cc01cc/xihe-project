package com.cc01cc.p.xihe.cp.harness;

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
}
