package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.calendar.CalendarReminderDueService;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.trigger.TriggerScheduleOccurrenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1712 / D-1980 §7: the scanner is a time-source adapter only.
 *
 * <p>Each due row is handed to {@link TriggerScheduleOccurrenceService} or
 * {@link CalendarReminderDueService} in its own transaction. The service writes the shared
 * occurrence and the immutable fact before advancing {@code next_fire_at}; a failed event rolls
 * the whole row back. There is no executor, timeout, domain action, {@code firing} state or
 * {@code missed_count} action ledger here.</p>
 */
@Component
public class ScheduledTaskScanService {

    private static final Logger logger = LoggerFactory.getLogger(ScheduledTaskScanService.class);

    private final ScheduledTaskRepository scheduledTasks;
    private final TriggerScheduleOccurrenceService occurrences;
    private final CalendarReminderDueService calendarReminders;
    private final WorkspaceEventManager workspaceEventManager;

    public ScheduledTaskScanService(ScheduledTaskRepository scheduledTasks,
                                    TriggerScheduleOccurrenceService occurrences,
                                    CalendarReminderDueService calendarReminders,
                                    WorkspaceEventManager workspaceEventManager) {
        this.scheduledTasks = scheduledTasks;
        this.occurrences = occurrences;
        this.calendarReminders = calendarReminders;
        this.workspaceEventManager = workspaceEventManager;
    }

    @Scheduled(fixedDelayString = "${cp.scheduled.scan-interval-ms:30000}",
            initialDelayString = "${cp.scheduled.scan-initial-delay-ms:30000}")
    public void scanScheduledTasks() {
        Instant now = Instant.now();
        Set<UUID> changedWorkspaces = new LinkedHashSet<>();

        List<UUID> expiringWorkspaces = scheduledTasks.findExpiringWorkspaceIds(now);
        int expired = scheduledTasks.expireDueOnceTasks(now);
        if (expired > 0) {
            changedWorkspaces.addAll(expiringWorkspaces);
        }

        List<ScheduledTask> due = scheduledTasks.findDueEnabled(now);
        int fired = 0;
        int claimSkipped = 0;
        int failed = 0;
        for (ScheduledTask task : due) {
            try {
                if (isCalendarReminder(task)) {
                    CalendarReminderDueService.FireOutcome outcome = calendarReminders.fireDue(
                            task, task.getNextFireAt(), now);
                    if (outcome.status()
                            == CalendarReminderDueService.FireOutcome.Status.FIRED) {
                        fired++;
                        changedWorkspaces.add(task.getWorkspaceId());
                    } else {
                        claimSkipped++;
                    }
                    continue;
                }
                TriggerScheduleOccurrenceService.FireOutcome outcome =
                        occurrences.fireDue(task, task.getNextFireAt(), now);
                if (outcome.status()
                        == TriggerScheduleOccurrenceService.FireOutcome.Status.FIRED) {
                    fired++;
                    changedWorkspaces.add(task.getWorkspaceId());
                } else {
                    claimSkipped++;
                    logger.debug("[LIFECYCLE] service=cp event=scheduled_task_claim_skipped "
                            + "taskId={} nextFireAt={}", task.getId(), task.getNextFireAt());
                }
            } catch (RuntimeException failure) {
                failed++;
                logger.error("[LIFECYCLE] service=cp event=scheduled_task_occurrence_failed "
                                + "taskId={} nextFireAt={} failureType={}", task.getId(),
                        task.getNextFireAt(), failure.getClass().getSimpleName(), failure);
            }
        }

        for (UUID workspaceId : changedWorkspaces) {
            workspaceEventManager.publishScheduledTasksChanged(workspaceId.toString());
        }
        logger.info("[LIFECYCLE] service=cp event=scheduled_task_scan_completed expired={} due={} "
                        + "fired={} claim_skipped={} occurrence_failed={}", expired, due.size(),
                fired, claimSkipped, failed);
    }

    private static boolean isCalendarReminder(ScheduledTask task) {
        return ScheduledTask.TARGET_CALENDAR_REMINDER.equals(task.getTargetKind());
    }
}
