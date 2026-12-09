package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventRef;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.ParticipantRef;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;

import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.badRequest;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.forbidden;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.readList;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireEnum;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requireStoredActualSource;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.requiredText;
import static com.cc01cc.p.xihe.cp.calendar.CalendarInputs.timezone;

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
    private final CalendarWorkspaceAccess workspaces;
    private final CalendarAudit calendarAudit;
    private final ObjectMapper objectMapper;
    private final CalendarOwnerDisclosure ownerDisclosure;
    private final CalendarDisplayNameDirectory displayNames;

    @Autowired
    public CalendarIdentitySupport(CalendarRepository calendars, CalendarAgentLookup principals,
                                   CalendarAccess access, CalendarWorkspaceAccess workspaces,
                                   CalendarAudit calendarAudit, ObjectMapper objectMapper,
                                   CalendarOwnerDisclosure ownerDisclosure,
                                   CalendarDisplayNameDirectory displayNames) {
        this.calendars = calendars;
        this.principals = principals;
        this.access = access;
        this.workspaces = workspaces;
        this.calendarAudit = calendarAudit;
        this.objectMapper = objectMapper;
        this.ownerDisclosure = ownerDisclosure;
        this.displayNames = displayNames;
    }

    /** Test seam: name lookup is optional so existing unit fixtures keep their constructor. */
    CalendarIdentitySupport(CalendarRepository calendars, CalendarAgentLookup principals,
                            CalendarAccess access, CalendarWorkspaceAccess workspaces,
                            CalendarAudit calendarAudit, ObjectMapper objectMapper,
                            CalendarOwnerDisclosure ownerDisclosure) {
        this(calendars, principals, access, workspaces, calendarAudit, objectMapper,
                ownerDisclosure, null);
    }

    public CalendarSubject resolveHumanCreate(UUID actor, EventInput input, UUID workspaceId) {
        if (input == null) {
            throw badRequest("INVALID_REQUEST", "request body is required");
        }
        CalendarSubject calendar = input.calendarId() == null
                ? ensureHumanDefault(actor)
                : calendars.findById(input.calendarId())
                        .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                                "CALENDAR_NOT_FOUND", "Calendar not found"));
        CalendarAccess.Decision decision = access.resolve(actor, calendar,
                input.visibilityOverride(), null);
        if (!decision.canWriteEvents()) {
            throw forbidden("This calendar does not allow the caller to write events");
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
                .orElseGet(() -> saveDefault(CalendarSubject.OWNER_HUMAN, userId));
    }

    public CalendarSubject ensureAgentDefault(UUID agentPrincipalId) {
        return calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                        CalendarSubject.OWNER_AGENT, agentPrincipalId)
                .orElseGet(() -> saveDefault(CalendarSubject.OWNER_AGENT, agentPrincipalId));
    }

    /** Called inside the same account/principal creation transaction; idempotent by default index. */
    public CalendarSubject ensurePrincipalDefault(String ownerKind, UUID ownerPrincipalId) {
        return CalendarSubject.OWNER_AGENT.equals(ownerKind)
                ? ensureAgentDefault(ownerPrincipalId) : ensureHumanDefault(ownerPrincipalId);
    }

    /**
     * The event's time owner stays the calendar's human owner. A member writing through
     * {@code writeEvents=true} must not turn the row into their own calendar row.
     */
    public UUID ownerUserIdOf(CalendarSubject calendar, UUID fallback) {
        if (CalendarSubject.OWNER_HUMAN.equals(calendar.getOwnerPrincipalKind())) {
            return calendar.getOwnerPrincipalId();
        }
        return principals.find(calendar.getOwnerPrincipalId())
                .map(CalendarAgentLookup.AgentRef::ownerUserId)
                .orElse(fallback);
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

    /** Creating a human or Agent calendar always gives it the caller's workspace sharing scope. */
    public UUID defaultWorkspaceScope(UUID ownerPrincipalId) {
        return calendars.findByOwnerPrincipalKindAndOwnerPrincipalId(
                        CalendarSubject.OWNER_HUMAN, ownerPrincipalId).stream()
                .findFirst()
                .map(CalendarSubject::getWorkspaceId)
                .orElse(null);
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
            workspaces.requireAccessible(workspaceId, actorId);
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

    @Transactional
    public CalendarSubject.CalendarView updateCalendar(UUID actorId, UUID calendarId,
                                                      String name, String timezoneValue,
                                                      CalendarVisibility.Settings defaults) {
        CalendarSubject row = calendars.findById(calendarId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "CALENDAR_NOT_FOUND", "Calendar not found"));
        CalendarAccess.Decision decision = access.resolve(actorId, row, null, null);
        if (!decision.canManage()) {
            throw forbidden("Only a calendar manager may change name, timezone or visibility");
        }
        if (name != null) {
            row.setName(requiredText(name, 200, "name"));
        }
        if (timezoneValue != null) {
            row.setTimezone(timezone(timezoneValue));
        }
        if (defaults != null) {
            row.setVisibilityDefault(CalendarVisibility.toJson(objectMapper,
                    CalendarVisibility.normalizeDefault(defaults)));
        }
        calendars.saveAndFlush(row);
        calendarAudit.calendarUpdated(actorId, row);
        CalendarAccess.Decision fresh = access.resolve(actorId, row, null, null);
        return row.toView(fresh.effective(),
                fresh.group().name().toLowerCase(java.util.Locale.ROOT),
                fresh.detailsVisible(), fresh.canWriteEvents(), fresh.canManage(),
                fresh.canCancel(),
                CalendarVisibility.fromJson(objectMapper, row.getVisibilityDefault()));
    }

    /**
     * A busy block is readable only when the caller can see the event's time on its own
     * calendar. Owner-only calendars therefore contribute no block to workspace members.
     */
    public boolean busyVisible(UUID actor, CalendarEvent row) {
        CalendarSubject calendar = calendars.findById(row.getCalendarId()).orElse(null);
        if (calendar == null) {
            return false;
        }
        CalendarVisibility.Override override = CalendarVisibility.fromOverrideJson(
                objectMapper, row.getVisibilityOverride());
        try {
            CalendarAccess.Decision decision = access.resolve(actor, calendar, override, null);
            return CalendarVisibility.project(decision.effective(),
                    decision.owner() || decision.breakGlass()).timeVisible();
        } catch (CpApiException denied) {
            if (denied.getStatus() == HttpStatus.FORBIDDEN) {
                return false;
            }
            throw denied;
        }
    }

    /** The subject partition that owns this occurrence's body. */
    public static UUID partitionUserId(CalendarEvent row) {
        return row.getSubjectUserId() == null ? row.getOwnerUserId() : row.getSubjectUserId();
    }

    /** True when the actor may change this occurrence without a second gate. */
    public static boolean ownsPartition(UUID actor, CalendarEvent row) {
        return row.getSubjectUserId() == null && row.getOwnerUserId().equals(actor);
    }

    /** A subject row belongs only to its subject; no owner or calendar manager may act on it. */
    public static boolean subjectPartitionOwned(UUID actor, CalendarEvent row) {
        return row.getSubjectUserId() == null || row.getSubjectUserId().equals(actor);
    }

    /** One durable calendar-event audit row; the optional subject is the acting user. */
    public static void recordEventAudit(AuditLogger audit, UUID actor, CalendarEvent row,
                                        String action) {
        String workspaceId = row.getWorkspaceId() == null ? null
                : row.getWorkspaceId().toString();
        String detail = "occurrenceKey=" + AuditLogger.escapeField(row.getOccurrenceKey())
                + ";view=" + row.getViewKind() + ";status=" + row.getStatus();
        audit.recordDurableChange(actor.toString(), workspaceId, action,
                "calendar_event", row.getId().toString(), detail, row.getSubjectUserId());
    }

    /** Applies calendar write/cancel management when the row is not in the actor's partition. */
    public CalendarEvent requireManagement(UUID actor, CalendarEvent row, boolean cancellation) {
        CalendarSubject calendar = calendars.findById(row.getCalendarId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "CALENDAR_DATA_INVALID", "Calendar row is missing"));
        CalendarVisibility.Override override = CalendarVisibility.fromOverrideJson(
                objectMapper, row.getVisibilityOverride());
        CalendarAccess.Decision decision = access.resolve(actor, calendar, override, null);
        if (!(cancellation ? decision.canCancel() : decision.canWriteEvents())) {
            throw forbidden("This calendar does not allow the caller to change events");
        }
        return row;
    }

    public EventView project(UUID actor, CalendarEvent row, String reason) {
        requireStoredActualSource(row.getActualSource());
        CalendarSubject calendar = calendars.findById(row.getCalendarId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "CALENDAR_DATA_INVALID", "Calendar row is missing"));
        CalendarVisibility.Override override = CalendarVisibility.fromOverrideJson(
                objectMapper, row.getVisibilityOverride());
        CalendarAccess.Decision decision = access.resolve(actor, calendar, override, reason);
        ProjectionAccess granted = subjectMetadataProjection(actor, row, decision);
        if (granted.masked()) {
            return maskedView(row, decision, granted.reason());
        }
        if (granted.hidden()) {
            return null;
        }
        return visibleView(row, decision);
    }

    /**
     * task-2001 single-resource read: metadata visibility is checked first, then the body goes
     * through the disclosure port, which writes exactly one audit row and one notice before the
     * supplier runs. This is the only calendar path that may cross another subject partition with
     * the four-tier policy; list projection above stays metadata-only.
     */
    public EventView projectSingle(UUID actor, CalendarEvent row, String reason) {
        requireStoredActualSource(row.getActualSource());
        CalendarSubject calendar = calendars.findById(row.getCalendarId())
                .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "CALENDAR_DATA_INVALID", "Calendar row is missing"));
        CalendarVisibility.Override override = CalendarVisibility.fromOverrideJson(
                objectMapper, row.getVisibilityOverride());
        CalendarAccess.Decision decision = access.resolve(actor, calendar, override, reason);
        UUID subject = row.getSubjectUserId();
        if (subject == null || subject.equals(actor) || decision.breakGlass()) {
            return visibleView(row, decision);
        }
        if (!decision.owner()) {
            return null;
        }
        UUID agentPrincipalId = row.getCreatedByAgentPrincipalId();
        if (agentPrincipalId == null) {
            return maskedView(row, decision, "subject_partition_masked");
        }
        CalendarAgentLookup.AgentRef author = principals.find(agentPrincipalId).orElse(null);
        if (author == null || author.ownerUserId() == null) {
            return maskedView(row, decision, "subject_partition_masked");
        }
        String eventId = row.getId().toString();
        if (!ownerDisclosure.mayListOwnerMetadata(author.ownerUserId(), agentPrincipalId,
                subject, eventId)) {
            return null;
        }
        CalendarOwnerDisclosure.OwnerContentRead<EventView> read =
                ownerDisclosure.readOwnerContent(author.ownerUserId(), agentPrincipalId, subject,
                        eventId, reason, author.contentVisibilityPolicy(),
                        () -> visibleView(row, decision));
        if (read == null || read.masked()) {
            String maskedReason = read == null ? "subject_partition_masked" : read.maskedReason();
            return maskedView(row, decision, maskedReason);
        }
        return read.content() == null
                ? maskedView(row, decision, "subject_partition_masked")
                : read.content();
    }

    private EventView visibleView(CalendarEvent row, CalendarAccess.Decision decision) {
        CalendarVisibility.Projection projection = CalendarVisibility.project(
                decision.effective(), decision.owner() || decision.breakGlass());
        if (!projection.eventRowVisible()) {
            return null;
        }
        List<ParticipantRef> participants = readList(objectMapper, row.getParticipants(),
                new TypeReference<List<ParticipantRef>>() { });
        List<EventRef> refs = readList(objectMapper, row.getRefs(),
                new TypeReference<List<EventRef>>() { });
        return row.toView(
                projection.titleVisible() ? row.getTitle() : null,
                projection.descriptionVisible() ? row.getDescription() : null,
                projection.participantsVisible() ? participants : List.of(),
                projection.refsVisible() ? refs : List.of(),
                projection.titleVisible() ? row.getScheduledTaskId() : null,
                projection.titleVisible() ? row.getLinkedRunId() : null,
                projection.conclusionVisible() ? row.getConclusion() : null,
                projection.titleVisible() && row.isPreparationEnabled(),
                projection.provenanceVisible() ? row.getActualSource() : null,
                projection.provenanceVisible() ? row.getConfirmedAt() : null,
                projection.masked(), projection.masked() ? "visibility_masked" : null,
                decision.effective());
    }

    private EventView maskedView(CalendarEvent row, CalendarAccess.Decision decision,
                                 String maskedReason) {
        return row.toView(
                null, null, List.of(), List.of(), null, null, null, false, null, null,
                true, maskedReason, decision.effective());
    }

    /**
     * D-2005/D-2007: a row parked in another human's subject partition is never "owner visible"
     * just because the viewer owns the Agent. The row stays listed (a calendar is not supposed to
     * silently shrink), but its body is metadata unless the Agent's four-tier policy lets this
     * Owner read it. The subject itself and any non-Owner/other member do not see the row at all.
     */
    private ProjectionAccess subjectMetadataProjection(UUID actor, CalendarEvent row,
                                                       CalendarAccess.Decision decision) {
        UUID subject = row.getSubjectUserId();
        if (subject == null || subject.equals(actor)) {
            return ProjectionAccess.visible();
        }
        if (decision.breakGlass()) {
            // Break-glass is a different, already-audited door: CalendarAccess writes one
            // `calendar_owner_break_glass_read` row before it returns, and the caller is an
            // instance administrator rather than the Agent Owner, so it cannot - and must not -
            // pass the Owner consent guard. One audited read, one disclosure.
            return ProjectionAccess.visible();
        }
        if (!decision.owner()) {
            return ProjectionAccess.hiddenSubject();
        }
        UUID agentPrincipalId = row.getCreatedByAgentPrincipalId();
        if (agentPrincipalId == null) {
            return ProjectionAccess.masked("subject_partition_masked");
        }
        CalendarAgentLookup.AgentRef author = principals.find(agentPrincipalId).orElse(null);
        if (author == null || author.ownerUserId() == null) {
            return ProjectionAccess.masked("subject_partition_masked");
        }
        String eventId = row.getId().toString();
        boolean listed = ownerDisclosure.mayListOwnerMetadata(author.ownerUserId(),
                agentPrincipalId, subject, eventId);
        if (!listed) {
            return ProjectionAccess.hiddenSubject();
        }
        return ProjectionAccess.masked("subject_partition_masked");
    }

    private record ProjectionAccess(boolean masked, boolean hidden, String reason) {

        static ProjectionAccess visible() {
            return new ProjectionAccess(false, false, null);
        }

        static ProjectionAccess masked(String maskedReason) {
            return new ProjectionAccess(true, false, maskedReason);
        }

        static ProjectionAccess hiddenSubject() {
            return new ProjectionAccess(false, true, null);
        }
    }

    /**
     * The visible calendar list. Owners, workspace members and organization audiences all come
     * through the same {@link CalendarAccess#resolveListed} gate, so a calendar without a
     * matching audience is simply absent rather than returned with an empty projection.
     */
    @Transactional(readOnly = true)
    public List<CalendarSubject.CalendarView> listCalendars(UUID actor) {
        List<CalendarSubject> rows = calendars.findByStatusOrderByCreatedAtAsc(
                CalendarSubject.STATUS_ACTIVE);
        List<CalendarSubject.CalendarView> visible = new java.util.ArrayList<>();
        for (CalendarSubject calendar : rows) {
            CalendarAccess.Decision decision = access.resolveListed(actor, calendar);
            if (decision == null) {
                continue;
            }
            CalendarVisibility.Settings defaults = CalendarVisibility.fromJson(
                    objectMapper, calendar.getVisibilityDefault());
            visible.add(calendar.toView(decision.effective(),
                    decision.group().name().toLowerCase(java.util.Locale.ROOT),
                    decision.detailsVisible(), decision.canWriteEvents(),
                    decision.canManage(), decision.canCancel(), defaults));
        }
        return visible;
    }

    private CalendarSubject saveDefault(String ownerKind, UUID ownerId) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(ownerKind);
        row.setOwnerPrincipalId(ownerId);
        String fallback = ownerId.toString().substring(0, 8);
        String displayName = displayNames == null ? null
                : displayNames.find(ownerKind, ownerId).orElse(null);
        row.setName((displayName == null || displayName.isBlank() ? fallback : displayName)
                + " 的日历");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(objectMapper,
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return calendars.saveAndFlush(row);
    }

}
