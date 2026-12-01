package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.entity.CalendarEvent;
import com.cc01cc.p.xihe.cp.repository.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.trigger.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.trigger.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerScheduleOccurrenceRepository;
import com.cc01cc.p.xihe.cp.trigger.TriggerTypes;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
    private final CalendarEventRepository calendarEvents;
    private final TriggerScheduleOccurrenceRepository occurrences;
    private final TriggerEventPublisher events;
    private final ObjectMapper objectMapper;

    public CalendarReminderDueService(
            ScheduledTaskRepository scheduledTasks,
            CalendarReminderRepository reminders,
            CalendarEventRepository calendarEvents,
            TriggerScheduleOccurrenceRepository occurrences,
            TriggerEventPublisher events,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.reminders = reminders;
        this.calendarEvents = calendarEvents;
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
        CalendarEvent event = config == null ? null
                : calendarEvents.findById(config.calendarEventId()).orElse(null);
        if (config == null || event == null || !stillCurrent(event, config, task)) {
            scheduledTasks.cancelDue(task.getId(), CLAIMED_STATUSES, expectedNextFire,
                    "calendar_reminder_stale");
            return FireOutcome.skipped();
        }

        Instant scheduledFor = expectedNextFire.truncatedTo(ChronoUnit.MICROS);
        String projectionKey =
                CalendarReminderKeys.projectionOccurrenceKey(config.id(), scheduledFor);
        UUID occurrenceId = occurrences.insertClaimed(task.getId(), projectionKey, scheduledFor,
                now);
        UUID eventId = events.publish(startingSoon(event, config, now));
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
                        + "occurrenceKey={} offsetSec={}", event.getId(), eventId,
                event.getOccurrenceKey(), config.offsetSec());
        return FireOutcome.fired(eventId, occurrenceId, projectionKey);
    }

    private boolean stillCurrent(CalendarEvent event,
                                 CalendarReminderRepository.ReminderConfig config,
                                 ScheduledTask task) {
        JsonNode payload = task.getPayload();
        if (payload == null || !payload.isObject()) {
            return false;
        }
        String payloadStartsAt = payload.path("startsAt").asText("");
        Instant startsAt = event.getStartsAt().truncatedTo(ChronoUnit.MICROS);
        return event.getWorkspaceId() != null
                && CalendarEvent.VIEW_SCHEDULE.equals(event.getViewKind())
                && CalendarEvent.STATUS_ACCEPTED.equals(event.getStatus())
                && event.getStartsAt().isAfter(Instant.now())
                && startsAt.toString().equals(payloadStartsAt)
                && event.getOccurrenceKey().equals(config.occurrenceKey());
    }

    private TriggerRecords.EventDraft startingSoon(
            CalendarEvent event,
            CalendarReminderRepository.ReminderConfig config,
            Instant now) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("occurrenceId", event.getId().toString());
        payload.put("occurrenceKey", event.getOccurrenceKey());
        payload.put("startsAt", event.getStartsAt().toString());
        payload.put("offsetSec", config.offsetSec());
        payload.put("calendarEventId", event.getId().toString());
        payload.put("reminderId", config.id().toString());
        payload.put("preparationEnabled", event.isPreparationEnabled());
        payload.set("participantIds", humanParticipantIds(event));
        ArrayNode refs = payload.putArray("refs");
        refs.add(CalendarReminderKeys.calendarRef(event.getId()));
        refs.add(CalendarReminderKeys.projectionRef(config.id()));
        refs.add("calendar-occurrence:" + event.getOccurrenceKey());

        String eventKey = CalendarReminderKeys.eventKey(
                event.getOccurrenceKey(), config.offsetSec());
        return new TriggerRecords.EventDraft(
                eventKey,
                TriggerTypes.EventType.CALENDAR_STARTING_SOON,
                event.getWorkspaceId(),
                TriggerTypes.SourceKind.CALENDAR,
                event.getId().toString(),
                TriggerTypes.ActorKind.SYSTEM,
                "calendar-reminder-scanner",
                "calendar_event",
                event.getId().toString(),
                event.getRevision(),
                TriggerTypes.Visibility.PARTICIPANTS,
                now,
                payload,
                CalendarReminderKeys.projectionRef(config.id()),
                null,
                null,
                0);
    }

    private ArrayNode humanParticipantIds(CalendarEvent event) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(event.getOwnerUserId().toString());
        JsonNode participants = event.getParticipants();
        if (participants != null && participants.isArray()) {
            for (JsonNode participant : participants) {
                if ("human".equals(participant.path("type").asText())) {
                    String id = participant.path("id").asText("");
                    if (!id.isBlank()) {
                        ids.add(id);
                    }
                }
            }
        }
        ArrayNode result = objectMapper.createArrayNode();
        ids.forEach(result::add);
        return result;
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
