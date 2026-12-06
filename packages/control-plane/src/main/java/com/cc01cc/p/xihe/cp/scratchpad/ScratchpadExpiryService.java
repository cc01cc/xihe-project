package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.repository.ScratchpadNotebookRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * D-2006 §8: an expired notebook stops being readable immediately; its row is purged only after
 * the recovery window. The sweep runs under the maintenance bypass so it can reach every owner.
 */
@Component
public class ScratchpadExpiryService {

    private final ScratchpadNotebookRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;

    public ScratchpadExpiryService(ScratchpadNotebookRepository repository,
                                   JdbcTemplate jdbcTemplate, AuditLogger auditLogger) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
    }

    @Scheduled(cron = "0 17 * * * *")
    @Transactional
    public void purgeExpired() {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.scratchpad_maintenance', 'on', true)");
        Instant cutoff = Instant.now().minus(
                ScratchpadService.RECOVERY_DAYS, ChronoUnit.DAYS);
        long count = repository.countByExpiresAtLessThanEqual(cutoff);
        if (count == 0) {
            return;
        }
        repository.deleteByExpiresAtLessThanEqual(cutoff);
        auditLogger.recordDurableChange(null, null, "scratchpad_expired_purged",
                ScratchpadService.RESOURCE_TYPE, "batch", "count=" + count);
    }
}
