package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.TaskExecutionLink;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceTask;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.TaskExecutionLinkRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * task-1649: workspace-level task record and execution slices.
 *
 * <p>{@link #complete} is the only producer of the typed completion fact. It is returned to the
 * caller after the CAS; publishing belongs to the unified task-1693 event bus, never to a
 * feature-local trigger. TeamTask remains a separate read-only session-tree board.</p>
 *
 * <p>Write authorization reuses {@code WRITE_WORKSPACE_CONTENT} until the dedicated
 * {@code WORKSPACE_TASK_MANAGE} atom is registered by Lead policy wiring.</p>
 */
@Service
public class WorkspaceTaskService {

    private static final String WRITE_ATOM = ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT;

    public record TaskRef(String kind, String id) {}

    public record TaskInput(
            String subject,
            String description,
            String acceptanceCriteria,
            String ownerKind,
            String ownerPrincipalId,
            String ownerName,
            List<String> blockedBy,
            List<TaskRef> refs) {}

    public record ExecutionInput(String sessionId, String runId, String agentPrincipalId) {}

    public record ExecutionView(
            String linkId,
            String sessionId,
            String runId,
            String agentPrincipalId,
            boolean retired,
            Instant retiredAt,
            Instant createdAt) {}

    public record TaskView(
            String taskId,
            String workspaceId,
            long taskNo,
            long revision,
            String subject,
            String description,
            String acceptanceCriteria,
            String status,
            boolean blocked,
            String ownerKind,
            String ownerPrincipalId,
            String ownerName,
            List<String> blockedBy,
            List<TaskRef> refs,
            String createdByUserId,
            String completedByUserId,
            Instant completedAt,
            Instant createdAt,
            Instant updatedAt,
            List<ExecutionView> executions) {}

    public record CompletionFact(
            String eventType,
            String eventKey,
            String taskId,
            long revision,
            String workspaceId,
            String completedBy,
            String completedAt,
            String ownerPrincipalId,
            List<TaskRef> refs) {}

    public record TransitionResult(TaskView task, CompletionFact completedEvent) {}

    private final WorkspaceTaskRepository tasks;
    private final TaskExecutionLinkRepository links;
    private final SessionRepository sessions;
    private final ChatRunRepository runs;
    private final WorkspaceAgentRepository workspaceAgents;
    private final WorkspaceService workspaces;
    private final RequesterAuthority requesterAuthority;
    private final SessionReadAccess sessionReadAccess;
    private final AuditLogger audit;
    private final TriggerEventPublisher triggerEvents;
    private final TriggerSubscriptionService triggerSubscriptions;

    public WorkspaceTaskService(WorkspaceTaskRepository tasks,
                                TaskExecutionLinkRepository links,
                                SessionRepository sessions,
                                ChatRunRepository runs,
                                WorkspaceAgentRepository workspaceAgents,
                                WorkspaceService workspaces,
                                RequesterAuthority requesterAuthority,
                                SessionReadAccess sessionReadAccess,
                                AuditLogger audit,
                                TriggerEventPublisher triggerEvents,
                                TriggerSubscriptionService triggerSubscriptions) {
        this.tasks = tasks;
        this.links = links;
        this.sessions = sessions;
        this.runs = runs;
        this.workspaceAgents = workspaceAgents;
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
        this.sessionReadAccess = sessionReadAccess;
        this.audit = audit;
        this.triggerEvents = triggerEvents;
        this.triggerSubscriptions = triggerSubscriptions;
    }

    @Transactional(readOnly = true)
    public List<TaskView> listWorkspace(String userId, UUID workspaceId) {
        requireReadable(userId, workspaceId);
        List<WorkspaceTask> all = tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId);
        List<WorkspaceTask> visible = all.stream()
                .filter(row -> !WorkspaceTask.STATUS_DELETED.equals(row.getStatus()))
                .toList();
        return WorkspaceTaskSupport.views(visible, all, linksFor(visible));
    }

    @Transactional(readOnly = true)
    public TaskView get(String userId, UUID workspaceId, UUID taskId) {
        requireReadable(userId, workspaceId);
        WorkspaceTask row = load(workspaceId, taskId);
        return WorkspaceTaskSupport.view(row, tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId),
                links.findByTaskIdOrderByCreatedAtAsc(taskId));
    }

    @Transactional
    public TaskView create(String userId, UUID workspaceId, TaskInput input) {
        UUID actor = requireManager(userId, workspaceId);
        List<WorkspaceTask> all = tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId);
        WorkspaceTask row = WorkspaceTask.create();
        row.setWorkspaceId(workspaceId);
        WorkspaceTaskSupport.applyInput(workspaceId, row, input, all, null);
        row.setCreatedByUserId(actor);
        synchronized (workspaceId.toString().intern()) {
            row.setTaskNo(tasks.countByWorkspaceId(workspaceId) + 1);
            tasks.save(row);
        }
        audit.recordDurableChange(userId, workspaceId.toString(), "workspace_task_create",
                "workspace_task", row.getId().toString(), "taskNo=" + row.getTaskNo());
        return viewAfterWrite(row, workspaceId);
    }

    @Transactional
    public TaskView updateDetails(String userId, UUID workspaceId, UUID taskId,
                                  long expectedRevision, TaskInput input) {
        requireManager(userId, workspaceId);
        WorkspaceTask row = load(workspaceId, taskId);
        WorkspaceTaskSupport.requireRevision(row, expectedRevision);
        WorkspaceTaskSupport.requireMutable(row, "update");
        List<WorkspaceTask> all = tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId);
        WorkspaceTaskSupport.applyInput(workspaceId, row, input, all, taskId);
        int changed = tasks.casUpdateDetails(taskId, workspaceId, expectedRevision,
                row.getSubject(), row.getDescription(), row.getAcceptanceCriteria(),
                row.getBlockedBy(), row.getRefs(), row.getOwnerKind(),
                row.getOwnerPrincipalId(), row.getOwnerName(), Instant.now());
        if (changed == 0) {
            throw WorkspaceTaskSupport.conflict("task changed concurrently; re-read and retry");
        }
        audit.recordDurableChange(userId, workspaceId.toString(), "workspace_task_update",
                "workspace_task", taskId.toString(), "taskNo=" + row.getTaskNo());
        return viewAfterWrite(load(workspaceId, taskId), workspaceId);
    }

    @Transactional
    public TaskView start(String userId, UUID workspaceId, UUID taskId, long expectedRevision) {
        requireManager(userId, workspaceId);
        WorkspaceTask row = load(workspaceId, taskId);
        WorkspaceTaskSupport.requireRevision(row, expectedRevision);
        WorkspaceTaskSupport.requireStatus(row, WorkspaceTask.STATUS_PENDING, "start");
        if (WorkspaceTaskSupport.blocked(row, tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId))) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKSPACE_TASK_BLOCKED",
                    "task has unfinished dependencies");
        }
        return transition(userId, workspaceId, row, expectedRevision,
                WorkspaceTask.STATUS_PENDING, WorkspaceTask.STATUS_IN_PROGRESS,
                null, null, "start");
    }

    @Transactional
    public TransitionResult complete(String userId, UUID workspaceId, UUID taskId,
                                     long expectedRevision) {
        requireManager(userId, workspaceId);
        WorkspaceTask row = load(workspaceId, taskId);
        WorkspaceTaskSupport.requireRevision(row, expectedRevision);
        WorkspaceTaskSupport.requireStatus(row, WorkspaceTask.STATUS_IN_PROGRESS, "complete");
        configureCompletionRoute(userId, workspaceId, row);
        Instant completedAt = Instant.now();
        int changed = tasks.casTransition(taskId, workspaceId, expectedRevision,
                WorkspaceTask.STATUS_IN_PROGRESS, WorkspaceTask.STATUS_COMPLETED,
                UUID.fromString(userId), completedAt, completedAt);
        if (changed == 0) {
            throw WorkspaceTaskSupport.conflict("task changed concurrently; re-read and retry");
        }
        audit.recordDurableChange(userId, workspaceId.toString(), "workspace_task_complete",
                "workspace_task", taskId.toString(), "taskNo=" + row.getTaskNo());
        WorkspaceTask fresh = load(workspaceId, taskId);
        publishCompletion(userId, workspaceId, fresh);
        return new TransitionResult(viewAfterWrite(fresh, workspaceId),
                WorkspaceTaskSupport.completionFact(fresh));
    }

    @Transactional
    public TaskView delete(String userId, UUID workspaceId, UUID taskId, long expectedRevision) {
        requireManager(userId, workspaceId);
        WorkspaceTask row = load(workspaceId, taskId);
        WorkspaceTaskSupport.requireRevision(row, expectedRevision);
        if (WorkspaceTask.STATUS_DELETED.equals(row.getStatus())) {
            throw WorkspaceTaskSupport.conflict("task is already deleted");
        }
        int changed = tasks.casTransition(taskId, workspaceId, expectedRevision,
                row.getStatus(), WorkspaceTask.STATUS_DELETED, null, null, Instant.now());
        if (changed == 0) {
            throw WorkspaceTaskSupport.conflict("task changed concurrently; re-read and retry");
        }
        audit.recordDurableChange(userId, workspaceId.toString(), "workspace_task_delete",
                "workspace_task", taskId.toString(), "taskNo=" + row.getTaskNo());
        return viewAfterWrite(load(workspaceId, taskId), workspaceId);
    }

    @Transactional(readOnly = true)
    public List<TaskView> listSession(String userId, UUID sessionId) {
        Session probe = sessions.findById(sessionId)
                .filter(session -> !session.isArchived())
                .orElseThrow(() -> WorkspaceTaskSupport.notFound("session not found"));
        Session session = sessionReadAccess
                .requireResolvedReadable(userId, probe.getWorkspaceId(), sessionId.toString())
                .session();
        if (session.getWorkspaceId() == null) {
            return List.of();
        }
        UUID workspaceId = UUID.fromString(session.getWorkspaceId());
        List<TaskExecutionLink> sessionLinks = links.findBySessionIdAndRetiredAtIsNull(sessionId);
        Set<UUID> taskIds = new LinkedHashSet<>();
        for (TaskExecutionLink link : sessionLinks) {
            taskIds.add(link.getTaskId());
        }
        if (taskIds.isEmpty()) {
            return List.of();
        }
        List<WorkspaceTask> visible = tasks
                .findByWorkspaceIdAndIdInOrderByTaskNoAsc(workspaceId, taskIds).stream()
                .filter(row -> !WorkspaceTask.STATUS_DELETED.equals(row.getStatus()))
                .toList();
        Map<UUID, List<TaskExecutionLink>> linksByTask = new HashMap<>();
        for (TaskExecutionLink link : sessionLinks) {
            linksByTask.computeIfAbsent(link.getTaskId(), ignored -> new ArrayList<>()).add(link);
        }
        return WorkspaceTaskSupport.views(visible,
                tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId), linksByTask);
    }

    @Transactional
    public TaskView addExecution(String userId, UUID workspaceId, UUID taskId,
                                 ExecutionInput input) {
        UUID actor = requireManager(userId, workspaceId);
        WorkspaceTask task = load(workspaceId, taskId);
        if (WorkspaceTask.STATUS_DELETED.equals(task.getStatus())) {
            throw WorkspaceTaskSupport.conflict("deleted tasks cannot receive execution links");
        }
        UUID sessionId = WorkspaceTaskSupport.parseOptionalUuid(input.sessionId(), "sessionId");
        UUID runId = WorkspaceTaskSupport.parseOptionalUuid(input.runId(), "runId");
        UUID principalId = WorkspaceTaskSupport.parseOptionalUuid(
                input.agentPrincipalId(), "agentPrincipalId");
        if (sessionId == null && runId == null && principalId == null) {
            throw WorkspaceTaskSupport.badRequest(
                    "at least one of sessionId, runId, agentPrincipalId is required");
        }
        if (runId != null) {
            ChatRun run = runs.findById(runId)
                    .orElseThrow(() -> WorkspaceTaskSupport.badRequest("runId does not exist"));
            if (!workspaceId.toString().equals(run.getWorkspaceId())) {
                throw WorkspaceTaskSupport.badRequest("runId belongs to another workspace");
            }
            if (sessionId == null) {
                sessionId = UUID.fromString(run.getSessionId());
            } else if (!sessionId.toString().equals(run.getSessionId())) {
                throw WorkspaceTaskSupport.badRequest("runId does not belong to sessionId");
            }
        }
        if (sessionId != null) {
            Session session = sessions.findById(sessionId)
                    .orElseThrow(() -> WorkspaceTaskSupport.badRequest("sessionId does not exist"));
            if (!workspaceId.toString().equals(session.getWorkspaceId())) {
                throw WorkspaceTaskSupport.badRequest("sessionId belongs to another workspace");
            }
        }
        if (principalId != null) {
            boolean bound = workspaceAgents.findByIdWorkspaceId(workspaceId).stream()
                    .anyMatch(binding -> principalId.equals(binding.getId().getPrincipalId()));
            if (!bound) {
                throw WorkspaceTaskSupport.badRequest(
                        "agentPrincipalId is not bound to this workspace");
            }
        }
        TaskExecutionLink existing = links
                .findFirstByTaskIdAndSessionIdAndRunIdAndAgentPrincipalIdAndRetiredAtIsNull(
                        taskId, sessionId, runId, principalId)
                .orElse(null);
        if (existing == null) {
            TaskExecutionLink link = TaskExecutionLink.create();
            link.setTaskId(taskId);
            link.setWorkspaceId(workspaceId);
            link.setSessionId(sessionId);
            link.setRunId(runId);
            link.setAgentPrincipalId(principalId);
            link.setCreatedByUserId(actor);
            links.save(link);
            audit.recordDurableChange(userId, workspaceId.toString(),
                    "workspace_task_execution_link", "workspace_task", taskId.toString(),
                    "linkId=" + link.getId());
        }
        return viewAfterWrite(task, workspaceId);
    }

    @Transactional
    public TaskView retireExecution(String userId, UUID workspaceId, UUID taskId, UUID linkId) {
        UUID actor = requireManager(userId, workspaceId);
        WorkspaceTask task = load(workspaceId, taskId);
        TaskExecutionLink link = links.findByIdAndTaskId(linkId, taskId)
                .orElseThrow(() -> WorkspaceTaskSupport.notFound("execution link not found"));
        if (link.getRetiredAt() == null) {
            link.setRetiredAt(Instant.now());
            link.setRetiredByUserId(actor);
            links.save(link);
            audit.recordDurableChange(userId, workspaceId.toString(),
                    "workspace_task_execution_retire", "workspace_task", taskId.toString(),
                    "linkId=" + linkId);
        }
        return viewAfterWrite(task, workspaceId);
    }

    private TaskView transition(String userId, UUID workspaceId, WorkspaceTask row,
                                long expectedRevision, String fromStatus, String toStatus,
                                UUID completedBy, Instant completedAt, String action) {
        int changed = tasks.casTransition(row.getId(), workspaceId, expectedRevision,
                fromStatus, toStatus, completedBy, completedAt, Instant.now());
        if (changed == 0) {
            throw WorkspaceTaskSupport.conflict("task changed concurrently; re-read and retry");
        }
        audit.recordDurableChange(userId, workspaceId.toString(), "workspace_task_" + action,
                "workspace_task", row.getId().toString(), "taskNo=" + row.getTaskNo());
        return viewAfterWrite(load(workspaceId, row.getId()), workspaceId);
    }

    private TaskView viewAfterWrite(WorkspaceTask task, UUID workspaceId) {
        return WorkspaceTaskSupport.view(task,
                tasks.findByWorkspaceIdOrderByTaskNoAsc(workspaceId),
                links.findByTaskIdOrderByCreatedAtAsc(task.getId()));
    }
    private void configureCompletionRoute(String userId, UUID workspaceId, WorkspaceTask row) {
        if (row.getOwnerKind() == null || row.getOwnerPrincipalId() == null) {
            return;
        }
        if (WorkspaceTask.OWNER_KIND_HUMAN.equals(row.getOwnerKind())) {
            ObjectNode spec = JsonNodeFactory.instance.objectNode()
                    .put("selector", TriggerTypes.RecipientSelector.TASK_LEADER.wireName())
                    .put("title", truncate("Task task-" + row.getTaskNo() + " completed: "
                            + row.getSubject(), 200));
            createRoute(userId, workspaceId, "user", row.getOwnerPrincipalId(), TriggerTypes.ActionKind.NOTIFY_HUMAN, spec, row.getId());
            return;
        }
        if (!WorkspaceTask.OWNER_KIND_AGENT.equals(row.getOwnerKind())) {
            return;
        }
        TaskExecutionLink target = links.findByTaskIdOrderByCreatedAtAsc(row.getId()).stream()
                .filter(link -> link.getRetiredAt() == null && link.getSessionId() != null
                        && row.getOwnerPrincipalId().equals(link.getAgentPrincipalId()))
                .reduce((first, second) -> second)
                .orElse(null);
        if (target == null) {
            return;
        }
        Session session = sessions.findById(target.getSessionId()).orElse(null);
        if (session == null || session.isArchived()
                || !workspaceId.toString().equals(session.getWorkspaceId())) {
            return;
        }
        ObjectNode spec = JsonNodeFactory.instance.objectNode()
                .put("sessionId", session.getId().toString())
                .put("prompt", truncate("Continue task task-" + row.getTaskNo() + ": "
                        + row.getSubject() + ". Review the completed work and decide the next step.",
                        20_000));
        createRoute(userId, workspaceId, "agent", row.getOwnerPrincipalId(), TriggerTypes.ActionKind.START_AGENT_RUN, spec, row.getId());
    }
    private void createRoute(String userId, UUID workspaceId, String ownerKind, UUID ownerId, TriggerTypes.ActionKind action, ObjectNode spec, UUID taskId) {
        triggerSubscriptions.create(workspaceId, ownerKind, ownerId,
                TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED, completionFilter(taskId),
                TriggerTypes.HandlerKind.AUTOMATION, action, spec, "system", UUID.fromString(userId));
    }
    private void publishCompletion(String userId, UUID workspaceId, WorkspaceTask row) {
        CompletionFact fact = WorkspaceTaskSupport.completionFact(row);
        UUID eventOwner = row.getOwnerPrincipalId() == null ? row.getCreatedByUserId() : row.getOwnerPrincipalId();
        ObjectNode payload = JsonNodeFactory.instance.objectNode()
                .put("taskId", fact.taskId())
                .put("revision", fact.revision())
                .put("completedAt", fact.completedAt())
                .put("completedBy", fact.completedBy())
                .put("ownerPrincipalId", eventOwner.toString())
                .put("leaderAssigned", row.getOwnerPrincipalId() != null);
        if (row.getOwnerPrincipalId() != null) {
            payload.put("taskLeaderPrincipalId", row.getOwnerPrincipalId().toString());
        }
        ArrayNode refs = payload.putArray("refs"); JsonNode taskRefs = row.getRefs();
        if (taskRefs != null && taskRefs.isArray()) {
            taskRefs.forEach(ref -> refs.add(ref.deepCopy()));
        }
        refs.add(taskScopeRef(row.getId()));
        triggerEvents.publish(new TriggerRecords.EventDraft(
                fact.eventKey(), TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED, workspaceId,
                TriggerTypes.SourceKind.WORKSPACE_TASK, fact.taskId(), TriggerTypes.ActorKind.USER,
                userId, "workspace_task", fact.taskId(), fact.revision(),
                TriggerTypes.Visibility.WORKSPACE, row.getCompletedAt(), payload, null, null, null, 0));
    }
    private static ObjectNode completionFilter(UUID taskId) {
        ObjectNode filter = JsonNodeFactory.instance.objectNode().put("excludeActor", true);
        filter.putArray("actorKinds").add("user").add("agent");
        filter.putArray("refs").add(taskScopeRef(taskId));
        return filter;
    }
    private static String taskScopeRef(UUID taskId) { return "workspace_task:" + taskId; }
    private static String truncate(String value, int max) { return value.length() <= max ? value : value.substring(0, max); }
    private List<TaskExecutionLink> linksFor(List<WorkspaceTask> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        return links.findByTaskIdInOrderByCreatedAtAsc(rows.stream()
                .map(WorkspaceTask::getId)
                .toList());
    }

    private WorkspaceTask load(UUID workspaceId, UUID taskId) {
        return tasks.findByIdAndWorkspaceId(taskId, workspaceId)
                .orElseThrow(() -> WorkspaceTaskSupport.notFound("workspace task not found"));
    }

    private void requireReadable(String userId, UUID workspaceId) {
        requireUser(userId);
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId);
    }
    private UUID requireManager(String userId, UUID workspaceId) {
        UUID actor = requireUser(userId);
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId);
        if (!requesterAuthority.holdsActionAtom(actor, WRITE_ATOM, workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_TASK_FORBIDDEN",
                    "workspace write permission is required");
        }
        return actor;
    }

    private UUID requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
    }
}
