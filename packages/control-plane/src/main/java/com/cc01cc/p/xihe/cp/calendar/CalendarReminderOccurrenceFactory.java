package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashSet;
import java.util.Set;

/** The single calendar-side materializer for the scheduled reminder read DTO. */
final class CalendarReminderOccurrenceFactory {

    private CalendarReminderOccurrenceFactory() {
    }

    static CalendarReminderOccurrence from(CalendarEvent event) {
        Set<String> participantIds = new LinkedHashSet<>();
        participantIds.add(event.getOwnerUserId().toString());
        JsonNode participants = event.getParticipants();
        if (participants != null && participants.isArray()) {
            for (JsonNode participant : participants) {
                if ("human".equals(participant.path("type").asText())) {
                    String id = participant.path("id").asText("");
                    if (!id.isBlank()) {
                        participantIds.add(id);
                    }
                }
            }
        }
        return new CalendarReminderOccurrence(
                event.getId(),
                event.getWorkspaceId(),
                event.getOwnerUserId(),
                event.getViewKind(),
                event.getStatus(),
                event.getTitle(),
                event.getStartsAt(),
                event.getTimezone(),
                event.getOccurrenceKey(),
                event.isPreparationEnabled(),
                participantIds.stream().toList());
    }
}
