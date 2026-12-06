package com.cc01cc.p.xihe.cp.scheduled;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Scheduled-owned calendar read port; the implementation lives in the calendar package. */
public interface CalendarReminderOccurrenceLookup {

    Optional<CalendarReminderOccurrence> find(UUID calendarEventId);

    /**
     * task-2022: the calendar-side extension of this read port. {@code disable} lists the events
     * the Agent created so the cleanup loop does not have to read {@code calendar_events} from the
     * scheduled package, and {@code arm} resolves the creator of the event it is about to arm.
     *
     * <p>Terminal states ({@code cancelled}, {@code declined}, and past events) are excluded here
     * because no live reminder can exist for them; the canonical terminal statuses stay owned by
     * the calendar package.</p>
     */
    interface AgentCreatedEvents {

        Optional<UUID> createdByAgentPrincipalId(UUID calendarEventId);

        List<UUID> liveEventIdsCreatedByAgent(UUID agentPrincipalId);
    }
}
