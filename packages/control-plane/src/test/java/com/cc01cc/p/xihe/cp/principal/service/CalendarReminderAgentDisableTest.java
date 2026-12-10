package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.TriggerAutomationPort;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderKeys;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-2022 5b: arm is the second admission line behind the disable cleanup. A human event has no
 * creator Agent and must never be rejected; an Agent-created event is checked through the single
 * {@code AgentAvailabilityGuard} predicate.
 */
class CalendarReminderAgentDisableTest {

    private final ScheduledTaskRepository scheduledTasks = mock(ScheduledTaskRepository.class);
    private final TriggerAutomationPort automations = mock(TriggerAutomationPort.class);
    private final CalendarReminderRepository reminders = mock(CalendarReminderRepository.class);
    private final CalendarReminderOccurrenceLookup calendarOccurrences =
            mock(CalendarReminderOccurrenceLookup.class);
    private final CalendarReminderOccurrenceLookup.AgentCreatedEvents agentCreatedEvents =
            mock(CalendarReminderOccurrenceLookup.AgentCreatedEvents.class);
    private final AgentAvailabilityGuard agentAvailability = mock(AgentAvailabilityGuard.class);

    private final CalendarReminderProjectionService service = new CalendarReminderProjectionService(
            scheduledTasks, automations, reminders, calendarOccurrences, agentCreatedEvents,
            agentAvailability, new ObjectMapper());

    @Test
    void disabledCreatorAgentIsRejectedBeforeAnyArmWrite() {
        UUID agent = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        when(agentAvailability.requireActive(agent)).thenThrow(new CpApiException(
                HttpStatus.CONFLICT, "AGENT_PRINCIPAL_DISABLED", "Agent principal is disabled"));

        service.arm(occurrence(eventId, agent), CalendarReminderKeys.DEFAULT_OFFSET_SEC);

        verify(reminders).findByCalendarEventId(eventId);
        verify(scheduledTasks, never()).saveAndFlush(any(ScheduledTask.class));
        verify(automations, never()).createSystemAutomation(any());
        verify(reminders, never()).insert(any(), any(), any(), anyString(), anyInt(), any(),
                any(), any(Boolean.class), any());
    }

    @Test
    void humanEventSkipsTheAgentAdmissionAndStillArms() {
        UUID eventId = UUID.randomUUID();
        when(reminders.findByCalendarEventId(eventId)).thenReturn(List.of());
        when(scheduledTasks.saveAndFlush(any(ScheduledTask.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(automations.createSystemAutomation(any())).thenReturn(UUID.randomUUID());

        service.arm(occurrence(eventId, null), CalendarReminderKeys.DEFAULT_OFFSET_SEC);

        verify(agentAvailability, never()).requireActive(any());
        verify(scheduledTasks).saveAndFlush(any(ScheduledTask.class));
    }

    @Test
    void activeCreatorAgentIsAdmitted() {
        UUID agent = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        when(reminders.findByCalendarEventId(eventId)).thenReturn(List.of());
        when(scheduledTasks.saveAndFlush(any(ScheduledTask.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(automations.createSystemAutomation(any())).thenReturn(UUID.randomUUID());

        service.arm(occurrence(eventId, agent), CalendarReminderKeys.DEFAULT_OFFSET_SEC);

        verify(agentAvailability).requireActive(agent);
        verify(scheduledTasks).saveAndFlush(any(ScheduledTask.class));
    }

    @Test
    void cancelUnpublishedSkipsAnAlreadyPublishedOccurrence() {
        UUID eventId = UUID.randomUUID();
        UUID publishedTask = UUID.randomUUID();
        CalendarReminderRepository.ReminderConfig config = new CalendarReminderRepository.ReminderConfig(
                UUID.randomUUID(), UUID.randomUUID(), eventId, "key", 600, publishedTask,
                UUID.randomUUID(), false, Instant.now(), Instant.now());
        when(reminders.findByCalendarEventId(eventId)).thenReturn(List.of(config));
        when(reminders.hasPublishedOccurrence(publishedTask)).thenReturn(true);

        service.cancelUnpublished(eventId, "agent_disabled");

        verify(reminders, never()).cancelOpenOccurrences(any());
        verify(automations, never()).cancelPending(any(), anyString());
        verify(scheduledTasks, never()).save(any(ScheduledTask.class));
    }

    @Test
    void cancelStillStopsTheSamePublishedOccurrenceBecauseTheEventIsGone() {
        UUID eventId = UUID.randomUUID();
        UUID publishedTask = UUID.randomUUID();
        CalendarReminderRepository.ReminderConfig config = new CalendarReminderRepository.ReminderConfig(
                UUID.randomUUID(), UUID.randomUUID(), eventId, "key", 600, publishedTask,
                UUID.randomUUID(), false, Instant.now(), Instant.now());
        ScheduledTask task = ScheduledTask.create();
        task.setId(publishedTask);
        task.setStatus(ScheduledTask.STATUS_COMPLETED);
        when(reminders.findByCalendarEventId(eventId)).thenReturn(List.of(config));
        when(scheduledTasks.findById(publishedTask)).thenReturn(Optional.of(task));

        service.cancel(eventId, "calendar_event_cancelled");

        verify(reminders).cancelOpenOccurrences(publishedTask);
        verify(automations).cancelPending(config.subscriptionId(), "calendar_event_cancelled");
    }

    private static CalendarReminderOccurrence occurrence(UUID eventId, UUID creatorAgent) {
        return new CalendarReminderOccurrence(eventId, UUID.randomUUID(), UUID.randomUUID(),
                creatorAgent, CalendarReminderOccurrence.VIEW_SCHEDULE,
                CalendarReminderOccurrence.STATUS_ACCEPTED, "Planning", Instant.now().plusSeconds(3600),
                "UTC", "occ-" + eventId, false, List.of());
    }
}
