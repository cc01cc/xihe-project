package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Minimal raw snapshot retention/cleanup policy.
 *
 * <p>Raw is the only rebuild source. Cleanup therefore refuses to remove a
 * snapshot whose normalized projection is absent, and respects
 * {@code retain_until} unless the caller explicitly forces a purge.</p>
 */
@Service
public class HarnessRawRetentionService {

    private static final Logger logger =
            LoggerFactory.getLogger(HarnessRawRetentionService.class);
    private static final String SYSTEM_ACTOR = "system:harness-raw-retention";

    private final HarnessRawSnapshotStore rawSnapshots;
    private final HarnessDomainStore domains;
    private final AuditLogger audit;

    @Value("${cp.harness.raw.retention-sweep-enabled:true}")
    private boolean sweepEnabled = true;

    @Value("${cp.harness.raw.retention-sweep-batch:50}")
    private int sweepBatch = 50;

    @Value("${cp.harness.raw.retention-sweep-max-batches:20}")
    private int sweepMaxBatches = 20;

    public HarnessRawRetentionService(
            HarnessRawSnapshotStore rawSnapshots,
            HarnessDomainStore domains,
            AuditLogger audit) {
        this.rawSnapshots = rawSnapshots;
        this.domains = domains;
        this.audit = audit;
    }

    public CleanupResult cleanup(
            UUID workspaceId, String sourceSessionId, String actor, boolean force, Instant now) {
        HarnessRawSnapshotStore.Retention retention = rawSnapshots
                .retention(workspaceId, sourceSessionId)
                .filter(value -> !"purged".equals(value.deletionState()))
                .orElseThrow(() -> new HarnessReplayException(
                        "HARNESS_RAW_MISSING", "no raw snapshot for session " + sourceSessionId));
        HarnessDomainStore.ProjectionStats stats =
                domains.stats(workspaceId, sourceSessionId);
        if (stats.sessions() == 0) {
            throw new HarnessReplayException(
                    "HARNESS_RAW_REQUIRED_FOR_REBUILD",
                    "raw snapshot is required because the projection is missing");
        }
        if (!force && retention.retainUntil() != null
                && now.isBefore(retention.retainUntil())) {
            throw new HarnessReplayException(
                    "HARNESS_RAW_RETENTION_ACTIVE",
                    "raw snapshot retention window is still active");
        }
        boolean purged = rawSnapshots.purge(workspaceId, sourceSessionId, now);
        audit.record(null, "harness.raw", "harness.raw.purged",
                "outcome=" + (purged ? "purged" : "missing")
                        + " session=" + sourceSessionId,
                workspaceId.toString(), actor);
        return new CleanupResult(sourceSessionId, purged, retention.retainUntil());
    }

    /**
     * Conservative periodic sweep: only snapshots whose retention window has
     * ended are considered, and any snapshot whose projection is missing is
     * marked blocked instead of being deleted.
     */
    @Scheduled(
            fixedDelayString = "${cp.harness.raw.retention-sweep-interval-ms:21600000}",
            initialDelayString = "${cp.harness.raw.retention-sweep-initial-delay-ms:600000}")
    public void sweep() {
        if (!sweepEnabled) {
            return;
        }
        sweep(Instant.now());
    }

    public SweepResult sweep(Instant now) {
        int purged = 0;
        int blocked = 0;
        int failed = 0;
        int limit = Math.max(1, sweepBatch);
        int maxBatches = Math.max(1, sweepMaxBatches);
        for (UUID workspaceId : rawSnapshots.workspacesForRetentionSweep()) {
            for (int batch = 0; batch < maxBatches; batch++) {
                List<HarnessRawSnapshotStore.Retention> due;
                try {
                    due = rawSnapshots.retainedDue(workspaceId, now, limit);
                } catch (RuntimeException error) {
                    failed++;
                    logger.warn("harness raw retention scan failed for workspace {}",
                            workspaceId, error);
                    break;
                }
                if (due.isEmpty()) {
                    break;
                }
                int progressed = 0;
                for (HarnessRawSnapshotStore.Retention retention : due) {
                    String sourceSessionId = retention.sourceSessionId();
                    try {
                        if (domains.stats(workspaceId, sourceSessionId).sessions() == 0) {
                            rawSnapshots.markBlocked(workspaceId, sourceSessionId, now);
                            audit.record(null, "harness.raw", "harness.raw.retention",
                                    "outcome=blocked reason=projection_missing session="
                                            + sourceSessionId,
                                    workspaceId.toString(), SYSTEM_ACTOR);
                            blocked++;
                            progressed++;
                            continue;
                        }
                        if (rawSnapshots.purge(workspaceId, sourceSessionId, now)) {
                            audit.record(null, "harness.raw", "harness.raw.retention",
                                    "outcome=purged session=" + sourceSessionId
                                            + " retainUntil=" + retention.retainUntil(),
                                    workspaceId.toString(), SYSTEM_ACTOR);
                            purged++;
                            progressed++;
                        } else {
                            failed++;
                        }
                    } catch (RuntimeException error) {
                        failed++;
                        logger.warn(
                                "harness raw retention failed for workspace {} session {}",
                                workspaceId, sourceSessionId, error);
                    }
                }
                if (progressed == 0) {
                    break;
                }
            }
        }
        if (purged > 0 || blocked > 0 || failed > 0) {
            logger.info("harness raw retention sweep purged={} blocked={} failed={}",
                    purged, blocked, failed);
        }
        return new SweepResult(purged, blocked, failed);
    }

    public record CleanupResult(
            String sourceSessionId,
            boolean purged,
            Instant retainedUntil) {
    }

    public record SweepResult(int purged, int blocked, int failed) {
    }
}
