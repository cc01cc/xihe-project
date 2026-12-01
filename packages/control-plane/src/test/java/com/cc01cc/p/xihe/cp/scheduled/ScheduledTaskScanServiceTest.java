package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.calendar.CalendarReminderDueService;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.trigger.TriggerScheduleOccurrenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1712: the scanner is only a time-source adapter. It must call the occurrence service once
 * per due row, never dispatch a domain action and never turn an event failure into a missed count.
 */
class ScheduledTaskScanServiceTest {

    private ScheduledTaskRepository repository;
    private TriggerScheduleOccurrenceService occurrences;
    private CalendarReminderDueService calendarReminders;
    private WorkspaceEventManager eventManager;
    private ScheduledTaskScanService scanService;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(ScheduledTaskRepository.class);
        occurrences = Mockito.mock(TriggerScheduleOccurrenceService.class);
        calendarReminders = Mockito.mock(CalendarReminderDueService.class);
        eventManager = Mockito.mock(WorkspaceEventManager.class);
        scanService = new ScheduledTaskScanService(
                repository, occurrences, calendarReminders, eventManager);
        when(repository.expireDueOnceTasks(any())).thenReturn(0);
        when(repository.findDueEnabled(any())).thenReturn(List.of());
    }

    @Test
    void scanFiresDueTaskThroughTheOccurrenceServiceAndPublishesChanged() {
        ScheduledTask task = dueTask();
        when(repository.findDueEnabled(any())).thenReturn(List.of(task));
        when(occurrences.fireDue(eq(task), eq(task.getNextFireAt()), any()))
                .thenReturn(TriggerScheduleOccurrenceService.FireOutcome.fired(
                        UUID.randomUUID(), UUID.randomUUID(), "occurrence", Instant.now()));

        scanService.scanScheduledTasks();

        verify(occurrences).fireDue(eq(task), eq(task.getNextFireAt()), any(Instant.class));
        verify(eventManager).publishScheduledTasksChanged(task.getWorkspaceId().toString());
    }

    @Test
    void scanPublishesOneInvalidationForExpiryAndFiringInTheSameWorkspace() {
        UUID shared = UUID.randomUUID();
        ScheduledTask task = dueTask();
        task.setWorkspaceId(shared);
        when(repository.findExpiringWorkspaceIds(any())).thenReturn(List.of(shared));
        when(repository.expireDueOnceTasks(any())).thenReturn(1);
        when(repository.findDueEnabled(any())).thenReturn(List.of(task));
        when(occurrences.fireDue(any(), any(), any()))
                .thenReturn(TriggerScheduleOccurrenceService.FireOutcome.fired(
                        UUID.randomUUID(), UUID.randomUUID(), "occurrence", Instant.now()));

        scanService.scanScheduledTasks();

        verify(eventManager, times(1)).publishScheduledTasksChanged(shared.toString());
    }

    @Test
    void scanDoesNotPublishWhenTheOccurrenceCasWasLost() {
        ScheduledTask task = dueTask();
        when(repository.findDueEnabled(any())).thenReturn(List.of(task));
        when(occurrences.fireDue(any(), any(), any()))
                .thenReturn(TriggerScheduleOccurrenceService.FireOutcome.skipped());

        scanService.scanScheduledTasks();

        verify(eventManager, never()).publishScheduledTasksChanged(anyString());
    }

    @Test
    void eventFailureDoesNotBecomeAMissedCountOrADirectDispatch() {
        ScheduledTask task = dueTask();
        when(repository.findDueEnabled(any())).thenReturn(List.of(task));
        when(occurrences.fireDue(any(), any(), any()))
                .thenThrow(new IllegalStateException("event write failed"));

        scanService.scanScheduledTasks();

        verify(repository, never()).markOverdueMissed(anyString(), any(), anyString(), any());
        verify(repository, never()).claimToFiring(any(), any());
        verify(eventManager, never()).publishScheduledTasksChanged(anyString());
    }

    @Test
    void calendarReminderUsesItsDuePublisherAndTheSharedOccurrencePath() {
        ScheduledTask task = dueTask();
        task.setTargetKind(ScheduledTask.TARGET_CALENDAR_REMINDER);
        when(repository.findDueEnabled(any())).thenReturn(List.of(task));
        when(calendarReminders.fireDue(eq(task), eq(task.getNextFireAt()), any()))
                .thenReturn(CalendarReminderDueService.FireOutcome.fired(
                        UUID.randomUUID(), UUID.randomUUID(), "calendar-occurrence"));

        scanService.scanScheduledTasks();

        verify(calendarReminders).fireDue(eq(task), eq(task.getNextFireAt()), any(Instant.class));
        verify(occurrences, never()).fireDue(any(), any(), any());
        verify(eventManager).publishScheduledTasksChanged(task.getWorkspaceId().toString());
    }

    @Test
    void scanDoesNothingWhenThereIsNeitherExpiryNorDueWork() {
        scanService.scanScheduledTasks();

        verify(repository).findDueEnabled(any(Instant.class));
        verify(eventManager, never()).publishScheduledTasksChanged(anyString());
    }

    private static ScheduledTask dueTask() {
        ScheduledTask task = new ScheduledTask();
        task.setId(UUID.randomUUID());
        task.setWorkspaceId(UUID.randomUUID());
        task.setUserId(UUID.randomUUID());
        task.setTriggerKind(ScheduledTask.TRIGGER_DELAY_ONCE);
        task.setTargetKind(ScheduledTask.TARGET_JOB_DISPATCH);
        task.setTimezone("UTC");
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        task.setEnabled(true);
        task.setNextFireAt(Instant.now().minusSeconds(5));
        task.setExpiresAt(Instant.now().plusSeconds(3600));
        return task;
    }
}
