package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.BusyView;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventRef;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.ParticipantRef;
import com.cc01cc.p.xihe.cp.calendar.CalendarSubject.CalendarView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1650: the global calendar read/write face plus the masked workspace busy projection.
 *
 * <p>Calendar is a global module ({@code /calendar}); {@code workspaceId} is an optional body or
 * query filter, never a second calendar route. The page itself is wired by Lead, not here.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class CalendarController {

    private final CalendarService calendar;
    private final CalendarOwnerReadService ownerRead;

    public CalendarController(CalendarService calendar, CalendarOwnerReadService ownerRead) {
        this.calendar = calendar;
        this.ownerRead = ownerRead;
    }

    @GetMapping("/calendar/events")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:event")
    public Map<String, List<EventView>> list(
            @RequestParam(value = "workspaceId", required = false) UUID workspaceId,
            @RequestParam(value = "calendarIds", required = false) List<UUID> calendarIds,
            @RequestParam(value = "view", required = false) String view,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to) {
        if (calendarIds != null && !calendarIds.isEmpty()) {
            return Map.of("events", calendar.listSubscribed(actor(), calendarIds, view,
                    from, to));
        }
        return Map.of("events", calendar.listMine(actor(), workspaceId, view, from, to));
    }

    /**
     * task-2001: the single-event body face. A list/range request never returns another
     * subject's body; this endpoint is where the four-tier disclosure decision and its one
     * audit/notice are applied.
     */
    @GetMapping("/calendar/events/{eventId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:event")
    public EventView readOne(
            @PathVariable UUID eventId,
            @RequestParam(value = "reason", required = false) String reason) {
        return ownerRead.readOne(actor(), eventId, reason);
    }

    /** Explicit break-glass read: one calendar, one required reason, one audit row. */
    @GetMapping("/calendar/calendars/{calendarId}/break-glass")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:event")
    public Map<String, List<EventView>> breakGlass(
            @PathVariable UUID calendarId,
            @RequestParam(value = "view", required = false) String view,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to,
            @RequestParam(value = "reason", required = false) String reason) {
        return Map.of("events", calendar.breakGlassRead(actor(), calendarId, view, from, to,
                reason));
    }

    @GetMapping("/calendar/calendars")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:calendar")
    public Map<String, List<CalendarView>> listCalendars(
            @RequestParam(value = "reason", required = false) String reason) {
        return Map.of("calendars", calendar.listCalendars(actor(), reason));
    }

    @GetMapping("/calendar/calendars/{calendarId}/events")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:event")
    public Map<String, List<EventView>> calendarEvents(
            @PathVariable UUID calendarId,
            @RequestParam(value = "view", required = false) String view,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to,
            @RequestParam(value = "reason", required = false) String reason) {
        if (reason != null && !reason.isBlank()) {
            return Map.of("events", calendar.breakGlassRead(actor(), calendarId, view, from,
                    to, reason));
        }
        return Map.of("events", calendar.listSubscribed(actor(), List.of(calendarId), view,
                from, to));
    }

    @PostMapping("/calendar/calendars")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT", resource = "calendar:calendar")
    public ResponseEntity<CalendarView> createCalendar(
            @RequestBody(required = false) CalendarRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required");
        }
        if (request.ownerPrincipalId() == null || request.ownerPrincipalKind() == null
                || request.name() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "ownerPrincipalKind, ownerPrincipalId and name are required");
        }
        if (request.visibility() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "visibility is required");
        }
        CalendarVisibility.Settings defaults = CalendarVisibility.normalizeDefault(
                request.visibility());
        return ResponseEntity.status(HttpStatus.CREATED).body(calendar.createCalendar(
                UUID.fromString(actor()), request.ownerPrincipalId(),
                request.ownerPrincipalKind(), request.workspaceId(), request.name(),
                request.timezone(), defaults));
    }

    @PatchMapping("/calendar/calendars/{calendarId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT", resource = "calendar:calendar")
    public CalendarView patchCalendar(@PathVariable UUID calendarId,
                                      @RequestBody(required = false) CalendarPatchRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required");
        }
        return calendar.updateCalendar(UUID.fromString(actor()), calendarId, request.name(),
                request.timezone(), request.visibility());
    }

    @PostMapping("/calendar/events")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT", resource = "calendar:event")
    public ResponseEntity<EventView> create(@RequestBody(required = false) CreateRequest request) {
        EventInput input = request == null ? null : request.input();
        EventView created = calendar.createHuman(actor(),
                request == null ? null : request.workspaceId(), input);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PatchMapping("/calendar/events/{eventId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT", resource = "calendar:event")
    public EventView patch(@PathVariable UUID eventId,
                           @RequestBody(required = false) PatchRequest request) {
        if (request == null || request.action() == null || request.expectedRevision() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "action and expectedRevision are required");
        }
        String action = request.action();
        return switch (action) {
            case "accept" -> calendar.respond(actor(), eventId, request.expectedRevision(),
                    "accepted");
            case "decline" -> calendar.respond(actor(), eventId, request.expectedRevision(),
                    "declined");
            case "cancel" -> calendar.cancel(actor(), eventId, request.expectedRevision());
            case "reschedule" -> calendar.reschedule(actor(), eventId,
                    request.expectedRevision(), request.startsAt(), request.endsAt(),
                    request.timezone());
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "action must be accept, decline, cancel, or reschedule");
        };
    }

    @GetMapping("/workspaces/{workspaceId}/calendar/availability")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "calendar:busy")
    public BusyView availability(
            @PathVariable UUID workspaceId,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to) {
        return calendar.teamBusy(actor(), workspaceId, from, to);
    }

    private static String actor() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "Authentication required");
        }
        return userId;
    }

    public record ParticipantPayload(String type, String id, String label) {
        ParticipantRef toRef() {
            return new ParticipantRef(type, id, label);
        }
    }

    public record RefPayload(String type, String id) {
        EventRef toRef() {
            return new EventRef(type, id);
        }
    }

    public record CreateRequest(
            UUID workspaceId,
            UUID calendarId,
            CalendarVisibility.Override visibilityOverride,
            String view,
            String title,
            String description,
            Instant startsAt,
            Instant endsAt,
            String timezone,
            String availability,
            String disturbance,
            String agentQuestionPolicy,
            String visibility,
            String occurrenceKey,
            UUID scheduledTaskId,
            UUID linkedRunId,
            List<ParticipantPayload> participants,
            List<RefPayload> refs,
            String conclusion,
            boolean preparationEnabled) {

        EventInput input() {
            return new EventInput(view, title, description, startsAt, endsAt, timezone,
                    availability, disturbance, agentQuestionPolicy, visibility, occurrenceKey,
                    scheduledTaskId, linkedRunId,
                    participants == null ? null : participants.stream()
                            .map(ParticipantPayload::toRef).toList(),
                    refs == null ? null : refs.stream().map(RefPayload::toRef).toList(),
                    conclusion, preparationEnabled, calendarId, visibilityOverride);
        }
    }

    public record PatchRequest(String action, Long expectedRevision, Instant startsAt,
                               Instant endsAt, String timezone) {
    }

    public record CalendarRequest(String ownerPrincipalKind, UUID ownerPrincipalId,
                                  UUID workspaceId, String name, String timezone,
                                  CalendarVisibility.Settings visibility) {
    }

    public record CalendarPatchRequest(String name, String timezone,
                                       CalendarVisibility.Settings visibility) {
    }
}
