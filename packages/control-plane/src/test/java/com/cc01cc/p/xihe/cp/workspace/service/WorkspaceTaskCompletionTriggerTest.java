package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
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
import com.cc01cc.p.xihe.cp.trigger.TriggerFilterMatcher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1706: completion publishes one durable workspace_task.completed fact and routes the leader
 * through the fixed trigger Action registry, never through a feature-local dispatcher.
 */
class WorkspaceTaskCompletionTriggerTest {

    private static final UUID WORKSPACE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ACTOR = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID LEADER = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID AGENT = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID TASK = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID SESSION = UUID.fromString("66666666-6666-6666-6666-666666666666");

    private final WorkspaceTaskRepository tasks = org.mockito.Mockito.mock(
            WorkspaceTaskRepository.class);
    private final TaskExecutionLinkRepository links = org.mockito.Mockito.mock(
            TaskExecutionLinkRepository.class);
    private final SessionRepository sessions = org.mockito.Mockito.mock(SessionRepository.class);
    private final ChatRunRepository runs = org.mockito.Mockito.mock(ChatRunRepository.class);
    private final WorkspaceAgentRepository workspaceAgents = org.mockito.Mockito.mock(
            WorkspaceAgentRepository.class);
    private final WorkspaceService workspaces = org.mockito.Mockito.mock(WorkspaceService.class);
    private final RequesterAuthority authority = org.mockito.Mockito.mock(RequesterAuthority.class);
    private final SessionReadAccess sessionReadAccess = org.mockito.Mockito.mock(
            SessionReadAccess.class);
    private final AuditLogger audit = org.mockito.Mockito.mock(AuditLogger.class);
    private final TriggerEventPublisher triggerEvents = org.mockito.Mockito.mock(
            TriggerEventPublisher.class);
    private final TriggerSubscriptionService triggerSubscriptions = org.mockito.Mockito.mock(
            TriggerSubscriptionService.class);

    private final WorkspaceTaskService service = new WorkspaceTaskService(
            tasks, links, sessions, runs, workspaceAgents, workspaces, authority,
            sessionReadAccess, audit, triggerEvents, triggerSubscriptions);

    @BeforeEach
    void setUp() {
        when(authority.holdsActionAtom(
                eq(ACTOR), eq(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT), eq(WORKSPACE)))
                .thenReturn(true);
        when(links.findByTaskIdOrderByCreatedAtAsc(TASK)).thenReturn(List.of());
    }

    @Test
    void humanLeaderCompletionPublishesOneEventAndRoutesTaskLeaderNotification() {
        WorkspaceTask completed = successfulCompletion(
                WorkspaceTask.OWNER_KIND_HUMAN, LEADER);
        completed.setRefs(refs("decision", "d-1"));

        WorkspaceTaskService.TransitionResult result = complete(ACTOR, 3);

        assertEquals("workspace_task.completed:" + TASK + ":4",
                result.completedEvent().eventKey());
        TriggerRecords.EventDraft draft = capturedEvent();
        assertEquals("workspace_task.completed:" + TASK + ":4", draft.eventKey());
        assertEquals(TriggerTypes.SourceKind.WORKSPACE_TASK, draft.sourceKind());
        assertEquals(TASK.toString(), draft.sourceId());
        assertEquals(ACTOR.toString(), draft.actorId());
        assertEquals(4L, draft.subjectRevision());
        assertEquals(LEADER.toString(), draft.payload().path("ownerPrincipalId").asText());
        assertEquals(LEADER.toString(),
                draft.payload().path("taskLeaderPrincipalId").asText());
        assertTrue(draft.payload().path("leaderAssigned").asBoolean());
        assertEquals(2, draft.payload().path("refs").size());
        assertEquals("decision", draft.payload().path("refs").get(0).path("kind").asText());
        assertEquals("d-1", draft.payload().path("refs").get(0).path("id").asText());
        assertEquals("workspace_task:" + TASK,
                draft.payload().path("refs").get(1).asText());

        ArgumentCaptor<ObjectNode> filter = ArgumentCaptor.forClass(ObjectNode.class);
        ArgumentCaptor<ObjectNode> spec = ArgumentCaptor.forClass(ObjectNode.class);
        verify(triggerSubscriptions).create(eq(WORKSPACE), eq("user"), eq(LEADER),
                eq(TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED), filter.capture(),
                eq(TriggerTypes.HandlerKind.AUTOMATION),
                eq(TriggerTypes.ActionKind.NOTIFY_HUMAN), spec.capture(), eq("system"), eq(ACTOR));
        assertTrue(filter.getValue().path("excludeActor").asBoolean());
        assertEquals("workspace_task:" + TASK,
                filter.getValue().path("refs").get(0).asText());
        assertEquals("taskLeader", spec.getValue().path("selector").asText());
    }

    @Test
    void completedByLeaderMatchesNoDelivery() {
        successfulCompletion(WorkspaceTask.OWNER_KIND_HUMAN, ACTOR);

        complete(ACTOR, 3);

        TriggerRecords.EventDraft draft = capturedEvent();
        ArgumentCaptor<ObjectNode> filter = ArgumentCaptor.forClass(ObjectNode.class);
        ArgumentCaptor<ObjectNode> spec = ArgumentCaptor.forClass(ObjectNode.class);
        verify(triggerSubscriptions).create(eq(WORKSPACE), eq("user"), eq(ACTOR),
                eq(TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED), filter.capture(),
                eq(TriggerTypes.HandlerKind.AUTOMATION),
                eq(TriggerTypes.ActionKind.NOTIFY_HUMAN), spec.capture(), eq("system"), eq(ACTOR));

        TriggerRecords.Subscription subscription = subscription(filter.getValue(),
                TriggerTypes.ActionKind.NOTIFY_HUMAN, spec.getValue());
        assertFalse(TriggerFilterMatcher.matches(subscription, event(draft)));
    }

    @Test
    void casLossAndReplayPublishNothing() {
        WorkspaceTask inProgress = task(WorkspaceTask.STATUS_IN_PROGRESS, 3, null,
                WorkspaceTask.OWNER_KIND_HUMAN, LEADER);
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE)).thenReturn(Optional.of(inProgress));
        when(tasks.casTransition(eq(TASK), eq(WORKSPACE), eq(3L),
                eq(WorkspaceTask.STATUS_IN_PROGRESS), eq(WorkspaceTask.STATUS_COMPLETED),
                eq(ACTOR), any(Instant.class), any(Instant.class))).thenReturn(0);

        assertThrows(CpApiException.class, () -> complete(ACTOR, 3));
        verify(triggerEvents, never()).publish(any());

        WorkspaceTask completed = task(WorkspaceTask.STATUS_COMPLETED, 4, ACTOR,
                WorkspaceTask.OWNER_KIND_HUMAN, LEADER);
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE)).thenReturn(Optional.of(completed));
        assertThrows(CpApiException.class, () -> complete(ACTOR, 3));
        verify(triggerEvents, never()).publish(any());
    }

    @Test
    void concurrentCompletionPublishesOnlyOnce() {
        WorkspaceTask inProgress = task(WorkspaceTask.STATUS_IN_PROGRESS, 3, null,
                WorkspaceTask.OWNER_KIND_HUMAN, LEADER);
        WorkspaceTask completed = task(WorkspaceTask.STATUS_COMPLETED, 4, ACTOR,
                WorkspaceTask.OWNER_KIND_HUMAN, LEADER);
        completed.setCompletedAt(Instant.parse("2026-12-01T00:00:00Z"));
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE))
                .thenReturn(Optional.of(inProgress), Optional.of(completed),
                        Optional.of(inProgress));
        when(tasks.findByWorkspaceIdOrderByTaskNoAsc(WORKSPACE)).thenReturn(List.of(completed));
        when(tasks.casTransition(eq(TASK), eq(WORKSPACE), eq(3L),
                eq(WorkspaceTask.STATUS_IN_PROGRESS), eq(WorkspaceTask.STATUS_COMPLETED),
                eq(ACTOR), any(Instant.class), any(Instant.class))).thenReturn(1, 0);

        complete(ACTOR, 3);
        assertThrows(CpApiException.class, () -> complete(ACTOR, 3));

        verify(triggerEvents, times(1)).publish(any());
    }

    @Test
    void agentLeaderUsesStartAgentRunWhenTheRosterTargetIsMissing() {
        successfulCompletion(WorkspaceTask.OWNER_KIND_AGENT, AGENT);
        TaskExecutionLink link = link(SESSION, AGENT);
        when(links.findByTaskIdOrderByCreatedAtAsc(TASK)).thenReturn(List.of(link));
        when(sessions.findById(SESSION)).thenReturn(Optional.of(session()));

        complete(ACTOR, 3);

        ArgumentCaptor<ObjectNode> spec = ArgumentCaptor.forClass(ObjectNode.class);
        verify(triggerSubscriptions).create(eq(WORKSPACE), eq("agent"), eq(AGENT),
                eq(TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED), any(),
                eq(TriggerTypes.HandlerKind.AUTOMATION),
                eq(TriggerTypes.ActionKind.START_AGENT_RUN), spec.capture(), eq("system"),
                eq(ACTOR));
        assertEquals(SESSION.toString(), spec.getValue().path("sessionId").asText());
        assertTrue(spec.getValue().path("prompt").asText().contains("task-1"));
    }

    private WorkspaceTask successfulCompletion(String ownerKind, UUID ownerId) {
        WorkspaceTask inProgress = task(WorkspaceTask.STATUS_IN_PROGRESS, 3, null,
                ownerKind, ownerId);
        WorkspaceTask completed = task(WorkspaceTask.STATUS_COMPLETED, 4, ACTOR,
                ownerKind, ownerId);
        completed.setCompletedAt(Instant.parse("2026-12-01T00:00:00Z"));
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE))
                .thenReturn(Optional.of(inProgress), Optional.of(completed));
        when(tasks.findByWorkspaceIdOrderByTaskNoAsc(WORKSPACE)).thenReturn(List.of(completed));
        when(tasks.casTransition(eq(TASK), eq(WORKSPACE), eq(3L),
                eq(WorkspaceTask.STATUS_IN_PROGRESS), eq(WorkspaceTask.STATUS_COMPLETED),
                eq(ACTOR), any(Instant.class), any(Instant.class))).thenReturn(1);
        return completed;
    }

    private WorkspaceTaskService.TransitionResult complete(UUID actor, long revision) {
        return service.complete(actor.toString(), WORKSPACE, TASK, revision);
    }

    private TriggerRecords.EventDraft capturedEvent() {
        ArgumentCaptor<TriggerRecords.EventDraft> draft =
                ArgumentCaptor.forClass(TriggerRecords.EventDraft.class);
        verify(triggerEvents).publish(draft.capture());
        return draft.getValue();
    }

    private static TriggerRecords.Subscription subscription(ObjectNode filter,
                                                            TriggerTypes.ActionKind action,
                                                            ObjectNode spec) {
        return new TriggerRecords.Subscription(UUID.randomUUID(), WORKSPACE, "user", ACTOR,
                TriggerTypes.EventType.WORKSPACE_TASK_COMPLETED, filter.deepCopy(),
                TriggerTypes.HandlerKind.AUTOMATION, action, spec.deepCopy(), true, Instant.now(),
                0, "system", ACTOR);
    }

    private static TriggerRecords.EventFact event(TriggerRecords.EventDraft draft) {
        return new TriggerRecords.EventFact(UUID.randomUUID(), draft.eventKey(), draft.type(),
                draft.workspaceId(), draft.sourceKind(), draft.sourceId(), draft.actorKind(),
                draft.actorId(), draft.subjectType(), draft.subjectId(), draft.subjectRevision(),
                draft.visibility(), draft.occurredAt(), Instant.now(), draft.payload(),
                draft.correlationId(), draft.causationEventId(), draft.rootEventId(),
                draft.automationDepth());
    }

    private static WorkspaceTask task(String status, long revision, UUID completedBy,
                                      String ownerKind, UUID ownerId) {
        WorkspaceTask row = WorkspaceTask.create();
        row.setId(TASK);
        row.setWorkspaceId(WORKSPACE);
        row.setTaskNo(1);
        row.setSubject("ship it");
        row.setStatus(status);
        row.setRevision(revision);
        row.setOwnerKind(ownerKind);
        row.setOwnerPrincipalId(ownerId);
        row.setCreatedByUserId(ACTOR);
        row.setCompletedByUserId(completedBy);
        return row;
    }

    private static ArrayNode refs(String kind, String id) {
        ArrayNode refs = JsonNodeFactory.instance.arrayNode();
        ObjectNode ref = refs.addObject();
        ref.put("kind", kind);
        ref.put("id", id);
        return refs;
    }

    private static TaskExecutionLink link(UUID sessionId, UUID agentPrincipalId) {
        TaskExecutionLink link = TaskExecutionLink.create();
        link.setTaskId(TASK);
        link.setWorkspaceId(WORKSPACE);
        link.setSessionId(sessionId);
        link.setAgentPrincipalId(agentPrincipalId);
        link.setCreatedByUserId(ACTOR);
        return link;
    }

    private static Session session() {
        Session session = new Session(WORKSPACE.toString(), ACTOR.toString(), "session");
        session.setId(SESSION);
        return session;
    }
}
