package com.cc01cc.p.xihe.cp.scheduled;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CalendarReminderOccurrenceLookup {
    Optional<CalendarReminderOccurrence> find(UUID calendarEventId);
    interface AgentCreatedEvents {
        Optional<UUID> createdByAgentPrincipalId(UUID calendarEventId);
        List<UUID> liveEventIdsCreatedByAgent(UUID agentPrincipalId);
    }
}
