package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ScheduledTaskNullabilityTest extends AbstractH2Test {
    @Autowired
    private ScheduledTaskRepository repository;
    @BeforeEach
    void clearScheduledTasks() {
        repository.deleteAll();
    }
    private ScheduledTask nullFireRow() {
        ScheduledTask task = new ScheduledTask();
        task.setWorkspaceId(UUID.randomUUID());
        task.setUserId(UUID.randomUUID());
        task.setTriggerKind(ScheduledTask.TRIGGER_INTERVAL);
        task.setIntervalSeconds(60);
        task.setTimezone("UTC");
        task.setTargetKind(ScheduledTask.TARGET_SESSION_WAKEUP);
        task.setTargetSessionId(UUID.randomUUID());
        task.setPrompt("event-triggered row: no scheduled instant");
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        task.setNextFireAt(null);
        return repository.saveAndFlush(task);
    }
    @Test
    void null_next_fire_at_row_exists_and_persists_as_null() {
        ScheduledTask saved = nullFireRow();
        assertNotNull(saved.getId(), "a null next_fire_at row is insertable (V171 relaxed NOT NULL)");
        assertNull(repository.findById(saved.getId()).orElseThrow().getNextFireAt(),
                "the null instant survives the round trip as NULL, not as a placeholder value");
    }
    @Test
    void claimDueByNextFireAt_affects_zero_rows_for_a_null_next_fire_at() {
        ScheduledTask saved = nullFireRow();
        int claimed = repository.claimDueByNextFireAt(saved.getId(), null);
        assertEquals(0, claimed,
                "claimDueByNextFireAt MUST affect 0 rows when next_fire_at is NULL: "
                        + "'NULL = NULL' is UNKNOWN "
                        + "in SQL, so this CAS can never match. Stage two must add its own claim "
                        + "statement instead of reusing this one.");
        assertEquals(ScheduledTask.STATUS_SCHEDULED,
                repository.findById(saved.getId()).orElseThrow().getStatus(),
                "the 0-row CAS leaves the row scheduled — the scan sees a lost race, not an error");
    }
    @Test
    void claimDueByNextFireAt_still_claims_a_non_null_next_fire_at() {
        ScheduledTask timed = nullFireRow();
        Instant fireAt = Instant.now().minus(1, ChronoUnit.MINUTES);
        timed.setNextFireAt(fireAt);
        repository.saveAndFlush(timed);
        Instant persisted = repository.findById(timed.getId()).orElseThrow().getNextFireAt();
        assertEquals(1, repository.claimDueByNextFireAt(timed.getId(), persisted),
                "a time-triggered row is still claimable — the null result above is specific to NULL");
    }
    @Test
    void null_next_fire_at_row_is_invisible_to_due_discovery_and_expiry() {
        ScheduledTask saved = nullFireRow();
        Instant roughlyNow = Instant.now().plus(1, ChronoUnit.MINUTES);
        List<ScheduledTask> due = repository.findDueEnabled(roughlyNow);
        int expired = repository.expireDueOnceTasks(roughlyNow);
        assertEquals(0, due.size(), "the due scan must not discover a null next_fire_at row");
        assertEquals(0, expired,
                "the live expiry sweep only touches delay_once rows with a non-null expires_at; "
                        + "this row is neither, and the missed-marking sweep was retired");
        assertEquals(ScheduledTask.STATUS_SCHEDULED,
                repository.findById(saved.getId()).orElseThrow().getStatus(),
                "an event row stays scheduled: 'no expected instant' is not 'overdue'");
    }
    @Test
    void quota_counting_includes_null_next_fire_at_rows() {
        ScheduledTask saved = nullFireRow();
        UUID workspaceId = saved.getWorkspaceId();
        UUID userId = saved.getUserId();
        long workspaceActive = repository.countByWorkspaceIdAndStatusIn(
                workspaceId, ScheduledTaskApiService.ACTIVE_STATUSES);
        long principalActive = repository.countByWorkspaceIdAndUserIdAndStatusIn(
                workspaceId, userId, ScheduledTaskApiService.ACTIVE_STATUSES);
        assertEquals(1, workspaceActive,
                "a null next_fire_at row still counts against the Workspace quota — a fire-time-based "
                        + "count would let a workspace exceed its cap and would be caught here");
        assertEquals(1, principalActive,
                "and it still counts against the principal quota");
    }
}
