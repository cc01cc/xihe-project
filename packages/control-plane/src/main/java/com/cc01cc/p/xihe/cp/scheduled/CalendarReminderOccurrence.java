package com.cc01cc.p.xihe.cp.scheduled;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Compact calendar snapshot produced by calendar and consumed by the scheduled reminder domain.
 *
 * <p>The reminder domain does not read {@code CalendarEvent} or the calendar repository. The
 * calendar side materializes this DTO behind {@link CalendarReminderOccurrenceLookup}.</p>
 */
public record CalendarReminderOccurrence(
        UUID id,
        UUID workspaceId,
        UUID ownerUserId,
        UUID createdByAgentPrincipalId,
        String viewKind,
        String status,
        String title,
        Instant startsAt,
        String timezone,
        String occurrenceKey,
        boolean preparationEnabled,
        List<String> humanParticipantIds) {

    public static final String VIEW_SCHEDULE = "schedule";
    public static final String STATUS_ACCEPTED = "accepted";

    public CalendarReminderOccurrence {
        humanParticipantIds = List.copyOf(humanParticipantIds);
    }

    /**
     * task-2022: the creator Agent of the calendar business row, read through
     * {@code calendar_events.created_by_agent_principal_id}. The reminder domain never stores an
     * Agent column of its own; this snapshot is the only way an arm/cancel call can tell an
     * Agent-created event from a human one. {@code null} means a human event and skips the
     * Agent-availability admission.
     */
}
