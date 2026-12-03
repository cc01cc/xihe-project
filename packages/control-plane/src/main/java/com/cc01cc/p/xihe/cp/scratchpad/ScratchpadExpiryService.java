package com.cc01cc.p.xihe.cp.scratchpad;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

@Component
public class ScratchpadExpiryService {

    private final ScratchpadRepository repository;
    private final JdbcTemplate jdbcTemplate;

    public ScratchpadExpiryService(ScratchpadRepository repository, JdbcTemplate jdbcTemplate) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Scheduled(cron = "0 17 * * * *")
    @Transactional
    public void purgeExpired() {
        // V237 FORCE RLS: scratchpad_notes itself cannot enumerate unbound workspaces.
        // Bind each workspace on the authority table first, then delete its expired notes.
        for (var workspaceId : jdbcTemplate.queryForList(
                "SELECT id FROM workspaces WHERE deleted_at IS NULL", String.class)) {
            jdbcTemplate.queryForObject(
                    "SELECT set_config('app.workspace_id', ?, true)",
                    String.class,
                    workspaceId);
            repository.deleteByExpiresAtLessThanEqual(Instant.now());
        }
    }
}
