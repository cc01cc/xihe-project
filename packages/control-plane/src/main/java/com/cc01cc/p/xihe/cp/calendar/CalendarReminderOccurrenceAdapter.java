package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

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
    @Override
    public Optional<UUID> createdByAgentPrincipalId(UUID calendarEventId) {
        return events.findById(calendarEventId).map(CalendarEvent::getCreatedByAgentPrincipalId);
    }
    @Override
    public List<UUID> liveEventIdsCreatedByAgent(UUID agentPrincipalId) {
        return events.findLiveIdsByCreatedByAgentPrincipalId(agentPrincipalId, Instant.now());
    }
}
