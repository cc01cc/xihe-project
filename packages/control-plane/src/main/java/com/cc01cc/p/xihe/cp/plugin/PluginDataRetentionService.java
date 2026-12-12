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

@Service
@ConditionalOnProperty(name = "cp.plugin.enabled", havingValue = "true")
public class PluginDataRetentionService {
    private static final Logger log = LoggerFactory.getLogger(PluginDataRetentionService.class);
    static final long DEFAULT_GRACE_HOURS = 7L * 24L;
    static final int DEFAULT_BATCH_SIZE = 500;
    static final int DEFAULT_MAX_BATCHES = 20;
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
    @Scheduled(fixedRateString = "${cp.plugin.retention.interval-ms:3600000}")
    public void scheduledPurge() {
        purgeBefore(Instant.now().minus(graceHours, ChronoUnit.HOURS));
    }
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
                return new Drain(rows, batches, false);
            }
        }
        return new Drain(rows, batches, true);
    }
    public record PurgeReport(int kvRows, int recordsRows, int batches, boolean capped) {
        public int totalRows() {
            return kvRows + recordsRows;
        }
    }
    @FunctionalInterface
    private interface Batch {
        int delete(Instant cutoff, int limit);
    }
    private record Drain(int rows, int batches, boolean capped) {
    }
}
