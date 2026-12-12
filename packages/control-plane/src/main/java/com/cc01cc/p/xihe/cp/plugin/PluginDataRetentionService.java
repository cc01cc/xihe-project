package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvRepository;
import com.cc01cc.p.xihe.cp.plugin.records.PluginRecordsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * The grace-period reclamation job for the plugin data planes.
 *
 * <p>Uninstall deletes the binding row physically (no {@code removed} tombstone) while the data planes
 * must survive a grace period, so neither {@code ON DELETE CASCADE} (destroys user data on uninstall)
 * nor {@code RESTRICT} (blocks the uninstall) can tie them to {@code plugin_bindings}.
 * {@code binding_id} stays a plain column and the grace semantics live on <b>orphan rows outliving
 * their binding</b>; this job is the only place that rule is executable.</p>
 *
 * <p>The two planes differ on purpose: {@code plugin_kv} has an {@code orphaned_at} column whose writer
 * is not wired yet, so its predicate falls back to {@code COALESCE(orphaned_at, updated_at)};
 * {@code plugin_records} has no such column and reads {@code updated_at} only. The clock is therefore
 * "last written at", not "binding deleted at", until a writer stamps the column.</p>
 *
 * <p>No {@code CASCADE}, no unbounded {@code DELETE}, no index-record reclamation (index declarations
 * are permanent). Work is bounded twice: {@code batch-size} rows per statement, {@code max-batches}
 * statements per table per run.</p>
 *
 * <p>The bean is conditional on {@code cp.plugin.enabled} because the tables only exist where Flyway
 * ran; {@link #purgeBefore(Instant)} takes the cutoff as an argument so tests prove the grace
 * arithmetic and the SQL without sleeping.</p>
 */
@Service
@ConditionalOnProperty(name = "cp.plugin.enabled", havingValue = "true")
public class PluginDataRetentionService {

    private static final Logger log = LoggerFactory.getLogger(PluginDataRetentionService.class);

    /** The grace period is seven days, spelled in the unit this class computes with. */
    static final long DEFAULT_GRACE_HOURS = 7L * 24L;

    static final int DEFAULT_BATCH_SIZE = 500;
    static final int DEFAULT_MAX_BATCHES = 20;

    /** The durable audit action of this job. */
    static final String ACTION_PURGE = "plugin.purge";

    private final PluginKvRepository kvRepository;
    private final PluginRecordsRepository recordsRepository;
    private final AuditLogger auditLogger;
    private final long graceHours;
    private final int batchSize;
    private final int maxBatches;

    public PluginDataRetentionService(PluginKvRepository kvRepository,
            PluginRecordsRepository recordsRepository, AuditLogger auditLogger,
            @Value("${cp.plugin.retention.grace-hours:168}") long graceHours,
            @Value("${cp.plugin.retention.batch-size:500}") int batchSize,
            @Value("${cp.plugin.retention.max-batches:20}") int maxBatches) {
        // Fail-fast instead of clamping: a negative grace would delete rows younger than the grace
        // period (the opposite of the permanent-record rule) and a zero batch would make a run a no-op forever.
        if (graceHours < 0) {
            throw new IllegalArgumentException(
                    "cp.plugin.retention.grace-hours must be >= 0, got " + graceHours);
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException(
                    "cp.plugin.retention.batch-size must be >= 1, got " + batchSize);
        }
        if (maxBatches < 1) {
            throw new IllegalArgumentException(
                    "cp.plugin.retention.max-batches must be >= 1, got " + maxBatches);
        }
        this.kvRepository = kvRepository;
        this.recordsRepository = recordsRepository;
        this.auditLogger = auditLogger;
        this.graceHours = graceHours;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
    }

    /**
     * Hourly entry point: computes the cutoff from the configured grace period and delegates.
     *
     * <p>The audit entry is written by {@link #purgeBefore(Instant)} rather than here, so that every
     * deletion — including one driven through the seam — is accounted for. A row for every empty
     * hourly run would add twenty-four "nothing happened" lines a day and bury the runs that mattered,
     * so the empty case stays silent.
     */
    @Scheduled(fixedRateString = "${cp.plugin.retention.interval-ms:3600000}")
    public void scheduledPurge() {
        purgeBefore(Instant.now().minus(graceHours, ChronoUnit.HOURS));
    }

    /**
     * Reaps orphaned rows older than {@code cutoff} from both data planes, in bounded batches, and
     * audits the run when it removed something.
     *
     * @return what this call deleted; {@code capped} means at least one table still had a full batch
     *         when the per-run budget ran out
     */
    public PurgeReport purgeBefore(Instant cutoff) {
        Drain kv = drain(kvRepository::deleteOrphanedBefore, cutoff);
        Drain records = drain(recordsRepository::deleteOrphanedBefore, cutoff);
        PurgeReport report = new PurgeReport(kv.rows(), records.rows(),
                kv.batches() + records.batches(), kv.capped() || records.capped());
        if (report.totalRows() == 0) {
            log.debug("plugin data purge found nothing older than {}", cutoff);
            return report;
        }
        if (report.capped()) {
            log.warn("plugin data purge hit the batch budget ({} batches per table);"
                    + " remaining orphans wait for the next run", maxBatches);
        }
        log.info("plugin data purge removed kv={} records={} batches={} cutoff={}",
                report.kvRows(), report.recordsRows(), report.batches(), cutoff);
        auditLogger.recordInstanceDurableChange(null, ACTION_PURGE, "plugin_binding", null,
                "kv=" + report.kvRows() + " records=" + report.recordsRows()
                        + " graceHours=" + graceHours + " cutoff=" + cutoff);
        return report;
    }

    private Drain drain(Batch batch, Instant cutoff) {
        int rows = 0;
        int batches = 0;
        while (batches < maxBatches) {
            int deleted = batch.delete(cutoff, batchSize);
            rows += deleted;
            batches++;
            if (deleted < batchSize) {
                // A short batch means the table is drained as of this cutoff; no second count query.
                return new Drain(rows, batches, false);
            }
        }
        return new Drain(rows, batches, true);
    }

    /** What one {@link #purgeBefore(Instant)} run removed. */
    public record PurgeReport(int kvRows, int recordsRows, int batches, boolean capped) {

        public int totalRows() {
            return kvRows + recordsRows;
        }
    }

    /** One table's batch statement, so both data planes go through the same budget loop. */
    @FunctionalInterface
    private interface Batch {

        int delete(Instant cutoff, int limit);
    }

    private record Drain(int rows, int batches, boolean capped) {
    }
}
