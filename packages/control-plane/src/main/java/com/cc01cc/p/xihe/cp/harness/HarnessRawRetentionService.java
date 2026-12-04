package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.springframework.stereotype.Service;

import java.time.Instant;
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

    private final HarnessRawSnapshotStore rawSnapshots;
    private final HarnessDomainStore domains;
    private final AuditLogger audit;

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
        boolean purged = rawSnapshots.purge(workspaceId, sourceSessionId);
        audit.record(null, "harness.raw", "harness.raw.purged",
                "outcome=" + (purged ? "purged" : "missing")
                        + " session=" + sourceSessionId,
                workspaceId.toString(), actor);
        return new CleanupResult(sourceSessionId, purged, retention.retainUntil());
    }

    public record CleanupResult(
            String sourceSessionId,
            boolean purged,
            Instant retainedUntil) {
    }
}
