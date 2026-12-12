package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.function.BiConsumer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class ScheduledTaskApiService {
    public static final int WORKSPACE_LIMIT = 50;
    public static final int PRINCIPAL_LIMIT = 10;
    public static final Duration DELAY_TTL = Duration.ofDays(7);
    public static final int LIST_PROMPT_MAX = 120;
    public static final int LIST_DEFAULT_SIZE = 100;
    public static final int LIST_MAX_SIZE = 200;
    public static final int PROMPT_SUMMARY_MAX = 80;
    private static final Logger logger = LoggerFactory.getLogger(ScheduledTaskApiService.class);
    static final List<String> ACTIVE_STATUSES = List.of(
            ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING, ScheduledTask.STATUS_MISSED);
    private static final List<String> RERUN_STATUSES = List.of(
            ScheduledTask.STATUS_MISSED, ScheduledTask.STATUS_EXPIRED);
    private static final List<String> POSTPONE_STATUSES = List.of(
            ScheduledTask.STATUS_MISSED, ScheduledTask.STATUS_EXPIRED, ScheduledTask.STATUS_SCHEDULED);
    private static final List<String> REMOVE_STATUSES = List.of(
            ScheduledTask.STATUS_MISSED, ScheduledTask.STATUS_EXPIRED);
    private static final String POLICY_TOOL_CREATE = "scheduled_task.create";
    private static final String POLICY_TOOL_DISPOSE = "scheduled_task.dispose";
    private static final String ACTOR_HUMAN = "human";
    private static final String ACTOR_AGENT = "agent";
    private static final String DEFAULT_TIMEZONE = "UTC";
    private final ScheduledTaskRepository scheduledTaskRepository;
    private final BiConsumer<ScheduledTask, String> rerunPublisher;
    private final WorkspaceService workspaceService;
    private final SessionService sessionService;
    private final GrantIntersectionEvaluator evaluator;
    private final AuthorizationGrantRepository grantRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final UserRepository userRepository;
    private final AuditLogger auditLogger;
    private final WorkspaceEventManager workspaceEventManager;
    private final SessionParticipantRepository sessionParticipants;
    private final com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants;
    private final ScheduledTaskContracts contracts;
    private final ScheduledTaskCursorCodec cursorCodec;
    private final WorkspaceMembershipService workspaceMembershipService;
    @Autowired
    public ScheduledTaskApiService(ScheduledTaskRepository scheduledTaskRepository,
                                   TriggerScheduleOccurrenceService occurrences,
                                   WorkspaceService workspaceService,
                                   SessionService sessionService,
                                   GrantIntersectionEvaluator evaluator,
                                   AuthorizationGrantRepository grantRepository,
                                   AgentPrincipalRepository agentPrincipalRepository,
                                   WorkspaceAgentRepository workspaceAgentRepository,
                                   UserRepository userRepository,
                                   AuditLogger auditLogger,
                                   WorkspaceEventManager workspaceEventManager,
                                   SessionParticipantRepository sessionParticipants,
                                   com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants,
                                   ScheduledTaskContracts contracts,
                                   ScheduledTaskCursorCodec cursorCodec,
                                   WorkspaceMembershipService workspaceMembershipService) {
        this(scheduledTaskRepository, (task, key) -> occurrences.dispatchRerun(task, key),
                workspaceService, sessionService,
                evaluator, grantRepository, agentPrincipalRepository, workspaceAgentRepository,
                userRepository, auditLogger, workspaceEventManager, sessionParticipants,
                orgUnitGrants, contracts, cursorCodec, workspaceMembershipService);
    }
    private ScheduledTaskApiService(ScheduledTaskRepository scheduledTaskRepository,
                                    BiConsumer<ScheduledTask, String> rerunPublisher,
                                    WorkspaceService workspaceService,
                                    SessionService sessionService,
                                    GrantIntersectionEvaluator evaluator,
                                    AuthorizationGrantRepository grantRepository,
                                    AgentPrincipalRepository agentPrincipalRepository,
                                    WorkspaceAgentRepository workspaceAgentRepository,
                                    UserRepository userRepository,
                                    AuditLogger auditLogger,
                                    WorkspaceEventManager workspaceEventManager,
                                    SessionParticipantRepository sessionParticipants,
                                    com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants,
                                    ScheduledTaskContracts contracts,
                                    ScheduledTaskCursorCodec cursorCodec,
                                    WorkspaceMembershipService workspaceMembershipService) {
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.rerunPublisher = rerunPublisher;
        this.workspaceService = workspaceService;
        this.sessionService = sessionService;
        this.evaluator = evaluator;
        this.grantRepository = grantRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.userRepository = userRepository;
        this.auditLogger = auditLogger;
        this.workspaceEventManager = workspaceEventManager;
        this.sessionParticipants = sessionParticipants;
        this.orgUnitGrants = orgUnitGrants;
        this.contracts = contracts;
        this.cursorCodec = cursorCodec;
        this.workspaceMembershipService = workspaceMembershipService;
    }
    public record CreatedBy(String name, String type) {}
    public record TaskView(String id, String triggerKind, String cronExpr, String timezone,
                           String targetKind, String targetSessionId, String prompt, String status,
                           String nextFireAt, String expiresAt, int missedCount, String lastMissedAt,
                           String missedReason, String lastRunId, CreatedBy createdBy,
                           String createdAt, String updatedAt) {}
    public record ListPage(String workspaceId, int page, int size, List<TaskView> tasks) {}
    public record AutomationRow(String workspaceId, String origin, TaskView task) {
    }
    public record AggregatePage(int size, boolean hasMore, String nextCursor,
            List<AutomationRow> tasks) {
    }
    public record SessionPage(String sessionId, int size, boolean hasMore, String nextCursor,
            List<AutomationRow> tasks) {}
    public record DisposeResult(String taskId, String status, boolean changed, TaskView task) {}
    public record CreateRequest(String triggerKind, String cronExpr, String timezone,
                                String targetKind, String targetSessionId, String prompt,
                                tools.jackson.databind.JsonNode payload, String at, String agentPrincipalId,
                                Integer intervalSeconds) {}
    public record DisposeRequest(String agentPrincipalId) {}
    public record PostponeRequest(String at, String agentPrincipalId) {}
    private record Creator(UUID userId, UUID agentPrincipalId, String actorType) {}
    public ListPage list(String workspaceId, String userId, int page, int size) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), LIST_MAX_SIZE);
        List<ScheduledTask> tasks =
                scheduledTaskRepository.findByWorkspaceIdAndOriginOrderByCreatedAtDescIdDesc(
                        UUID.fromString(workspaceId), ScheduledTask.ORIGIN_USER,
                        PageRequest.of(safePage, safeSize));
        List<TaskView> items = tasks.stream()
                .map(task -> toView(task, true))
                .toList();
        return new ListPage(workspaceId, safePage, safeSize, items);
    }
    public TaskView detail(String workspaceId, String userId, String taskId) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        return toView(requireTask(workspaceId, taskId), false);
    }
    public AggregatePage listAggregated(String userId, int size, String cursor) {
        int safeSize = safeSize(size);
        List<UUID> visible = visibleWorkspaceIds(userId);
        if (visible.isEmpty()) {
            return new AggregatePage(safeSize, false, null, List.of());
        }
        ScheduledTaskCursorCodec.Position position = decodeCursor(cursor,
                ScheduledTaskCursorCodec.SCOPE_AGGREGATE, userId.trim());
        Pageable limit = PageRequest.of(0, safeSize + 1);
        List<ScheduledTask> rows = position == null
                ? scheduledTaskRepository.findByWorkspaceIdInAndOriginOrderByCreatedAtDescIdDesc(
                        visible, ScheduledTask.ORIGIN_USER, limit)
                : scheduledTaskRepository.findWorkspacesPageBefore(visible,
                        ScheduledTask.ORIGIN_USER, position.lastCreatedAt(), position.lastId(), limit);
        Paged paged = paged(ScheduledTaskCursorCodec.SCOPE_AGGREGATE, userId.trim(), safeSize, rows);
        return new AggregatePage(safeSize, paged.hasMore(), paged.nextCursor(), paged.tasks());
    }
    public SessionPage listBySession(String sessionId, String userId, String workspaceId, int size,
                                     String cursor) {
        Session session = sessionService.requireReadable(sessionId, userId, workspaceId);
        int safeSize = safeSize(size);
        String binding = session.getId().toString();
        ScheduledTaskCursorCodec.Position position = decodeCursor(cursor,
                ScheduledTaskCursorCodec.SCOPE_SESSION, binding);
        Pageable limit = PageRequest.of(0, safeSize + 1);
        List<ScheduledTask> rows = position == null
                ? scheduledTaskRepository.findByTargetSessionIdOrderByCreatedAtDescIdDesc(
                        session.getId(), limit)
                : scheduledTaskRepository.findTargetSessionPageBefore(session.getId(),
                        position.lastCreatedAt(), position.lastId(), limit);
        Paged paged = paged(ScheduledTaskCursorCodec.SCOPE_SESSION, binding, safeSize, rows);
        return new SessionPage(binding, safeSize, paged.hasMore(), paged.nextCursor(),
                paged.tasks());
    }
    private List<UUID> visibleWorkspaceIds(String userId) {
        UUID subject;
        try {
            subject = UUID.fromString(userId.trim());
        } catch (RuntimeException e) {
            return List.of();
        }
        Set<UUID> ids = new LinkedHashSet<>();
        for (WorkspaceMembershipService.WorkspaceRoleRef ref
                : workspaceMembershipService.workspaceRolesOf(subject)) {
            ids.add(ref.workspaceId());
        }
        return List.copyOf(ids);
    }
    private static int safeSize(int size) {
        return Math.min(Math.max(size, 1), LIST_MAX_SIZE);
    }
    private ScheduledTaskCursorCodec.Position decodeCursor(String cursor, String scope,
                                                           String binding) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        return cursorCodec.decode(cursor, scope, binding);
    }
    private record Paged(List<AutomationRow> tasks, boolean hasMore, String nextCursor) {}
    private Paged paged(String scope, String binding, int safeSize, List<ScheduledTask> rows) {
        boolean hasMore = rows.size() > safeSize;
        List<ScheduledTask> pageRows = hasMore ? rows.subList(0, safeSize) : rows;
        List<AutomationRow> items = new ArrayList<>(pageRows.size());
        for (ScheduledTask task : pageRows) {
            items.add(new AutomationRow(
                    task.getWorkspaceId() == null ? null : task.getWorkspaceId().toString(),
                    task.getOrigin(),
                    toView(task, PROMPT_SUMMARY_MAX)));
        }
        String nextCursor = null;
        if (hasMore && !pageRows.isEmpty()) {
            ScheduledTask last = pageRows.get(pageRows.size() - 1);
            if (last.getCreatedAt() != null) {
                nextCursor = cursorCodec.encode(new ScheduledTaskCursorCodec.Position(
                        ScheduledTaskCursorCodec.VERSION, scope, binding, last.getCreatedAt(),
                        last.getId()));
            }
        }
        return new Paged(items, hasMore, nextCursor);
    }
    public TaskView create(String workspaceId, String userId, CreateRequest request) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        if (request == null || request.triggerKind() == null || request.targetKind() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "triggerKind and targetKind are required");
        }
        String triggerKind = ScheduledTaskContracts.normalize(request.triggerKind());
        String targetKind = ScheduledTaskContracts.normalize(request.targetKind());
        ScheduledTaskContracts.TriggerRow trigger = contracts.requireTrigger(triggerKind);
        ScheduledTaskContracts.TargetRow target = contracts.requireTarget(targetKind);
        UUID userUuid = parseUuid(userId, "INVALID_ACTOR");
        UUID workspaceUuid = parseUuid(workspaceId, "INVALID_WORKSPACE");
        Creator creator = resolveCreator(userUuid, workspaceUuid, request.agentPrincipalId());
        requireActionPermission(creator, POLICY_TOOL_CREATE,
                ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK, workspaceUuid, userId);
        String timezone = request.timezone() == null || request.timezone().isBlank()
                ? DEFAULT_TIMEZONE : request.timezone().trim();
        ScheduledTaskContracts.requireTimezone(timezone);
        ScheduledTaskContracts.requireParams(trigger.requiredParams(), wirePresence(request));
        ScheduledTaskContracts.forbidParams(trigger.forbiddenParams(), wirePresence(request));
        ScheduledTaskContracts.requireParams(target.requiredParams(), wirePresence(request));
        ScheduledTaskContracts.forbidParams(target.forbiddenParams(), wirePresence(request));
        Instant now = Instant.now();
        ScheduledTaskContracts.TriggerResolution schedule = trigger.schedule().resolve(
                new ScheduledTaskContracts.TriggerInput(request.cronExpr(), timezone, request.at(),
                        request.intervalSeconds(), now));
        ScheduledTaskContracts.TargetResolution action = target.action().resolve(
                new ScheduledTaskContracts.TargetContext(domainPayload(request.payload()), request.targetSessionId(),
                        request.prompt(), targetSessionGate(creator, userId, workspaceId)));
        requireQuota(workspaceUuid, userUuid);
        ScheduledTask task = new ScheduledTask();
        task.setWorkspaceId(workspaceUuid);
        task.setUserId(userUuid);
        task.setAgentPrincipalId(creator.agentPrincipalId());
        task.setTriggerKind(triggerKind);
        task.setCronExpr(schedule.cronExpr());
        task.setIntervalSeconds(schedule.intervalSeconds());
        task.setTimezone(timezone);
        task.setTargetKind(targetKind);
        task.setTargetSessionId(action.targetSessionId());
        task.setPrompt(action.prompt());
        task.setPayload(action.payload());
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        task.setNextFireAt(schedule.nextFireAt());
        task.setExpiresAt(schedule.expiresAt());
        ScheduledTask saved = scheduledTaskRepository.save(task);
        workspaceEventManager.publishScheduledTasksChanged(workspaceId);
        audit(userId, workspaceId, "scheduled_task_created", saved, creator,
                "triggerKind=" + triggerKind + " targetKind=" + targetKind);
        return toView(saved, false);
    }
    public DisposeResult delete(String workspaceId, String userId, String taskId,
                                String agentPrincipalId) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        ScheduledTask task = requireTask(workspaceId, taskId);
        requireDisposePermission(task, userId, workspaceId, agentPrincipalId);
        String status = task.getStatus();
        if (ScheduledTask.STATUS_CANCELLED.equals(status)) {
            return new DisposeResult(task.getId().toString(), status, false, toView(task, false));
        }
        if (!ScheduledTask.STATUS_SCHEDULED.equals(status)) {
            throw stateConflict(task, "DELETE only cancels scheduled tasks; use /remove for missed or expired");
        }
        int updated = scheduledTaskRepository.markCancelled(task.getId(),
                List.of(ScheduledTask.STATUS_SCHEDULED), "user_delete");
        if (updated == 0) {
            throw stateConflict(task, "task state changed concurrently; reload and retry");
        }
        workspaceEventManager.publishScheduledTasksChanged(workspaceId);
        ScheduledTask fresh = reload(task.getId());
        audit(userId, workspaceId, "scheduled_task_cancelled", fresh,
                disposeCreator(userId, agentPrincipalId), "via=delete");
        return new DisposeResult(fresh.getId().toString(), fresh.getStatus(), true, toView(fresh, false));
    }
    public DisposeResult remove(String workspaceId, String userId, String taskId,
                                String agentPrincipalId) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        ScheduledTask task = requireTask(workspaceId, taskId);
        requireDisposePermission(task, userId, workspaceId, agentPrincipalId);
        String status = task.getStatus();
        if (ScheduledTask.STATUS_CANCELLED.equals(status)) {
            return new DisposeResult(task.getId().toString(), status, false, toView(task, false));
        }
        if (!REMOVE_STATUSES.contains(status)) {
            throw stateConflict(task, "remove accepts missed or expired tasks only");
        }
        int updated = scheduledTaskRepository.markCancelled(task.getId(), REMOVE_STATUSES, "user_remove");
        if (updated == 0) {
            throw stateConflict(task, "task state changed concurrently; reload and retry");
        }
        workspaceEventManager.publishScheduledTasksChanged(workspaceId);
        ScheduledTask fresh = reload(task.getId());
        audit(userId, workspaceId, "scheduled_task_removed", fresh,
                disposeCreator(userId, agentPrincipalId), "via=remove");
        return new DisposeResult(fresh.getId().toString(), fresh.getStatus(), true, toView(fresh, false));
    }
    @Transactional
    public TaskView rerun(String workspaceId, String userId, String taskId, String agentPrincipalId) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        ScheduledTask task = requireTask(workspaceId, taskId);
        requireDisposePermission(task, userId, workspaceId, agentPrincipalId);
        if (!RERUN_STATUSES.contains(task.getStatus())) {
            throw stateConflict(task, "rerun accepts missed or expired tasks only");
        }
        int claimed = scheduledTaskRepository.claimForRerun(task.getId(), RERUN_STATUSES);
        if (claimed == 0) {
            throw stateConflict(reload(task.getId()),
                    "task is not rerunnable anymore (already claimed or terminal)");
        }
        ScheduledTask firing = reload(task.getId());
        rerunPublisher.accept(firing,
                rerunIdempotencyKey(firing.getId(), firing.getNextFireAt()));
        ScheduledTask fresh = reload(task.getId());
        audit(userId, workspaceId, "scheduled_task_rerun", fresh,
                disposeCreator(userId, agentPrincipalId), "via=rerun");
        workspaceEventManager.publishScheduledTasksChanged(workspaceId);
        return toView(fresh, false);
    }
    static String rerunIdempotencyKey(UUID taskId, Instant fireAt) {
        return "sched:" + taskId + ":" + fireAt.toEpochMilli() + ":retry:" + UUID.randomUUID();
    }
    public TaskView postpone(String workspaceId, String userId, String taskId,
                             String at, String agentPrincipalId) {
        workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        Instant newFireAt = parseInstant(at, "at is required (ISO-8601 UTC)");
        if (!newFireAt.isAfter(Instant.now())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "postpone at must be a future instant");
        }
        ScheduledTask task = requireTask(workspaceId, taskId);
        requireDisposePermission(task, userId, workspaceId, agentPrincipalId);
        if (!POSTPONE_STATUSES.contains(task.getStatus())) {
            throw stateConflict(task, "postpone accepts missed, expired or scheduled tasks only");
        }
        if (ScheduledTask.TRIGGER_DELAY_ONCE.equals(task.getTriggerKind())
                && task.getExpiresAt() != null && newFireAt.isAfter(task.getExpiresAt())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "postpone beyond the delay_once expires_at is not allowed");
        }
        int updated = scheduledTaskRepository.postponeToScheduled(
                task.getId(), POSTPONE_STATUSES, newFireAt);
        if (updated == 0) {
            throw stateConflict(reload(task.getId()),
                    "task state changed concurrently; reload and retry");
        }
        workspaceEventManager.publishScheduledTasksChanged(workspaceId);
        ScheduledTask fresh = reload(task.getId());
        audit(userId, workspaceId, "scheduled_task_postponed", fresh,
                disposeCreator(userId, agentPrincipalId), "via=postpone");
        return toView(fresh, false);
    }
    private Creator resolveCreator(UUID userUuid, UUID workspaceUuid, String agentPrincipalId) {
        if (agentPrincipalId == null || agentPrincipalId.isBlank()) {
            return new Creator(userUuid, null, ACTOR_HUMAN);
        }
        UUID principalId = parseUuid(agentPrincipalId, "INVALID_AGENT_PRINCIPAL");
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Agent principal is disabled");
        }
        if (workspaceAgentRepository.findById(new WorkspaceAgentId(principalId, workspaceUuid)).isEmpty()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Agent principal is not bound to this Workspace");
        }
        return new Creator(userUuid, principalId, ACTOR_AGENT);
    }
    private void requireActionPermission(Creator creator, String policyTool, String actionClass,
                                         UUID workspaceId, String userId) {
        String subjectType = creator.agentPrincipalId() == null
                ? GrantPrincipalPathResolver.USER : GrantPrincipalPathResolver.AGENT_PRINCIPAL;
        UUID subjectId = creator.agentPrincipalId() == null ? creator.userId() : creator.agentPrincipalId();
        boolean allowed;
        try {
            var permissions = evaluator.union(orgUnitGrants.merge(grantRepository.findScopedGrants(subjectType,
                    subjectId, GrantSources.EVALUATION_SOURCES, workspaceId),
                    orgUnitGrants.forPrincipal(subjectType, subjectId)));
            PolicyRequest request = new PolicyRequest(policyTool, List.of(actionClass),
                    List.of(workspaceId.toString()), ToolShape.OPAQUE, userId,
                    workspaceId.toString(), null, null, null);
            allowed = evaluator.allows(request, List.of(permissions));
        } catch (RuntimeException e) {
            logger.error("[POLICY] event=scheduled_task_grant_evaluation_failed actor={} "
                    + "subjectType={} actionClass={} failureType={}", userId, subjectType, actionClass,
                    e.getClass().getSimpleName(), e);
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Scheduled task grant could not be verified");
        }
        if (!allowed) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    actionClass + " grant is required");
        }
    }
    private void requireDisposePermission(ScheduledTask task, String userId, String workspaceId,
                                          String agentPrincipalId) {
        if (task.getUserId() != null && task.getUserId().toString().equals(userId)) {
            return;
        }
        Creator actor = resolveCreator(UUID.fromString(userId),
                UUID.fromString(workspaceId), agentPrincipalId);
        requireActionPermission(actor, POLICY_TOOL_DISPOSE,
                ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK,
                UUID.fromString(workspaceId), userId);
    }
    private Creator disposeCreator(String userId, String agentPrincipalId) {
        if (agentPrincipalId == null || agentPrincipalId.isBlank()) {
            return new Creator(UUID.fromString(userId), null, ACTOR_HUMAN);
        }
        return new Creator(UUID.fromString(userId), UUID.fromString(agentPrincipalId), ACTOR_AGENT);
    }
    private void requireQuota(UUID workspaceUuid, UUID userUuid) {
        long workspaceCount = scheduledTaskRepository.countByWorkspaceIdAndStatusInAndOrigin(
                workspaceUuid, ACTIVE_STATUSES, ScheduledTask.ORIGIN_USER);
        if (workspaceCount >= WORKSPACE_LIMIT) {
            throw new CpApiException(HttpStatus.CONFLICT, "SCHEDULED_TASK_LIMIT",
                    "Workspace already has the maximum of " + WORKSPACE_LIMIT + " active scheduled tasks");
        }
        long principalCount =
                scheduledTaskRepository.countByWorkspaceIdAndUserIdAndStatusInAndOrigin(
                        workspaceUuid, userUuid, ACTIVE_STATUSES, ScheduledTask.ORIGIN_USER);
        if (principalCount >= PRINCIPAL_LIMIT) {
            throw new CpApiException(HttpStatus.CONFLICT, "SCHEDULED_TASK_PRINCIPAL_LIMIT",
                    "Principal already has the maximum of " + PRINCIPAL_LIMIT
                            + " active scheduled tasks in this Workspace");
        }
    }
    private static ScheduledTaskContracts.ParamPresence wirePresence(CreateRequest request) {
        return field -> switch (field) {
            case "cronExpr" -> isPresent(request.cronExpr());
            case "at" -> isPresent(request.at());
            case "timezone" -> isPresent(request.timezone());
            case "targetSessionId" -> isPresent(request.targetSessionId());
            case "prompt" -> isPresent(request.prompt());
            case "intervalSeconds" -> request.intervalSeconds() != null;
            case "payload" -> request.payload() != null && request.payload().isObject();
            default -> throw new IllegalStateException("undeclared wire field: " + field);
        };
    }
    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }
    private static JsonNode domainPayload(tools.jackson.databind.JsonNode wire) {
        return wire;
    }
    private ScheduledTaskContracts.SessionGate targetSessionGate(Creator creator, String userId,
                                                                String workspaceId) {
        return targetSessionId -> {
            UUID sessionId = parseUuid(targetSessionId, "INVALID_REQUEST");
            Session session = sessionService.requireCurrent(sessionId.toString(), userId, workspaceId);
            if (creator.agentPrincipalId() != null) {
                UUID targetPrincipalId = sessionParticipants.defaultToPrincipalId(session.getId())
                        .orElse(null);
                if (!creator.agentPrincipalId().equals(targetPrincipalId)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "session_wakeup target must be a Session of the creating agent principal");
                }
            }
            return sessionId;
        };
    }
    private static Instant parseInstant(String value, String detail) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
        }
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "at must be an ISO-8601 UTC instant, got: " + value);
        }
    }
    private ScheduledTask requireTask(String workspaceId, String taskId) {
        UUID id = parseUuid(taskId, "INVALID_REQUEST");
        ScheduledTask task = scheduledTaskRepository.findById(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SCHEDULED_TASK_NOT_FOUND", "Scheduled task not found"));
        if (!workspaceId.equals(task.getWorkspaceId().toString())) {
            throw new CpApiException(HttpStatus.NOT_FOUND,
                    "SCHEDULED_TASK_NOT_FOUND", "Scheduled task not found");
        }
        return task;
    }
    private ScheduledTask reload(UUID taskId) {
        return scheduledTaskRepository.findById(taskId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SCHEDULED_TASK_NOT_FOUND", "Scheduled task disappeared during disposition"));
    }
    private static CpApiException stateConflict(ScheduledTask task, String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "SCHEDULED_TASK_STATE",
                "Task is " + task.getStatus() + "; " + detail);
    }
    private static UUID parseUuid(String value, String code) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "a UUID value is required");
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "invalid UUID: " + value);
        }
    }
    private void audit(String actorUserId, String workspaceId, String action, ScheduledTask task,
                       Creator actor, String extra) {
        String detail = "action=" + action
                + " taskId=" + task.getId()
                + " status=" + task.getStatus()
                + " actorType=" + actor.actorType()
                + (actor.agentPrincipalId() == null ? "" : " agentPrincipalId=" + actor.agentPrincipalId())
                + " " + extra;
        auditLogger.recordDurableChange(actorUserId, workspaceId, action,
                "scheduled_task", task.getId().toString(), detail);
    }
    private TaskView toView(ScheduledTask task, boolean truncatePrompt) {
        return toView(task, truncatePrompt ? LIST_PROMPT_MAX : 0);
    }
    private TaskView toView(ScheduledTask task, int promptMax) {
        String prompt = task.getPrompt();
        if (promptMax > 0 && prompt != null && prompt.length() > promptMax) {
            prompt = prompt.substring(0, promptMax);
        }
        return new TaskView(
                task.getId().toString(),
                task.getTriggerKind(),
                task.getCronExpr(),
                task.getTimezone(),
                task.getTargetKind(),
                task.getTargetSessionId() == null ? null : task.getTargetSessionId().toString(),
                prompt,
                task.getStatus(),
                task.getNextFireAt() == null ? null : task.getNextFireAt().toString(),
                task.getExpiresAt() == null ? null : task.getExpiresAt().toString(),
                task.getMissedCount(),
                task.getLastMissedAt() == null ? null : task.getLastMissedAt().toString(),
                task.getMissedReason(),
                task.getLastRunId() == null ? null : task.getLastRunId().toString(),
                resolveCreatedBy(task),
                task.getCreatedAt() == null ? null : task.getCreatedAt().toString(),
                task.getUpdatedAt() == null ? null : task.getUpdatedAt().toString());
    }
    private CreatedBy resolveCreatedBy(ScheduledTask task) {
        UUID agentPrincipalId = task.getAgentPrincipalId();
        if (agentPrincipalId != null) {
            AgentPrincipal principal = agentPrincipalRepository.findById(agentPrincipalId)
                    .orElse(null);
            if (principal != null) {
                return new CreatedBy(principal.getName(), ACTOR_AGENT);
            }
        }
        UUID userId = task.getUserId();
        if (userId == null) {
            return new CreatedBy(null, ACTOR_HUMAN);
        }
        return userRepository.findById(userId)
                .map(user -> new CreatedBy(displayName(user), ACTOR_HUMAN))
                .orElseGet(() -> new CreatedBy(null, ACTOR_HUMAN));
    }
    private static String displayName(User user) {
        if (user.getName() != null && !user.getName().isBlank()) {
            return user.getName();
        }
        return user.getEmail();
    }
}
