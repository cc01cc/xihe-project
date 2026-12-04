package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventRef;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.ParticipantRef;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.badRequest;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.forbidden;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.readList;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireStoredActualSource;

/**
 * task-1856: calendar identity helpers that keep {@link CalendarService} within its file budget.
 *
 * <p>These helpers own the default-calendar resolution and the read-side projection only. They
 * do not write event state and do not duplicate authorization: every projection asks
 * {@link CalendarAccess} for the decision.</p>
 */
@Component
public class CalendarIdentitySupport {

    private final CalendarRepository calendars;
    private final CalendarAgentLookup principals;
    private final CalendarAccess access;
    private final ObjectMapper objectMapper;

    public CalendarIdentitySupport(CalendarRepository calendars, CalendarAgentLookup principals,
                                   CalendarAccess access, ObjectMapper objectMapper) {
        this.calendars = calendars;
        this.principals = principals;
        this.access = access;
        this.objectMapper = objectMapper;
    }

    public CalendarSubject resolveHumanCreate(UUID actor, EventInput input, UUID workspaceId) {
        if (input == null) {
            throw badRequest("INVALID_REQUEST", "request body is required");
        }
        if (workspaceId != null) {
            return ensureHumanDefault(actor);
        }
        if (input.calendarId() == null) {
            return ensureHumanDefault(actor);
        }
        CalendarSubject calendar = calendars.findById(input.calendarId())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "CALENDAR_NOT_FOUND", "Calendar not found"));
        if (!CalendarSubject.OWNER_HUMAN.equals(calendar.getOwnerPrincipalKind())
                || !calendar.getOwnerPrincipalId().equals(actor)) {
            throw forbidden("A human event must be written to the actor's human calendar");
        }
        return calendar;
    }

    public CalendarSubject resolveAgentCreate(UUID agentPrincipalId, EventInput input) {
        CalendarSubject calendar = input != null && input.calendarId() != null
                ? calendars.findById(input.calendarId())
                        .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                                "CALENDAR_NOT_FOUND", "Calendar not found"))
                : ensureAgentDefault(agentPrincipalId);
        if (!CalendarSubject.OWNER_AGENT.equals(calendar.getOwnerPrincipalKind())
                || !calendar.getOwnerPrincipalId().equals(agentPrincipalId)) {
            throw forbidden("An Agent event must be written to the Agent's own calendar");
        }
        return calendar;
    }

    public CalendarSubject ensureHumanDefault(UUID userId) {
        return calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                        CalendarSubject.OWNER_HUMAN, userId)
                .orElseGet(() -> calendars.findByOwnerPrincipalKindAndOwnerPrincipalId(
                                CalendarSubject.OWNER_HUMAN, userId).stream()
                        .findFirst()
                        .orElseGet(() -> saveDefault(CalendarSubject.OWNER_HUMAN, userId)));
    }

    public CalendarSubject ensureAgentDefault(UUID agentPrincipalId) {
        return calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                        CalendarSubject.OWNER_AGENT, agentPrincipalId)
                .orElseGet(() -> calendars.findByOwnerPrincipalKindAndOwnerPrincipalId(
                                CalendarSubject.OWNER_AGENT, agentPrincipalId).stream()
                        .findFirst()
                        .orElseGet(() -> saveDefault(CalendarSubject.OWNER_AGENT, agentPrincipalId)));
    }

    public UUID mergeWorkspace(UUID requested, CalendarSubject calendar) {
        if (calendar.getWorkspaceId() == null) {
            return requested;
        }
        if (requested != null && !requested.equals(calendar.getWorkspaceId())) {
            throw badRequest("CALENDAR_WORKSPACE_MISMATCH",
                    "workspaceId must match the calendar's workspace scope");
        }
        return calendar.getWorkspaceId();
    }

    public EventView project(UUID actor, CalendarEvent row, String reason) {
        requireStoredActualSource(row.getActualSource());
        CalendarSubject calendar = calendars.findById(row.getCalendarId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "CALENDAR_DATA_INVALID", "Calendar row is missing"));
        CalendarVisibility.Override override = CalendarVisibility.fromOverrideJson(
                objectMapper, row.getVisibilityOverride());
        CalendarAccess.Decision decision = access.resolve(actor, calendar, override, reason);
        List<ParticipantRef> participants = readList(objectMapper, row.getParticipants(),
                new TypeReference<List<ParticipantRef>>() { });
        List<EventRef> refs = readList(objectMapper, row.getRefs(),
                new TypeReference<List<EventRef>>() { });
        if (!decision.detailsVisible()) {
            return row.toView(List.of(), List.of(), true, "visibility_masked",
                    decision.effective());
        }
        boolean titleVisible = decision.owner() || decision.breakGlass()
                || decision.effective().details().title();
        boolean descriptionVisible = decision.owner() || decision.breakGlass()
                || decision.effective().details().description();
        boolean participantsVisible = decision.owner() || decision.breakGlass()
                || decision.effective().details().participants();
        boolean refsVisible = decision.owner() || decision.breakGlass()
                || decision.effective().details().refs();
        boolean conclusionVisible = decision.owner() || decision.breakGlass()
                || decision.effective().details().conclusion();
        return row.toProjectedView(
                titleVisible ? row.getTitle() : null,
                descriptionVisible ? row.getDescription() : null,
                participantsVisible ? participants : List.of(),
                refsVisible ? refs : List.of(),
                conclusionVisible ? row.getConclusion() : null,
                decision.effective());
    }

    private CalendarSubject saveDefault(String ownerKind, UUID ownerId) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(ownerKind);
        row.setOwnerPrincipalId(ownerId);
        row.setName(ownerKind + " calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(objectMapper,
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return calendars.saveAndFlush(row);
    }
}
