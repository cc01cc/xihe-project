package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.TriggerAutomationPort;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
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
    private final TriggerAutomationPort automations;
    private final CalendarReminderRepository reminders;
    private final CalendarReminderOccurrenceLookup calendarOccurrences;
    private final CalendarReminderOccurrenceLookup.AgentCreatedEvents agentCreatedEvents;
    private final AgentAvailabilityGuard agentAvailability;
    private final ObjectMapper objectMapper;

    public CalendarReminderProjectionService(
            ScheduledTaskRepository scheduledTasks,
            TriggerAutomationPort automations,
            CalendarReminderRepository reminders,
            CalendarReminderOccurrenceLookup calendarOccurrences,
            CalendarReminderOccurrenceLookup.AgentCreatedEvents agentCreatedEvents,
            AgentAvailabilityGuard agentAvailability,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.automations = automations;
        this.reminders = reminders;
        this.calendarOccurrences = calendarOccurrences;
        this.agentCreatedEvents = agentCreatedEvents;
        this.agentAvailability = agentAvailability;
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
        // task-2022: the creator Agent is disabled. A calendar event written before the disable can
        // still be re-armed by a reschedule/accept path, so admission is enforced at the projection
        // entry, not only in the lifecycle cleanup loop. Human events carry no creator and skip it.
        UUID creatorAgent = occurrence.createdByAgentPrincipalId();
        if (creatorAgent != null && !agentActive(creatorAgent)) {
            cancelUnpublished(occurrence.id(), "calendar_agent_disabled");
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
     * task-2022 (LEAD ruling A, 2026-12-07): disable-time cleanup stops future reminder delivery
     * but must not rewrite an occurrence that already fired.
     *
     * <p>The existing {@link #cancel} is the <b>user event cancellation</b> path: it cancels every
     * open occurrence, published included, because the business event itself no longer exists.
     * Disable is an independent subject-lifecycle action with different visibility semantics — the
     * Agent stops speaking, the event row stays. Reusing {@code cancel} would conflate these two and
     * silently cancel an occurrence that already notified a human, so this method is deliberately
     * separate and skips any reminder whose occurrence was published.</p>
     */
    @Transactional
    public void cancelUnpublished(UUID calendarEventId, String reason) {
        for (CalendarReminderRepository.ReminderConfig config :
                reminders.findByCalendarEventId(calendarEventId)) {
            if (reminders.hasPublishedOccurrence(config.scheduledTaskId())) {
                continue;
            }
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
            automations.cancelPending(config.subscriptionId(), "calendar_rescheduled");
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
        automations.cancelPending(config.subscriptionId(), reason);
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
        return automations.createSystemAutomation(new TriggerAutomationPort.CreateRequest(
                occurrence.workspaceId(), "user", occurrence.ownerUserId(),
                TriggerTypes.EventType.CALENDAR_STARTING_SOON, filter,
                TriggerTypes.ActionKind.NOTIFY_HUMAN, action, "system",
                occurrence.ownerUserId()));
    }

    private void updateSubscriptionAction(CalendarReminderOccurrence occurrence,
                                          CalendarReminderRepository.ReminderConfig config) {
        automations.replaceActionSpec(new TriggerAutomationPort.ActionSpecReplacement(
                config.subscriptionId(), notificationAction(occurrence)));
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

    private static boolean reminderEligible(CalendarReminderOccurrence occurrence) {
        return occurrence.workspaceId() != null
                && CalendarReminderOccurrence.VIEW_SCHEDULE.equals(occurrence.viewKind())
                && CalendarReminderOccurrence.STATUS_ACCEPTED.equals(occurrence.status())
                && occurrence.startsAt().isAfter(Instant.now());
    }

    /**
     * task-2022: the single Agent admission predicate ({@code AgentAvailabilityGuard}) decides
     * whether an Agent-created event may still be armed. The guard throws when the principal is
     * disabled, which is exactly the reject path here; a missing principal is fail-closed too.
     */
    private boolean agentActive(UUID agentPrincipalId) {
        try {
            agentAvailability.requireActive(agentPrincipalId);
            return true;
        } catch (CpApiException refused) {
            return false;
        }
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
