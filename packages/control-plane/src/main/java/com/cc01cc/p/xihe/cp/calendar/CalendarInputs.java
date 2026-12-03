package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventRef;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.ParticipantRef;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.badRequest;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.dataInvalid;

/**
 * task-1782: validated calendar inputs and projections, kept out of the orchestration service.
 *
 * <p>This helper owns only shape/value rules. Authorization, persistence and reminders stay in
 * {@link CalendarService}; no second source of calendar state is introduced here.</p>
 */
public final class CalendarInputs {
    private CalendarInputs() {
    }

    static final Set<String> VIEWS = Set.of(CalendarEvent.VIEW_SCHEDULE,
            CalendarEvent.VIEW_ACTUAL);
    static final Set<String> AVAILABILITIES = Set.of(
            CalendarEvent.AVAILABILITY_FREE, CalendarEvent.AVAILABILITY_BUSY,
            CalendarEvent.AVAILABILITY_TENTATIVE);
    static final Set<String> DISTURBANCES = Set.of(
            CalendarEvent.DISTURBANCE_SILENT, CalendarEvent.DISTURBANCE_ASYNC,
            CalendarEvent.DISTURBANCE_URGENT, CalendarEvent.DISTURBANCE_LIVE);
    static final Set<String> QUESTION_POLICIES = Set.of(
            CalendarEvent.AGENT_QUESTIONS_ALLOWED, CalendarEvent.AGENT_QUESTIONS_ASYNC_ONLY,
            CalendarEvent.AGENT_QUESTIONS_BLOCKED);
    static final Set<String> VISIBILITIES = Set.of(
            CalendarEvent.VISIBILITY_PRIVATE, CalendarEvent.VISIBILITY_WORKSPACE);
    static final Set<String> ACTUAL_SOURCES = Set.of(
            CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED,
            CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED,
            CalendarEvent.ACTUAL_SOURCE_LINKED_RUN,
            CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED);
    private static final Set<String> REF_TYPES = Set.of(
            "task", "session", "run", "calendar", "announcement", "decision",
            "commit", "file", "scheduled_task");
    private static final Set<String> PARTICIPANT_TYPES = Set.of("human", "agent");
    private static final Duration MAX_WINDOW = Duration.ofDays(366);

    record Window(Instant from, Instant to) { }

    static UUID requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "Authentication required");
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "Authentication required");
        }
    }

    static String requireEnum(String value, Set<String> allowed, String field) {
        if (value == null || !allowed.contains(value)) {
            throw badRequest("CALENDAR_INVALID_" + field.toUpperCase(),
                    field + " must be one of " + allowed);
        }
        return value;
    }

    static String requiredText(String value, int max, String field) {
        if (value == null || value.isBlank()) {
            throw badRequest("CALENDAR_INVALID_" + field.toUpperCase(), field + " is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw badRequest("CALENDAR_INVALID_" + field.toUpperCase(),
                    field + " exceeds " + max + " characters");
        }
        return trimmed;
    }

    static String optionalText(String value, int max, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw badRequest("CALENDAR_INVALID_" + field.toUpperCase(),
                    field + " exceeds " + max + " characters");
        }
        return trimmed;
    }

    static void requireTime(Instant startsAt, Instant endsAt) {
        if (startsAt == null || endsAt == null || !startsAt.isBefore(endsAt)) {
            throw badRequest("CALENDAR_INVALID_TIME", "startsAt must be before endsAt");
        }
    }

    static String timezone(String value) {
        String zone = value == null || value.isBlank() ? "UTC" : value.trim();
        try {
            ZoneId.of(zone);
        } catch (RuntimeException invalid) {
            throw badRequest("CALENDAR_INVALID_TIMEZONE", "timezone must be an IANA zone");
        }
        if (zone.length() > 64) {
            throw badRequest("CALENDAR_INVALID_TIMEZONE", "timezone is too long");
        }
        return zone;
    }

    static String occurrenceKey(String value, UUID id, String eventView) {
        if (value == null || value.isBlank()) {
            return eventView + ":" + id;
        }
        String normalized = value.trim();
        if (normalized.length() > 200) {
            throw badRequest("CALENDAR_INVALID_OCCURRENCE_KEY",
                    "occurrenceKey exceeds 200 characters");
        }
        return normalized;
    }

    static Window window(String view, Instant from, Instant to) {
        Instant now = Instant.now();
        Instant effectiveTo = to != null ? to : CalendarEvent.VIEW_ACTUAL.equals(view)
                ? now.plus(Duration.ofDays(1)) : now.plus(Duration.ofDays(30));
        Instant effectiveFrom = from != null ? from : CalendarEvent.VIEW_ACTUAL.equals(view)
                ? now.minus(Duration.ofDays(30)) : now.minus(Duration.ofDays(1));
        if (!effectiveFrom.isBefore(effectiveTo)) {
            throw badRequest("CALENDAR_INVALID_RANGE", "from must be before to");
        }
        if (Duration.between(effectiveFrom, effectiveTo).compareTo(MAX_WINDOW) > 0) {
            throw badRequest("CALENDAR_INVALID_RANGE", "calendar window exceeds 366 days");
        }
        return new Window(effectiveFrom, effectiveTo);
    }

    static List<ParticipantRef> normalizeParticipants(UUID owner,
                                                      List<ParticipantRef> input,
                                                      boolean includeOwner) {
        LinkedHashMap<String, ParticipantRef> rows = new LinkedHashMap<>();
        if (includeOwner) {
            rows.put("human:" + owner, new ParticipantRef("human", owner.toString(), "owner"));
        }
        if (input != null) {
            for (ParticipantRef item : input) {
                if (item == null) {
                    continue;
                }
                String type = requireEnum(item.type(), PARTICIPANT_TYPES, "participant.type");
                String id = requiredText(item.id(), 64, "participant.id");
                validateParticipantId(type, id);
                String label = optionalText(item.label(), 128, "participant.label");
                rows.put(type + ":" + id, new ParticipantRef(type, id, label));
                if (rows.size() > 50) {
                    throw badRequest("CALENDAR_TOO_MANY_PARTICIPANTS",
                            "at most 50 participants are allowed");
                }
            }
        }
        return List.copyOf(rows.values());
    }

    static List<EventRef> normalizeRefs(List<EventRef> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        if (input.size() > 100) {
            throw badRequest("CALENDAR_TOO_MANY_REFS", "at most 100 refs are allowed");
        }
        LinkedHashMap<String, EventRef> rows = new LinkedHashMap<>();
        for (EventRef item : input) {
            if (item == null) {
                continue;
            }
            String type = requireEnum(item.type(), REF_TYPES, "ref.type");
            String id = requiredText(item.id(), 200, "ref.id");
            rows.put(type + ":" + id, new EventRef(type, id));
        }
        return List.copyOf(rows.values());
    }

    private static void validateParticipantId(String type, String id) {
        String value = "agent".equals(type) && id.startsWith("agent:")
                ? id.substring("agent:".length()) : id;
        try {
            UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw badRequest("CALENDAR_INVALID_PARTICIPANT", "participant.id must be a UUID");
        }
    }

    static JsonNode writeJson(ObjectMapper objectMapper, Object value) {
        try {
            return objectMapper.valueToTree(value);
        } catch (RuntimeException invalid) {
            throw dataInvalid(invalid);
        }
    }

    static <T> List<T> readList(ObjectMapper objectMapper, JsonNode node,
                                TypeReference<List<T>> type) {
        if (node == null || node.isEmpty()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(node, type);
        } catch (RuntimeException invalid) {
            throw dataInvalid(invalid);
        }
    }

    static String actualSource(String creatorType, UUID linkedRunId) {
        if (linkedRunId != null) {
            return CalendarEvent.ACTUAL_SOURCE_LINKED_RUN;
        }
        return CalendarEvent.CREATOR_AGENT.equals(creatorType)
                ? CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED
                : CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED;
    }

    static boolean isHumanConfirmed(String actualSource) {
        return CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED.equals(actualSource);
    }

    static String requireStoredActualSource(String actualSource) {
        if (actualSource == null || ACTUAL_SOURCES.contains(actualSource)) {
            return actualSource;
        }
        throw dataInvalid(new IllegalArgumentException("unknown actualSource " + actualSource));
    }
}
