package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.scheduled.CronExpressions;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * task-1712 / D-1980 §7: turns a due {@code scheduled_tasks} time source into exactly one
 * {@code trigger_schedule_occurrences} row and one {@code schedule.due} event.
 *
 * <p>The caller's transaction owns the whole sequence: CAS the time source, insert the occurrence,
 * publish the event, then advance or terminalize the time source. Any event write failure rolls the
 * CAS, occurrence and schedule advance back together. No dispatcher, domain action or second state
 * machine is consulted here.</p>
 */
@Service
public class TriggerScheduleOccurrenceService {

    private static final Logger logger =
            LoggerFactory.getLogger(TriggerScheduleOccurrenceService.class);
    private static final List<String> CLAIMED_STATUSES = List.of(
            ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING);

    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerScheduleOccurrenceRepository occurrences;
    private final TriggerEventPublisher events;
    private final ObjectMapper objectMapper;

    public TriggerScheduleOccurrenceService(
            ScheduledTaskRepository scheduledTasks,
            TriggerScheduleOccurrenceRepository occurrences,
            TriggerEventPublisher events,
            ObjectMapper objectMapper) {
        this.scheduledTasks = scheduledTasks;
        this.occurrences = occurrences;
        this.events = events;
        this.objectMapper = objectMapper;
    }

    /**
     * Scanner entry. One transaction per due row: a failed event cannot leave a claimed occurrence
     * or an advanced {@code next_fire_at} behind.
     */
    @Transactional
    public FireOutcome fireDue(ScheduledTask task, Instant expectedNextFire, Instant now) {
        int claimed = scheduledTasks.claimDueByNextFireAt(task.getId(), expectedNextFire);
        if (claimed == 0) {
            return FireOutcome.skipped();
        }
        return publish(task, expectedNextFire, expectedNextFire, now);
    }

    /**
     * API rerun entry. The caller has already CAS-claimed {@code missed}/{@code expired} into
     * {@code firing}; this method only publishes a fresh occurrence and settles the time source.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public FireOutcome dispatchRerun(ScheduledTask task, String idempotencyKey) {
        Instant now = Instant.now();
        logger.debug("[TRIGGER] event=schedule_rerun_projected scheduleId={} idempotencyKey={}",
                task.getId(), idempotencyKey);
        return publish(task, task.getNextFireAt(), now, now);
    }

    private FireOutcome publish(ScheduledTask task, Instant expectedNextFire,
                                Instant scheduledFor, Instant now) {
        if (expectedNextFire == null) {
            throw new IllegalStateException("schedule time source has no expected next_fire_at: "
                    + task.getId());
        }
        scheduledFor = normalize(scheduledFor);
        String occurrenceKey = TriggerScheduleOccurrenceRepository.occurrenceKey(
                task.getId(), scheduledFor);
        UUID occurrenceId = occurrences.insertClaimed(
                task.getId(), occurrenceKey, scheduledFor, now);
        UUID eventId = events.publish(eventDraft(task, occurrenceKey, scheduledFor, now));
        if (occurrences.markPublished(occurrenceId, eventId) != 1) {
            throw new IllegalStateException("schedule occurrence could not be published: "
                    + occurrenceId);
        }
        Instant nextFireAt = settleTimeSource(task, expectedNextFire, now);
        return FireOutcome.fired(occurrenceId, eventId, occurrenceKey, nextFireAt);
    }

    private TriggerRecords.EventDraft eventDraft(ScheduledTask task, String occurrenceKey,
                                                 Instant scheduledFor, Instant now) {
        UUID scheduleId = task.getId();
        String scheduleRef = "schedule:" + scheduleId;
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("scheduleId", scheduleId.toString());
        payload.put("occurrenceKey", occurrenceKey);
        payload.put("scheduledFor", scheduledFor.toString());
        payload.put("ownerPrincipalId", ownerPrincipalId(task).toString());
        payload.put("workspaceId", task.getWorkspaceId().toString());
        payload.put("triggerKind", task.getTriggerKind());
        payload.put("targetKind", task.getTargetKind());
        payload.putArray("refs").add(scheduleRef);
        return new TriggerRecords.EventDraft(
                "schedule.due:" + scheduleId + ":" + occurrenceKey,
                TriggerTypes.EventType.SCHEDULE_DUE,
                task.getWorkspaceId(),
                TriggerTypes.SourceKind.SCHEDULE,
                scheduleId.toString(),
                TriggerTypes.ActorKind.SYSTEM,
                "scheduled-task-scanner",
                "scheduled_task",
                scheduleId.toString(),
                null,
                TriggerTypes.Visibility.OWNER,
                now,
                payload,
                scheduleRef,
                null,
                null,
                0);
    }

    private Instant settleTimeSource(ScheduledTask task, Instant expectedNextFire, Instant now) {
        int updated;
        switch (task.getTriggerKind()) {
            case ScheduledTask.TRIGGER_DELAY_ONCE -> {
                updated = scheduledTasks.completeDue(task.getId(), CLAIMED_STATUSES,
                        expectedNextFire);
                requireSettled(updated, task, "complete");
                return null;
            }
            case ScheduledTask.TRIGGER_INTERVAL -> {
                Integer intervalSeconds = task.getIntervalSeconds();
                if (intervalSeconds == null || intervalSeconds <= 0) {
                    throw new IllegalStateException("interval time source has no intervalSeconds: "
                            + task.getId());
                }
                Instant next = WakeScheduleProjectionService.nextFireAfter(
                        intervalSeconds, jitterSeconds(task.getPayload()), now);
                updated = scheduledTasks.rescheduleDue(task.getId(), CLAIMED_STATUSES,
                        expectedNextFire, next);
                requireSettled(updated, task, "reschedule");
                return next;
            }
            case ScheduledTask.TRIGGER_CRON -> {
                Instant next = CronExpressions.nextUtcInstant(
                        task.getCronExpr(), task.getTimezone(), now);
                if (next == null) {
                    updated = scheduledTasks.cancelDue(task.getId(), CLAIMED_STATUSES,
                            expectedNextFire, "cron_exhausted");
                    requireSettled(updated, task, "cancel");
                    return null;
                }
                updated = scheduledTasks.rescheduleDue(task.getId(), CLAIMED_STATUSES,
                        expectedNextFire, next);
                requireSettled(updated, task, "reschedule");
                return next;
            }
            default -> throw new IllegalStateException(
                    "unknown scheduled trigger kind: " + task.getTriggerKind());
        }
    }

    private static void requireSettled(int updated, ScheduledTask task, String action) {
        if (updated != 1) {
            throw new IllegalStateException("schedule time source " + action
                    + " CAS lost: " + task.getId());
        }
    }

    private static UUID ownerPrincipalId(ScheduledTask task) {
        return task.getAgentPrincipalId() == null
                ? task.getUserId() : task.getAgentPrincipalId();
    }

    private static Integer jitterSeconds(JsonNode payload) {
        if (payload == null || !payload.hasNonNull("jitterSeconds")) {
            return null;
        }
        return payload.path("jitterSeconds").asInt();
    }

    private static Instant normalize(Instant value) {
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    public record FireOutcome(Status status, UUID occurrenceId, UUID eventId,
                              String occurrenceKey, Instant nextFireAt) {

        public enum Status {
            FIRED,
            SKIPPED
        }

        public static FireOutcome fired(UUID occurrenceId, UUID eventId, String occurrenceKey,
                                        Instant nextFireAt) {
            return new FireOutcome(Status.FIRED, occurrenceId, eventId, occurrenceKey, nextFireAt);
        }

        public static FireOutcome skipped() {
            return new FireOutcome(Status.SKIPPED, null, null, null, null);
        }
    }
}
