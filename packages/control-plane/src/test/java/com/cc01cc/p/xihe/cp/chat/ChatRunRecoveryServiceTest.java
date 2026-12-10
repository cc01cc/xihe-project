package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0338: startup recovery must also compensate "terminal but not yet
 * captured" Run slices (single capture, no pre-dispatch row) — once, without
 * failing the recovery.
 */
class ChatRunRecoveryServiceTest {

    private static final String RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String WORKSPACE_ID = "22222222-2222-2222-2222-222222222222";
    private static final String WORKING_ROOT_ID = "66666666-6666-6666-6666-666666666666";
    private static final String USER_ID = "55555555-5555-5555-5555-555555555555";
    private static final String SESSION_ID = "44444444-4444-4444-4444-444444444444";
    private static final String SLICE_REF = "refs/xihe/slices/1757980000000-ab12cd";

    private ChatRunRepository chatRunRepository;
    private ChatApprovalRepository approvalRepository;
    private UserQuestionRepository userQuestionRepository;
    private ChatActiveRunRegistry activeRunRegistry;
    private ChatRunTerminalService terminalService;
    private ApprovalHistoryWriter approvalHistoryWriter;
    private RunCheckpointService runCheckpointService;
    private ChatRunHistoryWriter historyWriter;
    private ChatRunRecoveryService service;

    @BeforeEach
    void setUp() {
        chatRunRepository = mock(ChatRunRepository.class);
        approvalRepository = mock(ChatApprovalRepository.class);
        userQuestionRepository = mock(UserQuestionRepository.class);
        activeRunRegistry = mock(ChatActiveRunRegistry.class);
        terminalService = mock(ChatRunTerminalService.class);
        approvalHistoryWriter = mock(ApprovalHistoryWriter.class);
        runCheckpointService = mock(RunCheckpointService.class);
        historyWriter = mock(ChatRunHistoryWriter.class);
        when(terminalService.terminalize(any())).thenAnswer(invocation -> {
            ChatRunTerminalService.TerminalRequest request = invocation.getArgument(0);
            return new ChatRunTerminalService.TerminalResult(
                    ChatRunTerminalService.Outcome.COMMITTED, request.status());
        });
        when(chatRunRepository.findByStatus("cancelling")).thenReturn(List.of());
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of());
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any())).thenReturn(List.of());
        // G3-a defaults: no live question, no replayable parked answer (tests opt in explicitly).
        when(userQuestionRepository.findByRunIdAndStateIn(any(), any())).thenReturn(List.of());
        when(userQuestionRepository.existsByRunIdAndState(any(), any())).thenReturn(false);
        service = new ChatRunRecoveryService(chatRunRepository, approvalRepository, userQuestionRepository,
                activeRunRegistry, terminalService, historyWriter, approvalHistoryWriter, runCheckpointService);
    }

    private ChatRun runWithStatus(String status) {
        ChatRun run = new ChatRun(RUN_ID, SESSION_ID, USER_ID, WORKSPACE_ID,
                "idem-" + status, "hash", "openai", "gpt-test", "none", status);
        run.getWorkingRoot().setRootId(UUID.fromString(WORKING_ROOT_ID));
        run.getWorkingRoot().setHostPath("H:/ws/working");
        run.getWorkingRoot().setSource("workspace_default");
        run.getWorkingRoot().setResolvedAt(Instant.parse("2026-09-15T00:00:00Z"));
        var snapshot = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var root = snapshot.putArray("roots").addObject();
        root.put("rootId", WORKING_ROOT_ID);
        root.put("access", "write");
        run.setPermissionSnapshot(snapshot);
        return run;
    }

    @Test
    void recoveryMarksUnrecoverableRunAmbiguousAndCapturesCheckpoints() {
        ChatRun active = runWithStatus("running");
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(active));
        when(approvalRepository.findByRunIdAndStateIn(anyString(), any())).thenReturn(List.of());

        service.reconcileOnStartup();
        verify(terminalService).terminalize(argThat(request -> RUN_ID.equals(request.runId())
                && request.expectedStatuses().contains("running")
                && "ambiguous".equals(request.status())
                && "CP_RESTARTED".equals(request.errorCode())
                && request.source() == ChatRunTerminalService.TerminalSource.RECONCILIATION));

        service.captureRecoveredRuns();
        verify(runCheckpointService).captureTerminalRuns();
    }

    @Test
    void recoveryRestoresRunWithLiveApprovalWithoutCapturing() {
        ChatRun active = runWithStatus("running");
        ChatApproval live = new ChatApproval(
                "77777777-7777-7777-7777-777777777777",
                RUN_ID,
                SESSION_ID,
                USER_ID,
                WORKSPACE_ID,
                "write_file",
                "Execute write_file",
                "preview",
                "pending",
                Instant.now().plusSeconds(300));
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(active));
        when(approvalRepository.findByRunIdAndStateIn(anyString(), any())).thenReturn(List.of(live));

        service.reconcileOnStartup();

        assertEquals("awaiting_approval", active.getStatus());
        verify(activeRunRegistry).restore(SESSION_ID, RUN_ID);
    }

    @Test
    void recoveryRestoresRunWithLivePendingQuestionAsRunning() {
        // G3-a C1: "人还没答" — the question row is the durable waiting fact, the run must
        // survive the restart instead of being terminalized while a human can still answer.
        ChatRun active = runWithStatus("running");
        UserQuestion pending = new UserQuestion(UUID.fromString(SESSION_ID), UUID.fromString(RUN_ID),
                null, UUID.fromString(USER_ID), "which branch?", Instant.now().plusSeconds(300));
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(active));
        when(userQuestionRepository.findByRunIdAndStateIn(any(), any())).thenReturn(List.of(pending));

        service.reconcileOnStartup();

        assertEquals("running", active.getStatus());
        verify(activeRunRegistry).restore(SESSION_ID, RUN_ID);
        verify(terminalService, never()).terminalize(any());
    }

    @Test
    void recoveryTerminalizesRunWithExpiredQuestion() {
        // G3-a C1 负例对照：deadline 已过的 pending 行不是「live」等待 — 维持既有终态化，
        // 证明 C1 的分支条件是过期判定而不是「有行就算」。
        ChatRun active = runWithStatus("running");
        UserQuestion overdue = new UserQuestion(UUID.fromString(SESSION_ID), UUID.fromString(RUN_ID),
                null, UUID.fromString(USER_ID), "which branch?", Instant.now().minusSeconds(1));
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(active));
        when(userQuestionRepository.findByRunIdAndStateIn(any(), any())).thenReturn(List.of(overdue));

        service.reconcileOnStartup();

        verify(terminalService).terminalize(argThat(request -> RUN_ID.equals(request.runId())
                && "ambiguous".equals(request.status())
                && "CP_RESTARTED".equals(request.errorCode())));
        verify(activeRunRegistry, never()).restore(anyString(), anyString());
    }

    @Test
    void recoverySkipsQueuedRunWithAnsweredQuestionForStartupReplay() {
        // G3-a C2 handoff: queued + answered — the answer the human already gave must not be
        // buried; ChatRunDispatchRecoveryService rebuilds and replays instead.
        ChatRun parked = runWithStatus("queued");
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(parked));
        when(userQuestionRepository.existsByRunIdAndState(UUID.fromString(RUN_ID), "answered"))
                .thenReturn(true);

        service.reconcileOnStartup();

        assertEquals("queued", parked.getStatus());
        verify(terminalService, never()).terminalize(any());
        verify(activeRunRegistry, never()).restore(anyString(), anyString());
    }

    @Test
    void recoveryNeverBuriesQueuedSpawnJoinParent() {
        // task-2279: queued + durable child join is rearmed by ChatRunDispatchRecoveryService.
        ChatRun parkedParent = runWithStatus("queued");
        SpawnChildJoinProjection joins = mock(SpawnChildJoinProjection.class);
        when(joins.hasProjection(UUID.fromString(RUN_ID))).thenReturn(true);
        ReflectionTestUtils.setField(service, "spawnChildJoins", joins);
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(parkedParent));

        service.reconcileOnStartup();

        assertEquals("queued", parkedParent.getStatus());
        verify(terminalService, never()).terminalize(any());
    }

    @Test
    void recoverySettlesDispatchingApprovalToDispatchUnknownForExplicitRetry() {
        // G3-a C5: a dispatching approval across the restart has an unknowable dispatch
        // outcome (and the full decision body is not durable) — settle to dispatch_unknown
        // so the user can retry explicitly; never silently replay.
        ChatRun active = runWithStatus("awaiting_approval");
        ChatApproval dispatching = new ChatApproval(
                "77777777-7777-7777-7777-777777777777",
                RUN_ID,
                SESSION_ID,
                USER_ID,
                WORKSPACE_ID,
                "write_file",
                "Execute write_file",
                "preview",
                "dispatching",
                Instant.now().plusSeconds(300));
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(active));
        when(approvalRepository.findByRunIdAndStateIn(anyString(), any()))
                .thenReturn(List.of(dispatching));
        when(approvalRepository.markDispatchUnknown(any(), anyString(), any())).thenReturn(1);

        service.reconcileOnStartup();

        assertEquals("awaiting_approval", active.getStatus());
        verify(approvalRepository).markDispatchUnknown(eq(dispatching.getRequestId()), eq("CP_RESTARTED"), any());
        verify(approvalHistoryWriter).append(eq(dispatching.getRequestId()),
                eq(UUID.fromString(RUN_ID)), eq(UUID.fromString(SESSION_ID)),
                eq("dispatch_unknown"), eq("dispatching"), eq("dispatch_unknown"),
                any(), any(), eq("system"), eq("CP_RESTARTED"));
    }

    @Test
    void recoveryKeepsAwaitingChildParentSuspendedInsteadOfTerminalizingIt() {
        // task-1596: awaiting_child is a live status, not a terminal one. The recovery scan must
        // leave the parent on its single child and must never hand it to the ambiguous settle path.
        String childRunId = "33333333-3333-3333-3333-333333333333";
        String toolCallId = "66666666-6666-6666-6666-666666666666";
        ChatRun parent = runWithStatus(RunWakeupService.AWAITING_CHILD_STATUS);
        parent.setAwaitingChildRunId(childRunId);
        parent.setAwaitingChildToolCallId(toolCallId);
        RunWakeupService wakeup = mock(RunWakeupService.class);
        when(wakeup.reconcileAfterRestart(parent)).thenReturn(RunWakeupService.WakeOutcome.STILL_WAITING);
        ReflectionTestUtils.setField(service, "runWakeupService", wakeup);
        when(chatRunRepository.findByStatus(RunWakeupService.AWAITING_CHILD_STATUS))
                .thenReturn(List.of(parent));
        when(chatRunRepository.findRecoverableRuns(any())).thenReturn(List.of(parent));

        service.reconcileOnStartup();

        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parent.getStatus(),
                "recovery must leave the parent suspended, not terminalize it");
        assertEquals(childRunId, parent.getAwaitingChildRunId(),
                "recovery must keep waiting on the original child");
        assertEquals(toolCallId, parent.getAwaitingChildToolCallId());
        verify(wakeup).reconcileAfterRestart(parent);
        verify(terminalService, never()).terminalize(any());
    }

    @Test
    void captureSweepFailureNeverFailsRecovery() {
        doThrow(new IllegalStateException("runtime down")).when(runCheckpointService).captureTerminalRuns();

        service.captureRecoveredRuns();

        verify(runCheckpointService).captureTerminalRuns();
    }

    @Test
    void recoveryCapturesTerminalRunOnce() {
        RunCheckpointRepository checkpointRepository = mock(RunCheckpointRepository.class);
        RuntimeCheckpointClient client = mock(RuntimeCheckpointClient.class);
        List<RunCheckpoint> rows = new ArrayList<>();
        // PLAN-0639 M8: (run, workspace) now yields one row **per captured root**.
        when(checkpointRepository.findBySourceRunIdAndWorkspaceId(anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getSourceRunId().equals(invocation.getArgument(0))
                                && row.getWorkspaceId().equals(invocation.getArgument(1)))
                        .toList());
        when(checkpointRepository.findBySourceRunIdAndWorkspaceIdAndRootId(
                anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getSourceRunId().equals(invocation.getArgument(0))
                                && row.getWorkspaceId().equals(invocation.getArgument(1))
                                && java.util.Objects.equals(row.getRootId(), invocation.getArgument(2)))
                        .findFirst());
        when(checkpointRepository.save(any(RunCheckpoint.class))).thenAnswer(invocation -> {
            RunCheckpoint row = invocation.getArgument(0);
            rows.add(row);
            return row;
        });
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                "run-terminal-capture:" + RUN_ID, true))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK,
                        RUN_ID, false, SLICE_REF, "ab12cd", "2026-09-15T00:00:00Z",
                        RunCheckpoint.STATE_CAPTURED,
                        List.of(new RuntimeCheckpointClient.ChangedFile("M", "src/a.txt")),
                        List.of(), null, null));

        ChatRun terminal = runWithStatus("ambiguous");
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenReturn(List.of(terminal));
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(terminal));
        RunCheckpointService realService = new RunCheckpointService(checkpointRepository, client,
                chatRunRepository,
                mock(com.cc01cc.p.xihe.cp.chat.repository.SessionRepository.class),
                mock(com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository.class),
                new ObjectMapper(),
                mock(com.cc01cc.p.xihe.cp.chat.SseEmitterManager.class),
                mock(com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService.class));
        ChatRunRecoveryService recovery = new ChatRunRecoveryService(chatRunRepository,
                approvalRepository, userQuestionRepository, activeRunRegistry, terminalService,
                historyWriter, approvalHistoryWriter, realService);
        try {
            recovery.captureRecoveredRuns();
            recovery.captureRecoveredRuns();

            verify(client, times(1)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                    "run-terminal-capture:" + RUN_ID, true);
            assertEquals(RunCheckpoint.STATE_CAPTURED, rows.get(0).getState());
            assertEquals(SLICE_REF, rows.get(0).getSliceRef());
        } finally {
            realService.shutdown();
        }
    }
}
