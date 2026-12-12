package com.cc01cc.p.xihe.cp.scheduled;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
}
