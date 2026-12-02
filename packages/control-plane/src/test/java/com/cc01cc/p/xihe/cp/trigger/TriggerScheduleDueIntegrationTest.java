package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.scheduled.TriggerScheduleOccurrenceRepository;
import com.cc01cc.p.xihe.cp.scheduled.TriggerScheduleOccurrenceService;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * task-1712: PostgreSQL lane for the schedule occurrence projection.
 *
 * <p>The H2 lane cannot prove the unique occurrence identity, JSONB filter matching or Flyway
 * backfill. This class keeps the scanner out of the way with a one-hour initial delay and exercises
 * the occurrence service directly.</p>
 */
@TestPropertySource(properties = {
        "cp.scheduled.scan-initial-delay-ms=3600000",
        "cp.scheduled.scan-interval-ms=3600000"
})
class TriggerScheduleDueIntegrationTest extends AbstractIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private ScheduledTaskRepository scheduledTasks;

    @Autowired
    private TriggerScheduleOccurrenceRepository occurrences;

    @Autowired
    private TriggerScheduleOccurrenceService occurrenceService;

    @Autowired
    private WakeScheduleProjectionService wakeProjections;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void dueWritesOneOccurrenceAndOneScheduleDueFactThenCompletesTheOneShot() {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_DELAY_ONCE,
                ScheduledTask.TARGET_SESSION_WAKEUP, Instant.now().minusSeconds(5), "brief", null);
        ScheduledTask persisted = scheduledTasks.findById(taskId).orElseThrow();

        TriggerScheduleOccurrenceService.FireOutcome outcome = occurrenceService.fireDue(
                persisted, persisted.getNextFireAt(), Instant.now());

        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.FIRED, outcome.status());
        assertEquals(1, occurrences.findByScheduleId(taskId).size());
        String eventKey = jdbc.queryForObject(
                "SELECT event_key FROM trigger_events WHERE id = ?", String.class, outcome.eventId());
        assertEquals("schedule.due:" + taskId + ":" + outcome.occurrenceKey(), eventKey);
        JsonNode eventPayload = read(jdbc.queryForObject(
                "SELECT payload::text FROM trigger_events WHERE id = ?", String.class, outcome.eventId()));
        assertEquals("schedule:" + taskId, eventPayload.path("refs").get(0).asText());
        assertEquals(persisted.getNextFireAt().toString(),
                eventPayload.path("scheduledFor").asText());
        TriggerScheduleOccurrenceRepository.Occurrence occurrence =
                occurrences.find(taskId, outcome.occurrenceKey()).orElseThrow();
        assertEquals(TriggerScheduleOccurrenceRepository.STATUS_PUBLISHED, occurrence.status());
        assertEquals(persisted.getNextFireAt(), occurrence.scheduledFor());
        assertEquals(TriggerScheduleOccurrenceRepository.occurrenceKey(
                taskId, persisted.getNextFireAt()), outcome.occurrenceKey());
        assertEquals(outcome.eventId(), occurrence.eventId());
        ScheduledTask completed = scheduledTasks.findById(taskId).orElseThrow();
        assertEquals(ScheduledTask.STATUS_COMPLETED, completed.getStatus());
        assertFalse(completed.isEnabled());
    }

    @Test
    void sameInstantIsClaimedOnlyOnce() {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_DELAY_ONCE,
                ScheduledTask.TARGET_SESSION_WAKEUP, Instant.now().minusSeconds(5), "once", null);
        ScheduledTask persisted = scheduledTasks.findById(taskId).orElseThrow();
        Instant expected = persisted.getNextFireAt();

        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.FIRED,
                occurrenceService.fireDue(persisted, expected, Instant.now()).status());
        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.SKIPPED,
                occurrenceService.fireDue(persisted, expected, Instant.now()).status());

        assertEquals(1, occurrences.findByScheduleId(taskId).size());
        assertEquals(1, eventCount(taskId));
    }

    @Test
    void concurrentClaimsStillProduceOneOccurrence() throws Exception {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_CRON,
                ScheduledTask.TARGET_JOB_DISPATCH, Instant.now().minusSeconds(5), null,
                commandPayload());
        ScheduledTask persisted = scheduledTasks.findById(taskId).orElseThrow();
        Instant expected = persisted.getNextFireAt();

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<TriggerScheduleOccurrenceService.FireOutcome> first = pool.submit(() -> {
                start.await();
                return occurrenceService.fireDue(persisted, expected, Instant.now());
            });
            Future<TriggerScheduleOccurrenceService.FireOutcome> second = pool.submit(() -> {
                start.await();
                return occurrenceService.fireDue(persisted, expected, Instant.now());
            });
            start.countDown();
            List<TriggerScheduleOccurrenceService.FireOutcome> outcomes =
                    List.of(first.get(), second.get());
            long fired = outcomes.stream()
                    .filter(outcome -> outcome.status()
                            == TriggerScheduleOccurrenceService.FireOutcome.Status.FIRED)
                    .count();
            assertEquals(1L, fired, "exactly one claim may own the occurrence: " + outcomes);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, occurrences.findByScheduleId(taskId).size());
        assertEquals(1, eventCount(taskId));
    }

    @Test
    void rescheduleAndCancelLeaveTheOldInstantWithoutAnOccurrence() {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_CRON,
                ScheduledTask.TARGET_JOB_DISPATCH, Instant.now().plusSeconds(60), null,
                commandPayload());
        ScheduledTask persisted = scheduledTasks.findById(taskId).orElseThrow();
        Instant oldInstant = persisted.getNextFireAt();
        persisted.setNextFireAt(oldInstant.plusSeconds(300));
        scheduledTasks.saveAndFlush(persisted);

        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.SKIPPED,
                occurrenceService.fireDue(persisted, oldInstant, Instant.now()).status());
        assertTrue(occurrences.findByScheduleId(taskId).isEmpty());

        UUID cancelledId = saveTask(fixture, ScheduledTask.TRIGGER_DELAY_ONCE,
                ScheduledTask.TARGET_SESSION_WAKEUP, Instant.now().plusSeconds(60), "cancelled", null);
        ScheduledTask cancelled = scheduledTasks.findById(cancelledId).orElseThrow();
        cancelled.setStatus(ScheduledTask.STATUS_CANCELLED);
        cancelled.setEnabled(false);
        scheduledTasks.saveAndFlush(cancelled);
        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.SKIPPED,
                occurrenceService.fireDue(cancelled, cancelled.getNextFireAt(), Instant.now()).status());
        assertTrue(occurrences.findByScheduleId(cancelledId).isEmpty());
    }

    @Test
    void rerunPublishesANewOccurrenceKey() {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_DELAY_ONCE,
                ScheduledTask.TARGET_SESSION_WAKEUP, Instant.now().minusSeconds(60), "retry", null);
        ScheduledTask task = scheduledTasks.findById(taskId).orElseThrow();
        task.setStatus(ScheduledTask.STATUS_MISSED);
        task.setEnabled(false);
        scheduledTasks.saveAndFlush(task);
        Instant oldInstant = task.getNextFireAt();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        TriggerScheduleOccurrenceService.FireOutcome outcome = transaction.execute(status -> {
            assertEquals(1, scheduledTasks.claimForRerun(task.getId(),
                    List.of(ScheduledTask.STATUS_MISSED, ScheduledTask.STATUS_EXPIRED)));
            ScheduledTask firing = scheduledTasks.findById(task.getId()).orElseThrow();
            return occurrenceService.dispatchRerun(firing, "sched:test:" + task.getId());
        });

        assertNotNull(outcome);
        assertEquals(TriggerScheduleOccurrenceService.FireOutcome.Status.FIRED, outcome.status());
        assertNotEquals(TriggerScheduleOccurrenceRepository.occurrenceKey(taskId, oldInstant),
                outcome.occurrenceKey(), "rerun must not reuse the original occurrence identity");
        assertTrue(occurrences.find(taskId, outcome.occurrenceKey()).orElseThrow()
                .scheduledFor().isAfter(oldInstant), "rerun is a new instant, not the old due time");
        assertEquals(1, occurrences.findByScheduleId(taskId).size());
        assertEquals(1, eventCount(taskId));
    }

    @Test
    void reenabledWakeProjectionBecomesScannableAgain() {
        Fixture fixture = fixture();
        SessionParticipant participant = new SessionParticipant(
                fixture.sessionId(), SessionParticipant.KIND_HUMAN, fixture.userId(),
                SessionParticipant.ROLE_MEMBER, 20, SessionParticipant.WAKE_SCHEDULE,
                SessionParticipant.RESPOND_WHEN_MENTIONED);
        ObjectNode wakeConfig = JSON.createObjectNode();
        wakeConfig.put("intervalSeconds", 120);
        participant.setWakeConfig(wakeConfig);
        Session session = new Session(fixture.workspaceId().toString(),
                fixture.userId().toString(), "task-1712-wake");
        session.setId(fixture.sessionId());

        wakeProjections.syncParticipant(participant, session);
        ScheduledTask created = wakeProjection(participant);
        assertEquals(ScheduledTask.STATUS_SCHEDULED, created.getStatus());
        assertTrue(created.isEnabled());

        wakeProjections.cancelProjection(participant);
        ScheduledTask cancelled = wakeProjection(participant);
        assertEquals(ScheduledTask.STATUS_CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isEnabled());

        participant.setDisabledAt(null);
        wakeProjections.syncParticipant(participant, session);
        ScheduledTask restored = wakeProjection(participant);
        assertEquals(ScheduledTask.STATUS_SCHEDULED, restored.getStatus());
        assertTrue(restored.isEnabled());
        assertNull(restored.getCancelReason());
        assertTrue(restored.getNextFireAt().isAfter(Instant.now()));
    }

    @Test
    void eventFailureRollsBackClaimOccurrenceAndAdvance() {
        Fixture fixture = fixture();
        UUID taskId = saveTask(fixture, ScheduledTask.TRIGGER_DELAY_ONCE,
                ScheduledTask.TARGET_SESSION_WAKEUP, Instant.now().minusSeconds(5), "rollback", null);
        ScheduledTask persisted = scheduledTasks.findById(taskId).orElseThrow();
        Instant expected = persisted.getNextFireAt();
        TriggerEventPublisher failing = Mockito.mock(TriggerEventPublisher.class);
        when(failing.publish(any(TriggerRecords.EventDraft.class)))
                .thenThrow(new IllegalStateException("event write failed"));
        TriggerScheduleOccurrenceService manual = new TriggerScheduleOccurrenceService(
                scheduledTasks, occurrences, failing, JSON);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status ->
                manual.fireDue(persisted, expected, Instant.now())));

        ScheduledTask unchanged = scheduledTasks.findById(taskId).orElseThrow();
        assertEquals(ScheduledTask.STATUS_SCHEDULED, unchanged.getStatus());
        assertTrue(unchanged.isEnabled());
        assertEquals(expected, unchanged.getNextFireAt());
        assertTrue(occurrences.findByScheduleId(taskId).isEmpty());
        assertEquals(0, eventCount(taskId));
    }

    @Test
    void migrationTurnsTheThreeLegacyTargetsIntoScheduleDueSubscriptions() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("trigger1712migration");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("228"))
                .load()
                .migrate();

        JdbcTemplate source = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
        MigrationFixture fixture = migrationFixture(source);
        source.update("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind,"
                        + " timezone, target_kind, target_session_id, prompt, status, next_fire_at,"
                        + " expires_at) VALUES (?, ?, ?, 'delay_once', 'UTC', 'session_wakeup', ?,"
                        + " 'brief', 'scheduled', NOW() + INTERVAL '1 hour', NOW() + INTERVAL '2 hours')",
                fixture.sessionTaskId(), fixture.workspaceId(), fixture.userId(),
                fixture.sessionId());
        source.update("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind,"
                        + " cron_expr, timezone, target_kind, payload, status, next_fire_at)"
                        + " VALUES (?, ?, ?, 'cron', '*/5 * * * *', 'UTC', 'job_dispatch',"
                        + " ?::jsonb, 'scheduled', NOW() + INTERVAL '1 hour')",
                fixture.jobTaskId(), fixture.workspaceId(), fixture.userId(),
                "{\"command\":\"echo\",\"args\":[\"hello\"],\"cwd\":\"/tmp\","
                        + "\"timeoutSecs\":42}");
        source.update("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind,"
                        + " interval_seconds, timezone, target_kind, target_session_id, payload,"
                        + " status, next_fire_at)"
                        + " VALUES (?, ?, ?, 'interval', 120, 'UTC', 'participant_wake', ?,"
                        + " ?::jsonb, 'scheduled', NOW() + INTERVAL '1 hour')",
                fixture.participantTaskId(), fixture.workspaceId(), fixture.userId(),
                fixture.sessionId(),
                "{\"participantId\":\"" + dashboardParticipantId() + "\"}");

        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        List<String[]> subscriptions = source.query(
                "SELECT action_kind, action_spec::text, filter_json::text"
                        + " FROM trigger_subscriptions ORDER BY action_kind",
                (rs, rowNum) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
        assertEquals(3, subscriptions.size());
        assertEquals("start_agent_run", subscriptions.get(0)[0]);
        assertEquals("start_workspace_job", subscriptions.get(1)[0]);
        assertEquals("wake_agent", subscriptions.get(2)[0]);
        assertSpec(subscriptions.get(0)[1], "sessionId", fixture.sessionId().toString());
        assertSpec(subscriptions.get(0)[1], "prompt", "brief");
        assertSpec(subscriptions.get(2)[1], "participantId", dashboardParticipantId().toString());
        TriggerActionSpec.StartAgentRun runSpec = TriggerActionSpec.startAgentRun(
                (ObjectNode) read(subscriptions.get(0)[1]));
        assertEquals(fixture.sessionId(), runSpec.sessionId());
        assertEquals("brief", runSpec.prompt());
        TriggerActionSpec.StartWorkspaceJob jobAction = TriggerActionSpec.startWorkspaceJob(
                (ObjectNode) read(subscriptions.get(1)[1]));
        assertEquals("echo", jobAction.command());
        assertEquals(List.of("hello"), jobAction.args());
        assertEquals("/tmp", jobAction.cwd());
        assertEquals(Long.valueOf(42L), jobAction.timeoutSecs());
        assertEquals("workspace", jobAction.scope());
        assertEquals(dashboardParticipantId(), TriggerActionSpec.wakeAgent(
                (ObjectNode) read(subscriptions.get(2)[1])).participantId());
        JsonNode jobSpec = read(subscriptions.get(1)[1]);
        assertEquals("echo", jobSpec.path("command").asText());
        assertEquals("hello", jobSpec.path("args").get(0).asText());
        assertEquals("/tmp", jobSpec.path("cwd").asText());
        assertEquals("workspace", jobSpec.path("scope").asText());
        assertEquals(42, jobSpec.path("timeoutSecs").asInt());
        assertScheduleRef(subscriptions.get(0)[2], "schedule:" + fixture.sessionTaskId());
        assertScheduleRef(subscriptions.get(1)[2], "schedule:" + fixture.jobTaskId());
        assertScheduleRef(subscriptions.get(2)[2], "schedule:" + fixture.participantTaskId());
    }

    private Fixture fixture() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, name, username)"
                        + " VALUES (?, ?, 'x', ?, ?)",
                userId, "task1712-" + userId + "@test.local", "task1712",
                "task1712-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "task1712-" + workspaceId);
        jdbc.update("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                        + " VALUES (?, ?, ?, 'task-1712', '{}'::jsonb)",
                sessionId, workspaceId, userId);
        return new Fixture(userId, workspaceId, sessionId);
    }

    private UUID saveTask(Fixture fixture, String triggerKind, String targetKind,
                          Instant nextFireAt, String prompt, ObjectNode payload) {
        UUID taskId = UUID.randomUUID();
        String cron = ScheduledTask.TRIGGER_CRON.equals(triggerKind) ? "*/5 * * * *" : null;
        Integer interval = ScheduledTask.TRIGGER_INTERVAL.equals(triggerKind) ? 120 : null;
        Instant expires = ScheduledTask.TRIGGER_DELAY_ONCE.equals(triggerKind)
                ? nextFireAt.plus(1, ChronoUnit.HOURS) : null;
        UUID targetSession = ScheduledTask.TARGET_SESSION_WAKEUP.equals(targetKind)
                ? fixture.sessionId() : null;
        jdbc.update("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind,"
                        + " cron_expr, interval_seconds, timezone, target_kind, target_session_id,"
                        + " prompt, payload, status, next_fire_at, expires_at, enabled)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'UTC', ?, ?, ?, ?::jsonb, 'scheduled', ?, ?, TRUE)",
                taskId, fixture.workspaceId(), fixture.userId(), triggerKind, cron, interval,
                targetKind, targetSession, prompt, payload == null ? null : payload.toString(),
                java.sql.Timestamp.from(nextFireAt),
                expires == null ? null : java.sql.Timestamp.from(expires));
        return taskId;
    }

    private int eventCount(UUID scheduleId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_events WHERE event_key LIKE ?",
                Integer.class, "schedule.due:" + scheduleId + ":%");
        return count == null ? 0 : count;
    }

    private ScheduledTask wakeProjection(SessionParticipant participant) {
        return scheduledTasks.findByTargetKindAndOrigin(
                        ScheduledTask.TARGET_PARTICIPANT_WAKE, ScheduledTask.ORIGIN_SYSTEM).stream()
                .filter(row -> row.getPayload() != null
                        && participant.getId().toString().equals(
                                row.getPayload().path("participantId").asText()))
                .findFirst()
                .orElseThrow();
    }

    private static ObjectNode commandPayload() {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("command", "echo");
        payload.putArray("args").add("hello");
        return payload;
    }

    private static void assertSpec(String json, String field, String expected) {
        assertEquals(expected, read(json).path(field).asText());
    }

    private static void assertScheduleRef(String json, String expectedRef) {
        JsonNode filter = read(json);
        assertEquals(List.of(expectedRef),
                StreamSupport.stream(filter.path("refs").spliterator(), false)
                        .map(JsonNode::asText).toList());
        assertFalse(filter.has("scheduleIds"), "task-1712 must reuse refs, not add scheduleIds");
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception failure) {
            throw new IllegalStateException("invalid JSON in migration test", failure);
        }
    }

    private static UUID dashboardParticipantId() {
        return UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    }

    private static MigrationFixture migrationFixture(JdbcTemplate source) {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        source.update("INSERT INTO users (id, email, password_hash, name, username)"
                        + " VALUES (?, ?, 'x', ?, ?)",
                userId, "task1712-migration-" + userId + "@test.local", "task1712",
                "task1712-m-" + userId.toString().substring(0, 8));
        source.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "task1712-migration-" + workspaceId);
        source.update("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                        + " VALUES (?, ?, ?, 'task-1712-migration', '{}'::jsonb)",
                sessionId, workspaceId, userId);
        return new MigrationFixture(userId, workspaceId, sessionId, UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
    }

    private record Fixture(UUID userId, UUID workspaceId, UUID sessionId) {
    }

    private record MigrationFixture(UUID userId, UUID workspaceId, UUID sessionId,
                                    UUID sessionTaskId, UUID jobTaskId, UUID participantTaskId) {
    }
}
