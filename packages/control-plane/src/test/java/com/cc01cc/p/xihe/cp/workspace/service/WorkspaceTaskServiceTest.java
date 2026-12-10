package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceTask;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.TaskExecutionLinkRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceTaskServiceTest {

    private static final UUID WORKSPACE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ACTOR = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TASK = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private final WorkspaceTaskRepository tasks = Mockito.mock(WorkspaceTaskRepository.class);
    private final TaskExecutionLinkRepository links =
            Mockito.mock(TaskExecutionLinkRepository.class);
    private final SessionRepository sessions = Mockito.mock(SessionRepository.class);
    private final ChatRunRepository runs = Mockito.mock(ChatRunRepository.class);
    private final WorkspaceAgentRepository workspaceAgents =
            Mockito.mock(WorkspaceAgentRepository.class);
    private final WorkspaceService workspaces = Mockito.mock(WorkspaceService.class);
    private final RequesterAuthority authority = Mockito.mock(RequesterAuthority.class);
    private final SessionReadAccess sessionReadAccess = Mockito.mock(SessionReadAccess.class);
    private final AuditLogger audit = Mockito.mock(AuditLogger.class);
    private final TriggerEventPublisher triggerEvents = Mockito.mock(TriggerEventPublisher.class);
    private final TriggerSubscriptionService triggerSubscriptions =
            Mockito.mock(TriggerSubscriptionService.class);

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
    void completeOnlyEmitsTheFactAfterTheCasWins() {
        WorkspaceTask inProgress = task(WorkspaceTask.STATUS_IN_PROGRESS, 3, null);
        WorkspaceTask completed = task(WorkspaceTask.STATUS_COMPLETED, 4, ACTOR);
        completed.setCompletedAt(Instant.parse("2026-12-01T00:00:00Z"));
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE))
                .thenReturn(Optional.of(inProgress), Optional.of(completed));
        when(tasks.findByWorkspaceIdOrderByTaskNoAsc(WORKSPACE)).thenReturn(List.of(completed));
        when(tasks.casTransition(eq(TASK), eq(WORKSPACE), eq(3L),
                eq(WorkspaceTask.STATUS_IN_PROGRESS), eq(WorkspaceTask.STATUS_COMPLETED),
                eq(ACTOR), any(Instant.class), any(Instant.class))).thenReturn(1);

        WorkspaceTaskService.TransitionResult result =
                service.complete(ACTOR.toString(), WORKSPACE, TASK, 3);

        assertNotNull(result.completedEvent());
        assertEquals("workspace_task.completed", result.completedEvent().eventType());
        assertEquals("workspace_task.completed:" + TASK + ":4", result.completedEvent().eventKey());
        assertEquals(ACTOR.toString(), result.completedEvent().completedBy());
        verify(audit).recordDurableChange(eq(ACTOR.toString()), eq(WORKSPACE.toString()),
                eq("workspace_task_complete"), eq("workspace_task"), eq(TASK.toString()),
                anyString());
    }

    @Test
    void completeDoesNotEmitWhenTheCasLoses() {
        WorkspaceTask inProgress = task(WorkspaceTask.STATUS_IN_PROGRESS, 3, null);
        when(tasks.findByIdAndWorkspaceId(TASK, WORKSPACE)).thenReturn(Optional.of(inProgress));
        when(tasks.casTransition(eq(TASK), eq(WORKSPACE), eq(3L),
                eq(WorkspaceTask.STATUS_IN_PROGRESS), eq(WorkspaceTask.STATUS_COMPLETED),
                eq(ACTOR), any(Instant.class), any(Instant.class))).thenReturn(0);

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.complete(ACTOR.toString(), WORKSPACE, TASK, 3));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals("WORKSPACE_TASK_CONFLICT", error.getCode());
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }

    private WorkspaceTask task(String status, long revision, UUID completedBy) {
        WorkspaceTask row = WorkspaceTask.create();
        row.setId(TASK);
        row.setWorkspaceId(WORKSPACE);
        row.setTaskNo(1);
        row.setSubject("ship it");
        row.setStatus(status);
        row.setRevision(revision);
        row.setCreatedByUserId(ACTOR);
        row.setCompletedByUserId(completedBy);
        return row;
    }
}
