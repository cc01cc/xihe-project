package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.calendar.CalendarReminderProjectionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.BusyBlock;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.BusyView;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.EventRef;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.entity.CalendarEvent.ParticipantRef;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.badRequest;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.conflict;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.dataInvalid;
import static com.cc01cc.p.xihe.cp.calendar.CalendarApiErrors.forbidden;

@Service
public class CalendarService {
    private static final Set<String> VIEWS = Set.of(CalendarEvent.VIEW_SCHEDULE,
            CalendarEvent.VIEW_ACTUAL);
    private static final Set<String> AVAILABILITIES = Set.of(
            CalendarEvent.AVAILABILITY_FREE, CalendarEvent.AVAILABILITY_BUSY,
            CalendarEvent.AVAILABILITY_TENTATIVE);
    private static final Set<String> DISTURBANCES = Set.of(
            CalendarEvent.DISTURBANCE_SILENT, CalendarEvent.DISTURBANCE_ASYNC,
            CalendarEvent.DISTURBANCE_URGENT, CalendarEvent.DISTURBANCE_LIVE);
    private static final Set<String> QUESTION_POLICIES = Set.of(
            CalendarEvent.AGENT_QUESTIONS_ALLOWED, CalendarEvent.AGENT_QUESTIONS_ASYNC_ONLY,
            CalendarEvent.AGENT_QUESTIONS_BLOCKED);
    private static final Set<String> VISIBILITIES = Set.of(
            CalendarEvent.VISIBILITY_PRIVATE, CalendarEvent.VISIBILITY_WORKSPACE);
    private static final Set<String> REF_TYPES = Set.of(
            "task", "session", "run", "calendar", "announcement", "decision",
            "commit", "file", "scheduled_task");
    private static final Set<String> PARTICIPANT_TYPES = Set.of("human", "agent");
    private static final Duration MAX_WINDOW = Duration.ofDays(366);
    private record Window(Instant from, Instant to) { }
    private final CalendarEventRepository events;
    private final WorkspaceService workspaces;
    private final ChatRunRepository runs;
    private final AgentPrincipalRepository principals;
    private final WorkspaceAgentRepository workspaceAgents;
    private final ObjectMapper objectMapper;
    private final AuditLogger audit;
    private final CalendarReminderProjectionService reminders;
    public CalendarService(CalendarEventRepository events, WorkspaceService workspaces,
                           ChatRunRepository runs, AgentPrincipalRepository principals,
                           WorkspaceAgentRepository workspaceAgents, ObjectMapper objectMapper,
                           AuditLogger audit,
                           CalendarReminderProjectionService reminders) {
        this.events = events;
        this.workspaces = workspaces;
        this.runs = runs;
        this.principals = principals;
        this.workspaceAgents = workspaceAgents;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.reminders = reminders;
    }
    @Transactional(readOnly = true)
    public List<EventView> listMine(String userId, UUID workspaceId, String view,
                                    Instant from, Instant to) {
        UUID owner = requireUser(userId);
        String eventView = requireEnum(view, VIEWS, "view");
        Window window = window(eventView, from, to);
        if (workspaceId != null) {
            requireWorkspace(owner, workspaceId);
        }
        List<CalendarEvent> rows = workspaceId == null
                ? events.findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        owner, eventView, window.to(), window.from())
                : events
                        .findByOwnerUserIdAndWorkspaceIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                                owner, workspaceId, eventView, window.to(), window.from());
        return rows.stream().map(this::view).toList();
    }
    @Transactional
    public EventView createHuman(String userId, UUID workspaceId, EventInput input) {
        UUID owner = requireUser(userId);
        CalendarEvent row = baseRow(owner, workspaceId, input,
                CalendarEvent.CREATOR_HUMAN, owner, null);
        if (CalendarEvent.VIEW_ACTUAL.equals(row.getViewKind())) {
            row.setStatus(CalendarEvent.STATUS_CONFIRMED);
            row.setActualSource(CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED);
            row.setConfirmedByUserId(owner);
            row.setConfirmedAt(Instant.now());
            row.setPreparationEnabled(false);
        } else {
            row.setStatus(CalendarEvent.STATUS_ACCEPTED);
        }
        saveNew(row);
        reminders.arm(row);
        recordAudit(owner, row, "calendar_event_create");
        return view(row);
    }
    @Transactional
    public EventView proposeForAgent(UUID agentPrincipalId, UUID requestedOwnerUserId,
                                     UUID workspaceId, EventInput input) {
        if (workspaceId == null) {
            throw badRequest("CALENDAR_AGENT_WORKSPACE_REQUIRED",
                    "Agent proposals require workspaceId");
        }
        AgentPrincipal principal = principals.findById(agentPrincipalId)
                .filter(row -> row.getDisabledAt() == null)
                .orElseThrow(() -> forbidden("Agent principal is unavailable"));
        UUID owner;
        try {
            owner = UUID.fromString(principal.getCreatedByUserId());
        } catch (RuntimeException invalid) {
            throw forbidden("Agent principal has no resolvable human owner");
        }
        if (requestedOwnerUserId != null && !requestedOwnerUserId.equals(owner)) {
            throw forbidden("Agent may only propose for its owner");
        }
        if (workspaceAgents.findById(new WorkspaceAgentId(agentPrincipalId, workspaceId))
                .isEmpty()) {
            throw forbidden("Agent principal is not bound to this workspace");
        }
        requireWorkspace(owner, workspaceId);
        if (input != null && CalendarEvent.VIEW_ACTUAL.equals(input.view())) {
            throw badRequest("CALENDAR_AGENT_ACTUAL_FORBIDDEN",
                    "Agent observations cannot be human-confirmed actuals");
        }
        CalendarEvent row = baseRow(owner, workspaceId, input,
                CalendarEvent.CREATOR_AGENT, null, agentPrincipalId);
        row.setStatus(CalendarEvent.STATUS_PROPOSED);
        saveNew(row);
        recordAudit(owner, row, "calendar_event_agent_proposal");
        return view(row);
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
        reminders.reschedule(fresh);
        recordAudit(owner, fresh, "calendar_event_reschedule");
        return view(fresh);
    }
    @Transactional(readOnly = true)
    public BusyView teamBusy(String userId, UUID workspaceId, Instant from, Instant to) {
        UUID actor = requireUser(userId);
        requireWorkspace(actor, workspaceId);
        Window window = window(CalendarEvent.VIEW_SCHEDULE, from, to);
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
                CalendarEvent.STATUS_PROPOSED,
                toStatus, "calendar_event_" + toStatus);
        CalendarEvent fresh = loadOwned(owner, eventId);
        if (CalendarEvent.STATUS_ACCEPTED.equals(toStatus)) {
            reminders.arm(fresh);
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
        return view(fresh);
    }
    private CalendarEvent baseRow(UUID owner, UUID workspaceId, EventInput input,
                                  String creatorType, UUID createdByUserId,
                                  UUID createdByAgentPrincipalId) {
        if (input == null) {
            throw badRequest("INVALID_REQUEST", "request body is required");
        }
        String eventView = requireEnum(input.view(), VIEWS, "view");
        if (workspaceId != null) {
            requireWorkspace(owner, workspaceId);
        }
        if (workspaceId == null
                && CalendarEvent.VISIBILITY_WORKSPACE.equals(input.visibility())) {
            throw badRequest("CALENDAR_WORKSPACE_REQUIRED",
                    "workspace visibility requires workspaceId");
        }
        String title = requiredText(input.title(), 200, "title");
        String description = optionalText(input.description(), 20_000, "description");
        requireTime(input.startsAt(), input.endsAt());
        String conclusion = optionalText(input.conclusion(), 20_000, "conclusion");
        UUID linkedRunId = validateLinkedRun(owner, workspaceId, input.linkedRunId());
        UUID scheduledTaskId = input.scheduledTaskId();
        if (scheduledTaskId != null && !events.existsScheduledTaskOwnedBy(
                scheduledTaskId, owner, workspaceId)) {
            throw badRequest("CALENDAR_SCHEDULED_TASK_NOT_FOUND", "scheduledTaskId is not owned");
        }
        if (CalendarEvent.VIEW_SCHEDULE.equals(eventView)) {
            if (input.linkedRunId() != null || conclusion != null) {
                throw badRequest("CALENDAR_INVALID_SCHEDULE_FIELDS",
                        "linkedRunId and conclusion belong to the actual view");
            }
        } else if (conclusion == null) {
            throw badRequest("CALENDAR_ACTUAL_CONCLUSION_REQUIRED",
                    "actual events require a conclusion");
        }
        CalendarEvent row = CalendarEvent.create();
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
        row.setAvailability(requireEnum(input.availability(), AVAILABILITIES, "availability"));
        row.setDisturbance(requireEnum(input.disturbance(), DISTURBANCES, "disturbance"));
        row.setAgentQuestionPolicy(requireEnum(
                input.agentQuestionPolicy(), QUESTION_POLICIES, "agentQuestionPolicy"));
        row.setVisibility(requireEnum(input.visibility(), VISIBILITIES, "visibility"));
        row.setOccurrenceKey(occurrenceKey(input.occurrenceKey(), row.getId(), eventView));
        row.setParticipants(writeJson(normalizeParticipants(owner, input.participants())));
        row.setRefs(writeJson(normalizeRefs(input.refs())));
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
        ChatRun run = runs.findById(linkedRunId)
                .orElseThrow(() -> badRequest("CALENDAR_RUN_NOT_FOUND",
                        "linkedRunId does not exist"));
        if (!owner.toString().equals(run.getUserId())) {
            throw forbidden("linkedRunId belongs to another user");
        }
        if (workspaceId != null && !workspaceId.toString().equals(run.getWorkspaceId())) {
            throw badRequest("CALENDAR_RUN_WORKSPACE_MISMATCH",
                    "linkedRunId belongs to another workspace");
        }
        return linkedRunId;
    }
    private List<ParticipantRef> normalizeParticipants(UUID owner,
                                                       List<ParticipantRef> input) {
        LinkedHashMap<String, ParticipantRef> rows = new LinkedHashMap<>();
        rows.put("human:" + owner, new ParticipantRef("human", owner.toString(), "owner"));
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
    private List<EventRef> normalizeRefs(List<EventRef> input) {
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
    private EventView view(CalendarEvent row) {
        return row.toView(
                readList(row.getParticipants(), new TypeReference<List<ParticipantRef>>() { }),
                readList(row.getRefs(), new TypeReference<List<EventRef>>() { }));
    }
    private CalendarEvent loadOwned(UUID owner, UUID eventId) {
        return events.findByIdAndOwnerUserId(eventId, owner)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "CALENDAR_EVENT_NOT_FOUND", "Calendar event not found"));
    }
    private void requireWorkspace(UUID userId, UUID workspaceId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
    }
    private static UUID requireUser(String userId) {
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
    private static String requireEnum(String value, Set<String> allowed, String field) {
        if (value == null || !allowed.contains(value)) {
            throw badRequest("CALENDAR_INVALID_" + field.toUpperCase(),
                    field + " must be one of " + allowed);
        }
        return value;
    }
    private static String requiredText(String value, int max, String field) {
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
    private static String optionalText(String value, int max, String field) {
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
    private static void requireTime(Instant startsAt, Instant endsAt) {
        if (startsAt == null || endsAt == null || !startsAt.isBefore(endsAt)) {
            throw badRequest("CALENDAR_INVALID_TIME", "startsAt must be before endsAt");
        }
    }
    private static String timezone(String value) {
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

    private static String occurrenceKey(String value, UUID id, String eventView) {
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

    private static Window window(String view, Instant from, Instant to) {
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

    private static void requireSchedule(CalendarEvent row, String action) {
        if (!CalendarEvent.VIEW_SCHEDULE.equals(row.getViewKind())) {
            throw conflict("Calendar actuals cannot " + action);
        }
    }

    private JsonNode writeJson(Object value) {
        try {
            return objectMapper.valueToTree(value);
        } catch (RuntimeException invalid) {
            throw dataInvalid(invalid);
        }
    }
    private <T> List<T> readList(JsonNode node, TypeReference<List<T>> type) {
        if (node == null || node.isEmpty()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(node, type);
        } catch (RuntimeException invalid) {
            throw dataInvalid(invalid);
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
