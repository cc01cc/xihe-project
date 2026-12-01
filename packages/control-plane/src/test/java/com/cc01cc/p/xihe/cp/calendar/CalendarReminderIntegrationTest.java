package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.repository.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.service.CalendarService;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryWorker;
import com.cc01cc.p.xihe.cp.trigger.TriggerFanoutService;
import com.cc01cc.p.xihe.cp.trigger.TriggerScheduleOccurrenceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1705: calendar reminders use task-1712's shared occurrence table and task-1704's fixed
 * notify_human action. No calendar-local scanner, occurrence table, run or job is created.
 */
@TestPropertySource(properties = {
        "cp.scheduled.scan-initial-delay-ms=3600000",
        "cp.scheduled.scan-interval-ms=3600000",
        "cp.trigger.fanout-initial-delay-ms=3600000",
        "cp.trigger.worker-initial-delay-ms=3600000"
})
class CalendarReminderIntegrationTest extends AbstractIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private CalendarService calendars;

    @Autowired
    private CalendarReminderProjectionService reminders;

    @Autowired
    private CalendarReminderDueService due;

    @Autowired
    private CalendarReminderRepository configs;

    @Autowired
    private CalendarEventRepository calendarEvents;

    @Autowired
    private ScheduledTaskRepository scheduledTasks;

    @Autowired
    private TriggerScheduleOccurrenceRepository occurrences;

    @Autowired
    private TriggerFanoutService fanout;

    @Autowired
    private TriggerDeliveryWorker worker;

    @Autowired
    private WorkspaceFixture workspaceFixtures;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void duePublishesOneStartingSoonAndRetryDoesNotDuplicateTheNotification() {
        Fixture fixture = fixture();
        EventView event = createEvent(fixture, Instant.now().plusSeconds(3600), false);
        CalendarReminderRepository.ReminderConfig config = defaultConfig(event);
        ScheduledTask task = makeDue(config.scheduledTaskId());

        CalendarReminderDueService.FireOutcome outcome =
                due.fireDue(task, task.getNextFireAt(), Instant.now());

        assertEquals(CalendarReminderDueService.FireOutcome.Status.FIRED, outcome.status());
        assertEquals(1, occurrences.findByScheduleId(config.scheduledTaskId()).size());
        assertEquals(CalendarReminderKeys.eventKey(event.occurrenceKey(),
                        CalendarReminderKeys.DEFAULT_OFFSET_SEC),
                eventKey(outcome.eventId()));
        JsonNode payload = eventPayload(outcome.eventId());
        assertEquals(event.id().toString(), payload.path("occurrenceId").asText());
        assertEquals(event.occurrenceKey(), payload.path("occurrenceKey").asText());
        assertEquals(event.startsAt().truncatedTo(ChronoUnit.MICROS).toString(),
                payload.path("startsAt").asText());
        assertEquals(CalendarReminderKeys.DEFAULT_OFFSET_SEC,
                payload.path("offsetSec").asInt());

        deliver();
        assertEquals(1, notifications(fixture.userId()));

        retryDelivery(outcome.eventId());
        worker.runOnce();
        assertEquals(1, notifications(fixture.userId()), "retry must reuse delivery idempotency");

        CalendarReminderDueService.FireOutcome duplicate =
                due.fireDue(task, task.getNextFireAt(), Instant.now());
        assertEquals(CalendarReminderDueService.FireOutcome.Status.SKIPPED, duplicate.status());
        assertEquals(1, occurrences.findByScheduleId(config.scheduledTaskId()).size());
        assertEquals(1, eventCount(event.occurrenceKey()));
    }

    @Test
    void sameCalendarOccurrenceWithTwoOffsetsHasDistinctEventKeys() {
        Fixture fixture = fixture();
        EventView event = createEvent(fixture, Instant.now().plusSeconds(3600), false);
        reminders.arm(calendarEvents.findById(event.id()).orElseThrow(), 300);
        List<CalendarReminderRepository.ReminderConfig> rows =
                configs.findByCalendarEventId(event.id());
        assertEquals(2, rows.size());

        for (CalendarReminderRepository.ReminderConfig row : rows) {
            ScheduledTask task = makeDue(row.scheduledTaskId());
            assertEquals(CalendarReminderDueService.FireOutcome.Status.FIRED,
                    due.fireDue(task, task.getNextFireAt(), Instant.now()).status());
        }
        deliver();

        List<String> keys = jdbc.queryForList("""
                SELECT event_key FROM trigger_events
                WHERE type = 'calendar.event.starting_soon' AND workspace_id = ?
                ORDER BY event_key
                """, String.class, fixture.workspaceId());
        assertEquals(List.of(
                CalendarReminderKeys.eventKey(event.occurrenceKey(), 300),
                CalendarReminderKeys.eventKey(event.occurrenceKey(), 600)), keys);
        assertEquals(2, notifications(fixture.userId()));
    }

    @Test
    void rescheduleCancelsTheOldInstantAndOnlyTheNewInstantNotifies() {
        Fixture fixture = fixture();
        Instant originalStart = Instant.now().plusSeconds(3600);
        EventView event = createEvent(fixture, originalStart, false);
        CalendarReminderRepository.ReminderConfig config = defaultConfig(event);
        ScheduledTask oldTask = scheduledTasks.findById(config.scheduledTaskId()).orElseThrow();
        Instant oldFireAt = oldTask.getNextFireAt();
        Instant movedStart = originalStart.plusSeconds(3600);

        calendars.reschedule(fixture.userId().toString(), event.id(), event.revision(),
                movedStart, movedStart.plusSeconds(1800), "UTC");

        ScheduledTask movedTask = scheduledTasks.findById(config.scheduledTaskId()).orElseThrow();
        Instant persistedStart = calendarEvents.findById(event.id()).orElseThrow().getStartsAt();
        assertEquals(persistedStart.minusSeconds(CalendarReminderKeys.DEFAULT_OFFSET_SEC),
                movedTask.getNextFireAt());
        assertNotEquals(oldFireAt, movedTask.getNextFireAt());
        assertEquals(CalendarReminderDueService.FireOutcome.Status.SKIPPED,
                due.fireDue(oldTask, oldFireAt, Instant.now()).status());
        deliver();
        assertEquals(0, notifications(fixture.userId()));

        ScheduledTask dueTask = makeDue(config.scheduledTaskId());
        CalendarReminderDueService.FireOutcome outcome =
                due.fireDue(dueTask, dueTask.getNextFireAt(), Instant.now());
        assertEquals(CalendarReminderDueService.FireOutcome.Status.FIRED, outcome.status());
        deliver();
        assertEquals(1, notifications(fixture.userId()));
        assertEquals(CalendarReminderKeys.eventKey(event.occurrenceKey(),
                CalendarReminderKeys.DEFAULT_OFFSET_SEC), eventKey(outcome.eventId()));
    }

    @Test
    void cancelBeforeDueIsIdempotentAndProducesNoNotification() {
        Fixture fixture = fixture();
        EventView event = createEvent(fixture, Instant.now().plusSeconds(3600), false);
        CalendarReminderRepository.ReminderConfig config = defaultConfig(event);
        ScheduledTask oldTask = scheduledTasks.findById(config.scheduledTaskId()).orElseThrow();
        Instant expected = oldTask.getNextFireAt();

        calendars.cancel(fixture.userId().toString(), event.id(), event.revision());
        reminders.cancel(event.id(), "calendar_event_cancelled");

        ScheduledTask cancelled = scheduledTasks.findById(config.scheduledTaskId()).orElseThrow();
        assertEquals(ScheduledTask.STATUS_CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isEnabled());
        assertEquals(CalendarReminderDueService.FireOutcome.Status.SKIPPED,
                due.fireDue(oldTask, expected, Instant.now()).status());
        deliver();
        assertEquals(0, notifications(fixture.userId()));
        assertTrue(occurrences.findByScheduleId(config.scheduledTaskId()).isEmpty());
    }

    @Test
    void cancelAfterDueCancelsPendingDeliveryAndOpenOccurrence() {
        Fixture fixture = fixture();
        EventView event = createEvent(fixture, Instant.now().plusSeconds(3600), false);
        CalendarReminderRepository.ReminderConfig config = defaultConfig(event);
        ScheduledTask task = makeDue(config.scheduledTaskId());
        CalendarReminderDueService.FireOutcome outcome =
                due.fireDue(task, task.getNextFireAt(), Instant.now());
        assertEquals(CalendarReminderDueService.FireOutcome.Status.FIRED, outcome.status());
        fanout.fanOutOnce();

        calendars.cancel(fixture.userId().toString(), event.id(), event.revision());

        assertEquals("cancelled", jdbc.queryForObject(
                "SELECT status FROM trigger_deliveries WHERE event_id = ?",
                String.class, outcome.eventId()));
        assertEquals("cancelled", jdbc.queryForObject(
                "SELECT status FROM trigger_schedule_occurrences WHERE event_id = ?",
                String.class, outcome.eventId()));
        worker.runOnce();
        assertEquals(0, notifications(fixture.userId()));
    }

    @Test
    void preparationFlagDoesNotCreateAnAgentRunSubscription() {
        Fixture fixture = fixture();
        EventView event = createEvent(fixture, Instant.now().plusSeconds(3600), true);
        CalendarReminderRepository.ReminderConfig config = defaultConfig(event);

        String action = jdbc.queryForObject("""
                SELECT action_kind FROM trigger_subscriptions WHERE id = ?
                """, String.class, config.subscriptionId());

        assertEquals("notify_human", action);
        assertEquals("true", jdbc.queryForObject("""
                SELECT payload->>'preparationEnabled'
                FROM scheduled_tasks WHERE id = ?
                """, String.class, config.scheduledTaskId()));
    }

    private Fixture fixture() {
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                userId, "calendar-reminder-" + userId + "@test.local",
                "calendar-" + userId.toString().substring(0, 8));
        UUID workspaceId = workspaceFixtures
                .createOwnedWorkspace("calendar-reminder-" + userId, userId.toString())
                .getId();
        return new Fixture(userId, workspaceId);
    }

    private EventView createEvent(Fixture fixture, Instant startsAt,
                                  boolean preparationEnabled) {
        return calendars.createHuman(fixture.userId().toString(), fixture.workspaceId(),
                new EventInput("schedule", "Planning", "Reminder test", startsAt,
                        startsAt.plusSeconds(1800), "UTC", "busy", "async", "blocked",
                        "workspace", null, null, null, List.of(), List.of(), null,
                        preparationEnabled));
    }

    private CalendarReminderRepository.ReminderConfig defaultConfig(EventView event) {
        return configs.findByCalendarEventId(event.id()).stream()
                .filter(row -> row.offsetSec() == CalendarReminderKeys.DEFAULT_OFFSET_SEC)
                .findFirst()
                .orElseThrow();
    }

    private ScheduledTask makeDue(UUID scheduledTaskId) {
        Instant expected = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        jdbc.update("UPDATE scheduled_tasks SET next_fire_at = ? WHERE id = ?",
                java.sql.Timestamp.from(expected), scheduledTaskId);
        return scheduledTasks.findById(scheduledTaskId).orElseThrow();
    }

    private void deliver() {
        fanout.fanOutOnce();
        worker.runOnce();
    }

    private void retryDelivery(UUID eventId) {
        jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'pending', attempts = 0, next_attempt_at = NOW(), last_error = NULL,
                    dead_letter_at = NULL, lease_owner = NULL, lease_expires_at = NULL,
                    started_at = NULL, finished_at = NULL, result_ref = NULL, updated_at = NOW()
                WHERE event_id = ?
                """, eventId);
    }

    private String eventKey(UUID eventId) {
        return jdbc.queryForObject("SELECT event_key FROM trigger_events WHERE id = ?",
                String.class, eventId);
    }

    private JsonNode eventPayload(UUID eventId) {
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM trigger_events WHERE id = ?", String.class, eventId);
        try {
            return JSON.readTree(payload);
        } catch (Exception failure) {
            throw new IllegalStateException("invalid trigger payload", failure);
        }
    }

    private int notifications(UUID userId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM human_notifications WHERE recipient_user_id = ?",
                Integer.class, userId);
        return count == null ? 0 : count;
    }

    private int eventCount(String occurrenceKey) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM trigger_events
                WHERE type = 'calendar.event.starting_soon' AND event_key LIKE ?
                """, Integer.class, "%:" + occurrenceKey + ":%");
        return count == null ? 0 : count;
    }

    private record Fixture(UUID userId, UUID workspaceId) {
    }
}
