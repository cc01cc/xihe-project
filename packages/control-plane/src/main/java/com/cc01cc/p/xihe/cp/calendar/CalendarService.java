package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.BusyBlock;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.BusyView;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderCommands;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskReferenceLookup;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.badRequest;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.conflict;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.forbidden;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.actualSource;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.normalizeParticipants;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.normalizeRefs;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.occurrenceKey;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.optionalText;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireEnum;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireTime;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireUser;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requiredText;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.timezone;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.window;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.writeJson;

/**
 * task-1650 / task-1856: occurrence orchestration over identity-bearing calendars.
 *
 * <p>An event's owner_user_id remains the human whose time is being written; the calendar_id
 * supplies the identity used for visibility. Event-level visibility may only narrow the calendar
 * default. Reads are projected by {@link CalendarAccess}; writes remain owner-only.</p>
 */
@Service
public class CalendarService {
    private final CalendarEventRepository events;
    private final CalendarRepository calendars;
    private final CalendarWorkspaceAccess workspaceAccess;
    private final CalendarRunLookup runs;
    private final CalendarAgentLookup principals;
    private final CalendarAccess access;
    private final CalendarIdentitySupport identity;
    private final CalendarAudit calendarAudit;
    private final ObjectMapper objectMapper;
    private final AuditLogger audit;
    private final CalendarReminderCommands reminders;
    private final ScheduledTaskReferenceLookup scheduledTaskReferences;

    public CalendarService(CalendarEventRepository events,
                           CalendarRepository calendars,
                           CalendarWorkspaceAccess workspaceAccess,
                           CalendarRunLookup runs, CalendarAgentLookup principals,
                           CalendarAccess access, CalendarIdentitySupport identity,
                           CalendarAudit calendarAudit,
                           ObjectMapper objectMapper, AuditLogger audit,
                           CalendarReminderCommands reminders,
                           ScheduledTaskReferenceLookup scheduledTaskReferences) {
        this.events = events;
        this.calendars = calendars;
        this.workspaceAccess = workspaceAccess;
        this.runs = runs;
        this.principals = principals;
        this.access = access;
        this.identity = identity;
        this.calendarAudit = calendarAudit;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.reminders = reminders;
        this.scheduledTaskReferences = scheduledTaskReferences;
    }

    @Transactional(readOnly = true)
    public List<CalendarSubject.CalendarView> listCalendars(String userId, String reason) {
        UUID actor = requireUser(userId);
        List<CalendarSubject> rows = calendars.findByStatusOrderByCreatedAtAsc(
                CalendarSubject.STATUS_ACTIVE);
        List<CalendarSubject.CalendarView> visible = new java.util.ArrayList<>();
        for (CalendarSubject calendar : rows) {
            CalendarAccess.Decision decision = access.resolveListed(actor, calendar);
            if (decision == null) {
                continue;
            }
            CalendarVisibility.Settings defaults = CalendarVisibility.fromJson(
                    CalendarSubjectJson.mapper(), calendar.getVisibilityDefault());
            visible.add(calendar.toView(decision.effective(),
                    decision.group().name().toLowerCase(java.util.Locale.ROOT),
                    decision.detailsVisible(), decision.canWriteEvents(),
                    decision.canManage(), decision.canCancel(), defaults));
        }
        return visible;
    }

    @Transactional
    public CalendarSubject.CalendarView createCalendar(UUID actorId, UUID ownerPrincipalId,
                                                      String ownerKind, UUID workspaceId,
                                                      String name, String timezoneValue,
                                                      CalendarVisibility.Settings defaults) {
        String kind = requireEnum(ownerKind,
                Set.of(CalendarSubject.OWNER_HUMAN, CalendarSubject.OWNER_AGENT),
                "ownerPrincipalKind");
        if (workspaceId != null) {
            requireWorkspace(actorId, workspaceId);
        }
        if (CalendarSubject.OWNER_AGENT.equals(kind)) {
            CalendarAgentLookup.AgentRef agent = principals.find(ownerPrincipalId)
                    .orElseThrow(() -> forbidden("Agent principal is unavailable"));
            if (agent.disabled() || agent.ownerUserId() == null
                    || !agent.ownerUserId().equals(actorId)) {
                throw forbidden("Only the Agent Owner may create its calendar");
            }
        } else if (!ownerPrincipalId.equals(actorId)) {
            throw forbidden("Only the principal may create its own calendar");
        }
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(kind);
        row.setOwnerPrincipalId(ownerPrincipalId);
        row.setWorkspaceId(workspaceId);
        row.setName(requiredText(name, 200, "name"));
        row.setTimezone(timezone(timezoneValue));
        row.setVisibilityDefault(CalendarVisibility.toJson(objectMapper,
                CalendarVisibility.normalizeDefault(defaults)));
        row.setDefaultCalendar(calendars
                .findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                        kind, ownerPrincipalId).isEmpty());
        calendars.saveAndFlush(row);
        calendarAudit.calendarCreated(actorId, row);
        CalendarAccess.Decision decision = access.resolve(actorId, row, null, null);
        return row.toView(decision.effective(),
                decision.group().name().toLowerCase(java.util.Locale.ROOT),
                decision.detailsVisible(), decision.canWriteEvents(),
                decision.canManage(), decision.canCancel(),
                CalendarVisibility.fromJson(objectMapper, row.getVisibilityDefault()));
    }

    @Transactional(readOnly = true)
    public List<EventView> listMine(String userId, UUID workspaceId, String view,
                                    Instant from, Instant to) {
        UUID owner = requireUser(userId);
        String eventView = requireEnum(view, CalendarInputs.VIEWS, "view");
        CalendarInputs.Window window = window(eventView, from, to);
        if (workspaceId != null) {
            requireWorkspace(owner, workspaceId);
        }
        List<CalendarEvent> rows = workspaceId == null
                ? events.findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        owner, eventView, window.to(), window.from())
                : events
                        .findByOwnerUserIdAndWorkspaceIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                                owner, workspaceId, eventView, window.to(), window.from());
        return rows.stream().map(row -> identity.project(owner, row, null)).toList();
    }

    /**
     * Subscription read: the caller names calendars, not owners. An unauthorized calendar is
     * simply absent from the result; a malformed or unknown id is still a 404.
     */
    @Transactional(readOnly = true)
    public List<EventView> listSubscribed(String userId, List<UUID> calendarIds, String view,
                                          Instant from, Instant to, String reason) {
        UUID actor = requireUser(userId);
        if (calendarIds == null || calendarIds.isEmpty()) {
            throw badRequest("CALENDAR_IDS_REQUIRED", "calendarIds is required");
        }
        String eventView = requireEnum(view, CalendarInputs.VIEWS, "view");
        CalendarInputs.Window window = window(eventView, from, to);
        List<CalendarSubject> subjects = calendars.findAllById(calendarIds);
        if (subjects.size() != new java.util.LinkedHashSet<>(calendarIds).size()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "CALENDAR_NOT_FOUND",
                    "Calendar not found");
        }
        List<UUID> allowed = new java.util.ArrayList<>();
        for (CalendarSubject subject : subjects) {
            if (access.resolveListed(actor, subject) != null) {
                allowed.add(subject.getId());
            }
        }
        if (allowed.isEmpty()) {
            return List.of();
        }
        return events
                .findByCalendarIdInAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        allowed, eventView, window.to(), window.from())
                .stream()
                .map(row -> identity.project(actor, row, reason))
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    @Transactional
    public EventView createHuman(String userId, UUID workspaceId, EventInput input) {
        UUID owner = requireUser(userId);
        CalendarSubject calendar = identity.resolveHumanCreate(owner, input, workspaceId);
        UUID effectiveWorkspace = identity.mergeWorkspace(workspaceId, calendar);
        CalendarEvent row = baseRow(owner, effectiveWorkspace, input, calendar,
                CalendarEvent.CREATOR_HUMAN, owner, null, true);
        if (CalendarEvent.VIEW_ACTUAL.equals(row.getViewKind())) {
            row.setStatus(CalendarEvent.STATUS_CONFIRMED);
            row.setActualSource(actualSource(CalendarEvent.CREATOR_HUMAN, row.getLinkedRunId()));
            if (CalendarInputs.isHumanConfirmed(row.getActualSource())) {
                row.setConfirmedByUserId(owner);
                row.setConfirmedAt(Instant.now());
            }
            row.setPreparationEnabled(false);
        } else {
            row.setStatus(CalendarEvent.STATUS_ACCEPTED);
        }
        saveNew(row);
        reminders.arm(reminderOccurrence(row));
        recordAudit(owner, row, "calendar_event_create");
        return identity.project(owner, row, null);
    }

    @Transactional
    public EventView proposeForAgent(UUID agentPrincipalId, UUID requestedOwnerUserId,
                                     UUID workspaceId, EventInput input) {
        if (workspaceId == null) {
            throw badRequest("CALENDAR_AGENT_WORKSPACE_REQUIRED",
                    "Agent proposals require workspaceId");
        }
        CalendarAgentLookup.AgentRef principal = principals.find(agentPrincipalId)
                .filter(row -> !row.disabled())
                .orElseThrow(() -> forbidden("Agent principal is unavailable"));
        if (principal.ownerUserId() == null) {
            throw forbidden("Agent principal has no resolvable human owner");
        }
        UUID owner = principal.ownerUserId();
        if (requestedOwnerUserId != null && !requestedOwnerUserId.equals(owner)) {
            throw forbidden("Agent may only propose for its owner");
        }
        if (!workspaceAccess.isAgentBound(workspaceId, agentPrincipalId)) {
            throw forbidden("Agent principal is not bound to this workspace");
        }
        requireWorkspace(owner, workspaceId);
        CalendarSubject calendar = identity.resolveAgentCreate(agentPrincipalId, input);
        UUID effectiveWorkspace = identity.mergeWorkspace(workspaceId, calendar);
        boolean actualView = input != null && CalendarEvent.VIEW_ACTUAL.equals(input.view());
        CalendarEvent row = baseRow(owner, effectiveWorkspace, input, calendar,
                CalendarEvent.CREATOR_AGENT, null, agentPrincipalId, !actualView);
        if (CalendarEvent.VIEW_ACTUAL.equals(row.getViewKind())) {
            row.setStatus(CalendarEvent.STATUS_CONFIRMED);
            row.setActualSource(actualSource(CalendarEvent.CREATOR_AGENT, row.getLinkedRunId()));
            row.setPreparationEnabled(false);
        } else {
            row.setStatus(CalendarEvent.STATUS_PROPOSED);
        }
        saveNew(row);
        recordAudit(owner, row, "calendar_event_agent_proposal");
        return identity.project(owner, row, null);
    }

    @Transactional
    public EventView cancel(String userId, UUID eventId, long expectedRevision) {
        UUID owner = requireUser(userId);
        CalendarEvent row = loadOwned(owner, eventId);
        requireSchedule(row, "be cancelled");
        if (!CalendarEvent.STATUS_PROPOSED.equals(row.getStatus())
                && !CalendarEvent.STATUS_ACCEPTED.equals(row.getStatus())) {
            throw conflict("Only proposed or accepted occurrences can be cancelled");
        }
        EventView cancelled = casStatus(owner, row, expectedRevision, row.getStatus(),
                CalendarEvent.STATUS_CANCELLED, "calendar_event_cancel");
        reminders.cancel(eventId, "calendar_event_cancelled");
        return cancelled;
    }

    @Transactional
    public EventView reschedule(String userId, UUID eventId, long expectedRevision,
                                Instant startsAt, Instant endsAt, String timezone) {
        UUID owner = requireUser(userId);
        CalendarEvent row = loadOwned(owner, eventId);
        requireSchedule(row, "be rescheduled");
        if (!CalendarEvent.STATUS_PROPOSED.equals(row.getStatus())
                && !CalendarEvent.STATUS_ACCEPTED.equals(row.getStatus())) {
            throw conflict("Only proposed or accepted occurrences can be rescheduled");
        }
        requireTime(startsAt, endsAt);
        String zone = timezone(timezone);
        if (events.casReschedule(row.getId(), owner, expectedRevision,
                startsAt.truncatedTo(ChronoUnit.MICROS),
                endsAt.truncatedTo(ChronoUnit.MICROS), zone, Instant.now()) == 0) {
            throw conflict("Calendar occurrence changed concurrently; re-read and retry");
        }
        CalendarEvent fresh = loadOwned(owner, eventId);
        reminders.reschedule(reminderOccurrence(fresh));
        recordAudit(owner, fresh, "calendar_event_reschedule");
        return identity.project(owner, fresh, null);
    }

    @Transactional(readOnly = true)
    public BusyView teamBusy(String userId, UUID workspaceId, Instant from, Instant to) {
        UUID actor = requireUser(userId);
        requireWorkspace(actor, workspaceId);
        CalendarInputs.Window window = window(CalendarEvent.VIEW_SCHEDULE, from, to);
        List<BusyBlock> blocks = events
                .findByWorkspaceIdAndViewKindAndStatusAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        workspaceId, CalendarEvent.VIEW_SCHEDULE,
                        CalendarEvent.STATUS_ACCEPTED, window.to(), window.from())
                .stream()
                .filter(row -> !CalendarEvent.AVAILABILITY_FREE.equals(row.getAvailability()))
                .map(row -> new BusyBlock(row.getOwnerUserId(), row.getStartsAt(),
                        row.getEndsAt(), row.getAvailability(), true))
                .toList();
        return new BusyView(workspaceId, window.from(), window.to(), blocks);
    }

    @Transactional
    public EventView respond(String userId, UUID eventId, long expectedRevision,
                             String toStatus) {
        UUID owner = requireUser(userId);
        CalendarEvent row = loadOwned(owner, eventId);
        requireSchedule(row, "be accepted or declined");
        if (!CalendarEvent.STATUS_PROPOSED.equals(row.getStatus())) {
            throw conflict("Only a proposed occurrence can be accepted or declined");
        }
        EventView responded = casStatus(owner, row, expectedRevision,
                CalendarEvent.STATUS_PROPOSED, toStatus, "calendar_event_" + toStatus);
        CalendarEvent fresh = loadOwned(owner, eventId);
        if (CalendarEvent.STATUS_ACCEPTED.equals(toStatus)) {
            reminders.arm(reminderOccurrence(fresh));
        } else {
            reminders.cancel(eventId, "calendar_event_" + toStatus);
        }
        return responded;
    }

    private EventView casStatus(UUID owner, CalendarEvent row, long expectedRevision,
                                String fromStatus, String toStatus, String action) {
        if (events.casStatus(row.getId(), owner, expectedRevision,
                fromStatus, toStatus, Instant.now()) == 0) {
            throw conflict("Calendar occurrence changed concurrently; re-read and retry");
        }
        CalendarEvent fresh = loadOwned(owner, row.getId());
        recordAudit(owner, fresh, action);
        return identity.project(owner, fresh, null);
    }

    private CalendarEvent baseRow(UUID owner, UUID workspaceId, EventInput input,
                                  CalendarSubject calendar, String creatorType,
                                  UUID createdByUserId, UUID createdByAgentPrincipalId,
                                  boolean includeOwnerParticipant) {
        if (input == null) {
            throw badRequest("INVALID_REQUEST", "request body is required");
        }
        String eventView = requireEnum(input.view(), CalendarInputs.VIEWS, "view");
        if (workspaceId != null) {
            requireWorkspace(owner, workspaceId);
        }
        if (workspaceId == null
                && CalendarEvent.VISIBILITY_WORKSPACE.equals(input.visibility())) {
            throw badRequest("CALENDAR_WORKSPACE_REQUIRED",
                    "workspace visibility requires workspaceId");
        }
        CalendarVisibility.Settings defaults = CalendarVisibility.fromJson(
                CalendarSubjectJson.mapper(), calendar.getVisibilityDefault());
        CalendarVisibility.Override override;
        try {
            override = CalendarVisibility.validateNarrowing(defaults,
                    input.visibilityOverride());
        } catch (IllegalArgumentException invalid) {
            throw badRequest("CALENDAR_VISIBILITY_BROADENS_DEFAULT", invalid.getMessage());
        }
        String title = requiredText(input.title(), 200, "title");
        String description = optionalText(input.description(), 20_000, "description");
        requireTime(input.startsAt(), input.endsAt());
        String conclusion = optionalText(input.conclusion(), 20_000, "conclusion");
        UUID linkedRunId = validateLinkedRun(owner, workspaceId, input.linkedRunId());
        UUID scheduledTaskId = input.scheduledTaskId();
        if (scheduledTaskId != null && !scheduledTaskReferences.existsOwnedBy(
                scheduledTaskId, owner, workspaceId)) {
            throw badRequest("CALENDAR_SCHEDULED_TASK_NOT_FOUND", "scheduledTaskId is not owned");
        }
        if (CalendarEvent.VIEW_SCHEDULE.equals(eventView)) {
            if (input.linkedRunId() != null || conclusion != null) {
                throw badRequest("CALENDAR_INVALID_SCHEDULE_FIELDS",
                        "linkedRunId and conclusion belong to the actual view");
            }
        }
        CalendarEvent row = CalendarEvent.create();
        row.setCalendarId(calendar.getId());
        row.setWorkspaceId(workspaceId);
        row.setOwnerUserId(owner);
        row.setCreatorType(creatorType);
        row.setCreatedByUserId(createdByUserId);
        row.setCreatedByAgentPrincipalId(createdByAgentPrincipalId);
        row.setViewKind(eventView);
        row.setTitle(title);
        row.setDescription(description);
        row.setStartsAt(input.startsAt().truncatedTo(ChronoUnit.MICROS));
        row.setEndsAt(input.endsAt().truncatedTo(ChronoUnit.MICROS));
        row.setTimezone(timezone(input.timezone()));
        row.setAvailability(requireEnum(input.availability(), CalendarInputs.AVAILABILITIES,
                "availability"));
        row.setDisturbance(requireEnum(input.disturbance(), CalendarInputs.DISTURBANCES,
                "disturbance"));
        row.setAgentQuestionPolicy(requireEnum(
                input.agentQuestionPolicy(), CalendarInputs.QUESTION_POLICIES,
                "agentQuestionPolicy"));
        row.setVisibility(requireEnum(input.visibility(), CalendarInputs.VISIBILITIES,
                "visibility"));
        row.setVisibilityOverride(override == null
                ? null : writeJson(objectMapper, override));
        row.setOccurrenceKey(occurrenceKey(input.occurrenceKey(), row.getId(), eventView));
        row.setParticipants(writeJson(objectMapper, normalizeParticipants(
                owner, input.participants(), includeOwnerParticipant)));
        row.setRefs(writeJson(objectMapper, normalizeRefs(input.refs())));
        row.setScheduledTaskId(scheduledTaskId);
        row.setLinkedRunId(linkedRunId);
        row.setConclusion(conclusion);
        row.setPreparationEnabled(input.preparationEnabled());
        return row;
    }

    private void saveNew(CalendarEvent row) {
        if (events.existsByOwnerUserIdAndOccurrenceKey(
                row.getOwnerUserId(), row.getOccurrenceKey())) {
            throw conflict("occurrenceKey already exists for this owner");
        }
        events.save(row);
    }

    private UUID validateLinkedRun(UUID owner, UUID workspaceId, UUID linkedRunId) {
        if (linkedRunId == null) {
            return null;
        }
        CalendarRunLookup.RunRef run = runs.find(linkedRunId)
                .orElseThrow(() -> badRequest("CALENDAR_RUN_NOT_FOUND",
                        "linkedRunId does not exist"));
        if (!owner.equals(run.ownerUserId())) {
            throw forbidden("linkedRunId belongs to another user");
        }
        if (workspaceId != null && !workspaceId.equals(run.workspaceId())) {
            throw badRequest("CALENDAR_RUN_WORKSPACE_MISMATCH",
                    "linkedRunId belongs to another workspace");
        }
        return linkedRunId;
    }

    private static CalendarReminderOccurrence reminderOccurrence(CalendarEvent row) {
        return CalendarReminderOccurrenceFactory.from(row);
    }

    private CalendarEvent loadOwned(UUID owner, UUID eventId) {
        return events.findByIdAndOwnerUserId(eventId, owner)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "CALENDAR_EVENT_NOT_FOUND", "Calendar event not found"));
    }

    private void requireWorkspace(UUID userId, UUID workspaceId) {
        workspaceAccess.requireAccessible(workspaceId, userId);
    }

    private static void requireSchedule(CalendarEvent row, String action) {
        if (!CalendarEvent.VIEW_SCHEDULE.equals(row.getViewKind())) {
            throw conflict("Calendar actuals cannot " + action);
        }
    }

    private void recordAudit(UUID owner, CalendarEvent row, String action) {
        String workspaceId = row.getWorkspaceId() == null ? null
                : row.getWorkspaceId().toString();
        String detail = "occurrenceKey=" + AuditLogger.escapeField(row.getOccurrenceKey())
                + ";view=" + row.getViewKind() + ";status=" + row.getStatus();
        audit.recordDurableChange(owner.toString(), workspaceId, action,
                "calendar_event", row.getId().toString(), detail);
    }
}
