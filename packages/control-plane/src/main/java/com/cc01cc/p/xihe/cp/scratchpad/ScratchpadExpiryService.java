package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadNotebookRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * task-2205: TTL expiry is recoverable soft delete. The sweep archives expired notebooks and
 * never removes their body; a human can restore one and the normal editor continues to work.
 */
@Component
public class ScratchpadExpiryService {

    private final ScratchpadNotebookRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;

    public ScratchpadExpiryService(ScratchpadNotebookRepository repository,
                                   JdbcTemplate jdbcTemplate,
                                   AuditLogger auditLogger) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
    }

    @Scheduled(cron = "0 17 * * * *")
    @Transactional
    public void archiveExpired() {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.scratchpad_maintenance', 'on', true)");
        Instant now = Instant.now();
        List<ScratchpadNotebook> expired =
                repository.findByArchivedAtIsNullAndExpiresAtLessThanEqual(now);
        if (expired.isEmpty()) {
            return;
        }
        expired.forEach(notebook -> notebook.setArchivedAt(now));
        repository.saveAll(expired);
        auditLogger.recordDurableChange(null, null, "scratchpad_expired_archived",
                ScratchpadService.RESOURCE_TYPE, "batch", "count=" + expired.size());
    }
}
