package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Calendar-side implementation of the scheduled reminder read port. */
@Component
public class CalendarReminderOccurrenceAdapter
        implements CalendarReminderOccurrenceLookup, CalendarReminderOccurrenceLookup.AgentCreatedEvents {

    private final CalendarEventRepository events;

    public CalendarReminderOccurrenceAdapter(CalendarEventRepository events) {
        this.events = events;
    }

    @Override
    public Optional<CalendarReminderOccurrence> find(UUID calendarEventId) {
        return events.findById(calendarEventId).map(CalendarReminderOccurrenceFactory::from);
    }

    /**
     * task-2022: the reminder domain has no Agent column on {@code calendar_reminder_configs}; the
     * creator lives on the calendar business row, so both lookups read it through this port.
     */
    @Override
    public Optional<UUID> createdByAgentPrincipalId(UUID calendarEventId) {
        return events.findById(calendarEventId).map(CalendarEvent::getCreatedByAgentPrincipalId);
    }

    @Override
    public List<UUID> liveEventIdsCreatedByAgent(UUID agentPrincipalId) {
        return events.findLiveIdsByCreatedByAgentPrincipalId(agentPrincipalId, Instant.now());
    }
}
