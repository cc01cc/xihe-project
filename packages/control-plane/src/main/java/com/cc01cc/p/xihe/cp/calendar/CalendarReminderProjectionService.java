package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import com.cc01cc.p.xihe.cp.trigger.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import com.cc01cc.p.xihe.cp.trigger.TriggerTypes;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Calendar reminder configuration: one reminder offset points at one scheduled_tasks time source.
 *
 * <p>The calendar row stays the business authority. This service never copies it into a second
 * occurrence table: the due scanner writes the shared {@code trigger_schedule_occurrences} row and
 * the {@code calendar.event.starting_soon} fact.</p>
 */
@Service
public class CalendarReminderProjectionService {

    private static final Logger logger =
            LoggerFactory.getLogger(CalendarReminderProjectionService.class);
    private static final List<String> ACTIVE_SCHEDULE_STATUSES = List.of(
            ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING);

    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerSubscriptionService subscriptions;
    private final TriggerDeliveryStore deliveries;
    private final CalendarReminderRepository reminders;
    private final ObjectMapper objectMapper;

    public CalendarReminderProjectionService(
            ScheduledTaskRepository scheduledTasks,
            TriggerSubscriptionService subscriptions,
            TriggerDeliveryStore deliveries,
            CalendarReminderRepository reminders,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.subscriptions = subscriptions;
        this.deliveries = deliveries;
        this.reminders = reminders;
        this.objectMapper = objectMapper;
    }

    /** Arms the product default. Additional offsets use the same projection, never a new table. */
    @Transactional
    public void arm(CalendarEvent event) {
        arm(event, CalendarReminderKeys.DEFAULT_OFFSET_SEC);
    }

    @Transactional
    public void arm(CalendarEvent event, int offsetSec) {
        validateOffset(offsetSec);
        if (!reminderEligible(event)) {
            cancel(event.getId(), "calendar_not_active");
            return;
        }
        try {
            CalendarReminderKeys.eventKey(event.getOccurrenceKey(), offsetSec);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "CALENDAR_OCCURRENCE_KEY_TOO_LONG", invalid.getMessage());
        }
        Instant fireAt = reminderAt(event, offsetSec);
        if (!fireAt.isAfter(Instant.now())) {
            logger.debug("[CALENDAR] reminder skipped because its fire time already passed: "
                    + "eventId={} offsetSec={}", event.getId(), offsetSec);
            return;
        }
        List<CalendarReminderRepository.ReminderConfig> existing =
                reminders.findByCalendarEventId(event.getId()).stream()
                        .filter(config -> config.offsetSec() == offsetSec)
                        .toList();
        if (existing.isEmpty()) {
            create(event, offsetSec, fireAt);
            return;
        }
        for (CalendarReminderRepository.ReminderConfig config : existing) {
            syncExisting(event, config, fireAt);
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
    public void reschedule(CalendarEvent event) {
        List<CalendarReminderRepository.ReminderConfig> configs =
                reminders.findByCalendarEventId(event.getId());
        if (configs.isEmpty()) {
            arm(event);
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
                        event.getId(), config.offsetSec());
                continue;
            }
            Instant fireAt = reminderAt(event, config.offsetSec());
            if (!fireAt.isAfter(Instant.now())) {
                task.setStatus(ScheduledTask.STATUS_CANCELLED);
                task.setEnabled(false);
                task.setCancelReason("rescheduled_past");
                scheduledTasks.save(task);
                continue;
            }
            applySchedule(task, event, config.id(), config.offsetSec(), fireAt);
            updateSubscriptionAction(event, config);
        }
    }

    private void create(CalendarEvent event, int offsetSec, Instant fireAt) {
        UUID reminderId = UUID.randomUUID();
        ScheduledTask task = ScheduledTask.create();
        task.setWorkspaceId(event.getWorkspaceId());
        task.setUserId(event.getOwnerUserId());
        task.setTriggerKind(ScheduledTask.TRIGGER_DELAY_ONCE);
        task.setTimezone(event.getTimezone());
        task.setTargetKind(ScheduledTask.TARGET_CALENDAR_REMINDER);
        task.setOrigin(ScheduledTask.ORIGIN_SYSTEM);
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        task.setEnabled(true);
        applySchedule(task, event, reminderId, offsetSec, fireAt);
        ScheduledTask saved = scheduledTasks.saveAndFlush(task);

        UUID subscriptionId = createNotificationSubscription(event, reminderId);
        reminders.insert(reminderId, event.getWorkspaceId(), event.getId(),
                event.getOccurrenceKey(), offsetSec, saved.getId(), subscriptionId,
                event.isPreparationEnabled(), Instant.now());
        logger.info("[CALENDAR] reminder armed eventId={} occurrenceKey={} offsetSec={} "
                        + "scheduleId={}", event.getId(), event.getOccurrenceKey(), offsetSec,
                saved.getId());
    }

    private void syncExisting(CalendarEvent event,
                              CalendarReminderRepository.ReminderConfig config,
                              Instant fireAt) {
        if (reminders.hasPublishedOccurrence(config.scheduledTaskId())) {
            cancelOne(config, "calendar_reminder_already_published");
            return;
        }
        scheduledTasks.findById(config.scheduledTaskId()).ifPresent(task -> {
            applySchedule(task, event, config.id(), config.offsetSec(), fireAt);
            task.setStatus(ScheduledTask.STATUS_SCHEDULED);
            task.setEnabled(true);
            task.setCancelReason(null);
            scheduledTasks.save(task);
            updateSubscriptionAction(event, config);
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

    private void applySchedule(ScheduledTask task, CalendarEvent event, UUID reminderId,
                               int offsetSec, Instant fireAt) {
        task.setExpiresAt(event.getStartsAt().truncatedTo(ChronoUnit.MICROS));
        task.setNextFireAt(fireAt);
        task.setPayload(projectionPayload(event, reminderId, offsetSec));
    }

    private UUID createNotificationSubscription(CalendarEvent event, UUID reminderId) {
        ObjectNode filter = objectMapper.createObjectNode();
        filter.putArray("refs").add(CalendarReminderKeys.projectionRef(reminderId));
        ObjectNode action = notificationAction(event);
        TriggerRecords.Subscription subscription = subscriptions.create(
                event.getWorkspaceId(), "user", event.getOwnerUserId(),
                TriggerTypes.EventType.CALENDAR_STARTING_SOON, filter,
                TriggerTypes.HandlerKind.AUTOMATION, TriggerTypes.ActionKind.NOTIFY_HUMAN,
                action, "system", event.getOwnerUserId());
        return subscription.id();
    }

    private void updateSubscriptionAction(CalendarEvent event,
                                          CalendarReminderRepository.ReminderConfig config) {
        String action = writeJson(notificationAction(event));
        reminders.updateSubscriptionAction(config.subscriptionId(), action);
    }

    private ObjectNode notificationAction(CalendarEvent event) {
        ObjectNode action = objectMapper.createObjectNode();
        action.put("selector", TriggerTypes.RecipientSelector.PARTICIPANTS.wireName());
        action.put("title", truncate("Starting soon: " + event.getTitle(), 200));
        action.put("body", "Calendar event starts at " + normalizedStart(event));
        return action;
    }

    private ObjectNode projectionPayload(CalendarEvent event, UUID reminderId, int offsetSec) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("reminderId", reminderId.toString());
        payload.put("calendarEventId", event.getId().toString());
        payload.put("occurrenceKey", event.getOccurrenceKey());
        payload.put("startsAt", normalizedStart(event).toString());
        payload.put("offsetSec", offsetSec);
        payload.put("preparationEnabled", event.isPreparationEnabled());
        payload.set("participantIds", humanParticipantIds(event));
        return payload;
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

    private String writeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception failure) {
            throw new IllegalStateException("Calendar reminder action could not be serialized",
                    failure);
        }
    }

    private static boolean reminderEligible(CalendarEvent event) {
        return event.getWorkspaceId() != null
                && CalendarEvent.VIEW_SCHEDULE.equals(event.getViewKind())
                && CalendarEvent.STATUS_ACCEPTED.equals(event.getStatus())
                && event.getStartsAt().isAfter(Instant.now());
    }

    private static Instant reminderAt(CalendarEvent event, int offsetSec) {
        return event.getStartsAt().minusSeconds(offsetSec).truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant normalizedStart(CalendarEvent event) {
        return event.getStartsAt().truncatedTo(ChronoUnit.MICROS);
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
