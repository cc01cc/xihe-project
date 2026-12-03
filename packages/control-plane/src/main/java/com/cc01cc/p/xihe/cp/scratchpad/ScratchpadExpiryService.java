package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

@Component
public class ScratchpadExpiryService {

    private final ScratchpadRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;

    public ScratchpadExpiryService(ScratchpadRepository repository, JdbcTemplate jdbcTemplate,
                                   AuditLogger auditLogger) {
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
                ScratchpadService.RECOVERY_DAYS, java.time.temporal.ChronoUnit.DAYS);
        long count = repository.countByExpiresAtLessThanEqual(cutoff);
        if (count == 0) {
            return;
        }
        repository.deleteByExpiresAtLessThanEqual(cutoff);
        auditLogger.recordDurableChange(null, null, "scratchpad_expired_purged",
                "scratchpad_note", "batch", "count=" + count);
    }
}
