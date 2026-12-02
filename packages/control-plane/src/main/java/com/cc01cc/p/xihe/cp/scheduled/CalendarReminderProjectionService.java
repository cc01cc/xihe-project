package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Calendar reminder configuration: one reminder offset points at one scheduled_tasks time source.
 *
 * <p>The calendar row stays the business authority. This service never copies it into a second
 * occurrence table: the due scanner writes the shared {@code trigger_schedule_occurrences} row and
 * the {@code calendar.event.starting_soon} fact.</p>
 */
@Service
public class CalendarReminderProjectionService implements CalendarReminderCommands {

    private static final Logger logger =
            LoggerFactory.getLogger(CalendarReminderProjectionService.class);
    private static final List<String> ACTIVE_SCHEDULE_STATUSES = List.of(
            ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING);

    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerSubscriptionService subscriptions;
    private final TriggerDeliveryStore deliveries;
    private final CalendarReminderRepository reminders;
    private final CalendarReminderOccurrenceLookup calendarOccurrences;
    private final ObjectMapper objectMapper;

    public CalendarReminderProjectionService(
            ScheduledTaskRepository scheduledTasks,
            TriggerSubscriptionService subscriptions,
            TriggerDeliveryStore deliveries,
            CalendarReminderRepository reminders,
            CalendarReminderOccurrenceLookup calendarOccurrences,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.subscriptions = subscriptions;
        this.deliveries = deliveries;
        this.reminders = reminders;
        this.calendarOccurrences = calendarOccurrences;
        this.objectMapper = objectMapper;
    }

    /** Arms the product default. Additional offsets use the same projection, never a new table. */
    @Transactional
    public void arm(CalendarReminderOccurrence occurrence) {
        arm(occurrence, CalendarReminderKeys.DEFAULT_OFFSET_SEC);
    }

    @Transactional
    public void arm(UUID calendarEventId, int offsetSec) {
        CalendarReminderOccurrence occurrence = calendarOccurrences.find(calendarEventId)
                .orElseThrow(() -> new IllegalStateException(
                        "calendar event not found: " + calendarEventId));
        arm(occurrence, offsetSec);
    }

    @Transactional
    public void arm(CalendarReminderOccurrence occurrence, int offsetSec) {
        validateOffset(offsetSec);
        if (!reminderEligible(occurrence)) {
            cancel(occurrence.id(), "calendar_not_active");
            return;
        }
        try {
            CalendarReminderKeys.eventKey(occurrence.occurrenceKey(), offsetSec);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "CALENDAR_OCCURRENCE_KEY_TOO_LONG", invalid.getMessage());
        }
        Instant fireAt = reminderAt(occurrence, offsetSec);
        if (!fireAt.isAfter(Instant.now())) {
            logger.debug("[CALENDAR] reminder skipped because its fire time already passed: "
                    + "eventId={} offsetSec={}", occurrence.id(), offsetSec);
            return;
        }
        List<CalendarReminderRepository.ReminderConfig> existing =
                reminders.findByCalendarEventId(occurrence.id()).stream()
                        .filter(config -> config.offsetSec() == offsetSec)
                        .toList();
        if (existing.isEmpty()) {
            create(occurrence, offsetSec, fireAt);
            return;
        }
        for (CalendarReminderRepository.ReminderConfig config : existing) {
            syncExisting(occurrence, config, fireAt);
        }
    }

    /** Cancels every reminder for the event; repeated calls are no-ops. */
    @Transactional
    public void cancel(UUID calendarEventId, String reason) {
        for (CalendarReminderRepository.ReminderConfig config :
                reminders.findByCalendarEventId(calendarEventId)) {
            cancelOne(config, reason);
        }
    }

    /**
     * Re-arms future reminders after a reschedule and cancels the old delivery/occurrence.
     *
     * <p>An already published reminder uses the exact frozen event key from D-1980. Because event
     * facts are immutable, that old occurrence cannot be mutated into a new fact; it is cancelled
     * and the projection is stopped rather than reporting a false re-arm.</p>
     */
    @Transactional
    public void reschedule(CalendarReminderOccurrence occurrence) {
        List<CalendarReminderRepository.ReminderConfig> configs =
                reminders.findByCalendarEventId(occurrence.id());
        if (configs.isEmpty()) {
            arm(occurrence);
            return;
        }
        for (CalendarReminderRepository.ReminderConfig config : configs) {
            boolean alreadyPublished = reminders.hasPublishedOccurrence(config.scheduledTaskId());
            reminders.cancelOpenOccurrences(config.scheduledTaskId());
            deliveries.cancelPendingForSubscription(config.subscriptionId(), "calendar_rescheduled");
            ScheduledTask task = scheduledTasks.findById(config.scheduledTaskId()).orElse(null);
            if (task == null) {
                continue;
            }
            if (alreadyPublished) {
                task.setStatus(ScheduledTask.STATUS_CANCELLED);
                task.setEnabled(false);
                task.setCancelReason("already_published");
                scheduledTasks.save(task);
                logger.warn("[CALENDAR] reminder was already published; old occurrence cancelled "
                        + "without reusing the immutable event key: eventId={} offsetSec={}",
                        occurrence.id(), config.offsetSec());
                continue;
            }
            Instant fireAt = reminderAt(occurrence, config.offsetSec());
            if (!fireAt.isAfter(Instant.now())) {
                task.setStatus(ScheduledTask.STATUS_CANCELLED);
                task.setEnabled(false);
                task.setCancelReason("rescheduled_past");
                scheduledTasks.save(task);
                continue;
            }
            applySchedule(task, occurrence, config.id(), config.offsetSec(), fireAt);
            updateSubscriptionAction(occurrence, config);
        }
    }

    private void create(CalendarReminderOccurrence occurrence, int offsetSec, Instant fireAt) {
        UUID reminderId = UUID.randomUUID();
        ScheduledTask task = ScheduledTask.create();
        task.setWorkspaceId(occurrence.workspaceId());
        task.setUserId(occurrence.ownerUserId());
        task.setTriggerKind(ScheduledTask.TRIGGER_DELAY_ONCE);
        task.setTimezone(occurrence.timezone());
        task.setTargetKind(ScheduledTask.TARGET_CALENDAR_REMINDER);
        task.setOrigin(ScheduledTask.ORIGIN_SYSTEM);
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        task.setEnabled(true);
        applySchedule(task, occurrence, reminderId, offsetSec, fireAt);
        ScheduledTask saved = scheduledTasks.saveAndFlush(task);

        UUID subscriptionId = createNotificationSubscription(occurrence, reminderId);
        reminders.insert(reminderId, occurrence.workspaceId(), occurrence.id(),
                occurrence.occurrenceKey(), offsetSec, saved.getId(), subscriptionId,
                occurrence.preparationEnabled(), Instant.now());
        logger.info("[CALENDAR] reminder armed eventId={} occurrenceKey={} offsetSec={} "
                        + "scheduleId={}", occurrence.id(), occurrence.occurrenceKey(), offsetSec,
                saved.getId());
    }

    private void syncExisting(CalendarReminderOccurrence occurrence,
                              CalendarReminderRepository.ReminderConfig config,
                              Instant fireAt) {
        if (reminders.hasPublishedOccurrence(config.scheduledTaskId())) {
            cancelOne(config, "calendar_reminder_already_published");
            return;
        }
        scheduledTasks.findById(config.scheduledTaskId()).ifPresent(task -> {
            applySchedule(task, occurrence, config.id(), config.offsetSec(), fireAt);
            task.setStatus(ScheduledTask.STATUS_SCHEDULED);
            task.setEnabled(true);
            task.setCancelReason(null);
            scheduledTasks.save(task);
            updateSubscriptionAction(occurrence, config);
        });
    }

    private void cancelOne(CalendarReminderRepository.ReminderConfig config, String reason) {
        reminders.cancelOpenOccurrences(config.scheduledTaskId());
        deliveries.cancelPendingForSubscription(config.subscriptionId(), reason);
        scheduledTasks.findById(config.scheduledTaskId()).ifPresent(task -> {
            if (ACTIVE_SCHEDULE_STATUSES.contains(task.getStatus()) || task.isEnabled()) {
                task.setStatus(ScheduledTask.STATUS_CANCELLED);
                task.setEnabled(false);
                task.setCancelReason(truncate(reason, 64));
                scheduledTasks.save(task);
            }
        });
    }

    private void applySchedule(ScheduledTask task, CalendarReminderOccurrence occurrence,
                               UUID reminderId,
                               int offsetSec, Instant fireAt) {
        task.setExpiresAt(occurrence.startsAt().truncatedTo(ChronoUnit.MICROS));
        task.setNextFireAt(fireAt);
        task.setPayload(projectionPayload(occurrence, reminderId, offsetSec));
    }

    private UUID createNotificationSubscription(CalendarReminderOccurrence occurrence,
                                                UUID reminderId) {
        ObjectNode filter = objectMapper.createObjectNode();
        filter.putArray("refs").add(CalendarReminderKeys.projectionRef(reminderId));
        ObjectNode action = notificationAction(occurrence);
        TriggerRecords.Subscription subscription = subscriptions.create(
                occurrence.workspaceId(), "user", occurrence.ownerUserId(),
                TriggerTypes.EventType.CALENDAR_STARTING_SOON, filter,
                TriggerTypes.HandlerKind.AUTOMATION, TriggerTypes.ActionKind.NOTIFY_HUMAN,
                action, "system", occurrence.ownerUserId());
        return subscription.id();
    }

    private void updateSubscriptionAction(CalendarReminderOccurrence occurrence,
                                          CalendarReminderRepository.ReminderConfig config) {
        String action = writeJson(notificationAction(occurrence));
        reminders.updateSubscriptionAction(config.subscriptionId(), action);
    }

    private ObjectNode notificationAction(CalendarReminderOccurrence occurrence) {
        ObjectNode action = objectMapper.createObjectNode();
        action.put("selector", TriggerTypes.RecipientSelector.PARTICIPANTS.wireName());
        action.put("title", truncate("Starting soon: " + occurrence.title(), 200));
        action.put("body", "Calendar event starts at " + normalizedStart(occurrence));
        return action;
    }

    private ObjectNode projectionPayload(CalendarReminderOccurrence occurrence, UUID reminderId,
                                         int offsetSec) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("reminderId", reminderId.toString());
        payload.put("calendarEventId", occurrence.id().toString());
        payload.put("occurrenceKey", occurrence.occurrenceKey());
        payload.put("startsAt", normalizedStart(occurrence).toString());
        payload.put("offsetSec", offsetSec);
        payload.put("preparationEnabled", occurrence.preparationEnabled());
        ArrayNode participantIds = payload.putArray("participantIds");
        occurrence.humanParticipantIds().forEach(participantIds::add);
        return payload;
    }

    private String writeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception failure) {
            throw new IllegalStateException("Calendar reminder action could not be serialized",
                    failure);
        }
    }

    private static boolean reminderEligible(CalendarReminderOccurrence occurrence) {
        return occurrence.workspaceId() != null
                && CalendarReminderOccurrence.VIEW_SCHEDULE.equals(occurrence.viewKind())
                && CalendarReminderOccurrence.STATUS_ACCEPTED.equals(occurrence.status())
                && occurrence.startsAt().isAfter(Instant.now());
    }

    private static Instant reminderAt(CalendarReminderOccurrence occurrence, int offsetSec) {
        return occurrence.startsAt().minusSeconds(offsetSec).truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant normalizedStart(CalendarReminderOccurrence occurrence) {
        return occurrence.startsAt().truncatedTo(ChronoUnit.MICROS);
    }

    private static void validateOffset(int offsetSec) {
        if (offsetSec < 0 || offsetSec > CalendarReminderKeys.MAX_OFFSET_SEC) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "CALENDAR_INVALID_REMINDER_OFFSET",
                    "reminder offset is outside the supported range");
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
