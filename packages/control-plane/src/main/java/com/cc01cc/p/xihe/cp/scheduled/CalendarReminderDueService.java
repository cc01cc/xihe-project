package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Calendar-specific due publication. It consumes task-1712's shared occurrence table and writes the
 * one frozen {@code calendar.event.starting_soon} fact for a reminder projection.
 */
@Service
public class CalendarReminderDueService {

    private static final Logger logger =
            LoggerFactory.getLogger(CalendarReminderDueService.class);
    private static final List<String> CLAIMED_STATUSES = List.of(
            ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING);

    private final ScheduledTaskRepository scheduledTasks;
    private final CalendarReminderRepository reminders;
    private final CalendarReminderOccurrenceLookup calendarOccurrences;
    private final TriggerScheduleOccurrenceRepository occurrences;
    private final TriggerEventPublisher events;
    private final ObjectMapper objectMapper;

    public CalendarReminderDueService(
            ScheduledTaskRepository scheduledTasks,
            CalendarReminderRepository reminders,
            CalendarReminderOccurrenceLookup calendarOccurrences,
            TriggerScheduleOccurrenceRepository occurrences,
            TriggerEventPublisher events,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.reminders = reminders;
        this.calendarOccurrences = calendarOccurrences;
        this.occurrences = occurrences;
        this.events = events;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public FireOutcome fireDue(ScheduledTask task, Instant expectedNextFire, Instant now) {
        int claimed = scheduledTasks.claimDueByNextFireAt(task.getId(), expectedNextFire);
        if (claimed == 0) {
            return FireOutcome.skipped();
        }
        CalendarReminderRepository.ReminderConfig config =
                reminders.findByScheduledTaskId(task.getId()).orElse(null);
        CalendarReminderOccurrence occurrence = config == null ? null
                : calendarOccurrences.find(config.calendarEventId()).orElse(null);
        if (config == null || occurrence == null || !stillCurrent(occurrence, config, task)) {
            scheduledTasks.cancelDue(task.getId(), CLAIMED_STATUSES, expectedNextFire,
                    "calendar_reminder_stale");
            return FireOutcome.skipped();
        }

        Instant scheduledFor = expectedNextFire.truncatedTo(ChronoUnit.MICROS);
        String projectionKey =
                CalendarReminderKeys.projectionOccurrenceKey(config.id(), scheduledFor);
        UUID occurrenceId = occurrences.insertClaimed(task.getId(), projectionKey, scheduledFor,
                now);
        UUID eventId = events.publish(startingSoon(occurrence, config, now));
        if (occurrences.markPublished(occurrenceId, eventId) != 1) {
            throw new IllegalStateException(
                    "calendar reminder occurrence could not be published: " + occurrenceId);
        }
        int completed = scheduledTasks.completeDue(task.getId(), CLAIMED_STATUSES,
                expectedNextFire);
        if (completed != 1) {
            throw new IllegalStateException(
                    "calendar reminder time source CAS lost: " + task.getId());
        }
        logger.info("[CALENDAR] starting_soon published eventId={} occurrenceId={} "
                        + "occurrenceKey={} offsetSec={}", occurrence.id(), eventId,
                occurrence.occurrenceKey(), config.offsetSec());
        return FireOutcome.fired(eventId, occurrenceId, projectionKey);
    }

    private boolean stillCurrent(CalendarReminderOccurrence occurrence,
                                 CalendarReminderRepository.ReminderConfig config,
                                 ScheduledTask task) {
        JsonNode payload = task.getPayload();
        if (payload == null || !payload.isObject()) {
            return false;
        }
        String payloadStartsAt = payload.path("startsAt").asText("");
        Instant startsAt = occurrence.startsAt().truncatedTo(ChronoUnit.MICROS);
        return occurrence.workspaceId() != null
                && CalendarReminderOccurrence.VIEW_SCHEDULE.equals(occurrence.viewKind())
                && CalendarReminderOccurrence.STATUS_ACCEPTED.equals(occurrence.status())
                && occurrence.startsAt().isAfter(Instant.now())
                && startsAt.toString().equals(payloadStartsAt)
                && occurrence.occurrenceKey().equals(config.occurrenceKey());
    }

    private TriggerRecords.EventDraft startingSoon(
            CalendarReminderOccurrence occurrence,
            CalendarReminderRepository.ReminderConfig config,
            Instant now) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("occurrenceId", occurrence.id().toString());
        payload.put("occurrenceKey", occurrence.occurrenceKey());
        payload.put("startsAt", occurrence.startsAt().toString());
        payload.put("offsetSec", config.offsetSec());
        payload.put("calendarEventId", occurrence.id().toString());
        payload.put("reminderId", config.id().toString());
        payload.put("preparationEnabled", occurrence.preparationEnabled());
        ArrayNode participantIds = payload.putArray("participantIds");
        occurrence.humanParticipantIds().forEach(participantIds::add);
        ArrayNode refs = payload.putArray("refs");
        refs.add(CalendarReminderKeys.calendarRef(occurrence.id()));
        refs.add(CalendarReminderKeys.projectionRef(config.id()));
        refs.add("calendar-occurrence:" + occurrence.occurrenceKey());

        String eventKey = CalendarReminderKeys.eventKey(
                occurrence.occurrenceKey(), config.offsetSec());
        return new TriggerRecords.EventDraft(
                eventKey,
                TriggerTypes.EventType.CALENDAR_STARTING_SOON,
                occurrence.workspaceId(),
                TriggerTypes.SourceKind.CALENDAR,
                occurrence.id().toString(),
                TriggerTypes.ActorKind.SYSTEM,
                "calendar-reminder-scanner",
                "calendar_event",
                occurrence.id().toString(),
                null,
                TriggerTypes.Visibility.PARTICIPANTS,
                now,
                payload,
                CalendarReminderKeys.projectionRef(config.id()),
                null,
                null,
                0);
    }

    public record FireOutcome(Status status, UUID eventId, UUID occurrenceId,
                              String projectionOccurrenceKey) {

        public enum Status {
            FIRED,
            SKIPPED
        }

        public static FireOutcome fired(UUID eventId, UUID occurrenceId,
                                        String projectionOccurrenceKey) {
            return new FireOutcome(Status.FIRED, eventId, occurrenceId,
                    projectionOccurrenceKey);
        }

        public static FireOutcome skipped() {
            return new FireOutcome(Status.SKIPPED, null, null, null);
        }
    }
}
