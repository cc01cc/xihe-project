package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

abstract class RunCheckpointServiceTestBase {
    static final String RUN_ID = "11111111-1111-1111-1111-111111111111";

    static final String WORKSPACE_ID = "22222222-2222-2222-2222-222222222222";

    static final String WORKING_ROOT_ID = "66666666-6666-6666-6666-666666666666";

    static final String USER_ID = "55555555-5555-5555-5555-555555555555";

    static final String SESSION_ID = "44444444-4444-4444-4444-444444444444";

    static final String SLICE_REF = "refs/xihe/slices/1757980000000-ab12cd";

    static final String RAW_REQUEST_MARKER = "secret-revert-request-marker";

    RunCheckpointRepository repository;

    RuntimeCheckpointClient client;

    ChatRunRepository chatRunRepository;

    SseEmitterManager sseManager;

    com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository workspaceRootRepository;

    com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;

    RunCheckpointService service;

    final List<RunCheckpoint> rows = new CopyOnWriteArrayList<>();

    ListAppender<ILoggingEvent> captureLog;

    @BeforeEach
    void setUp() {
        captureLog = new ListAppender<>();
        captureLog.start();
        ((Logger) LoggerFactory.getLogger(RunCheckpointService.class)).addAppender(captureLog);
        repository = mock(RunCheckpointRepository.class);
        client = mock(RuntimeCheckpointClient.class);
        chatRunRepository = mock(ChatRunRepository.class);
        sseManager = mock(SseEmitterManager.class);
        rows.clear();
        when(repository.findBySourceRunIdAndWorkspaceId(anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getSourceRunId().equals(invocation.getArgument(0))
                                && row.getWorkspaceId().equals(invocation.getArgument(1)))
                        .toList());
        when(repository.findBySourceRunIdAndWorkspaceIdAndRootId(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getSourceRunId().equals(invocation.getArgument(0))
                                && row.getWorkspaceId().equals(invocation.getArgument(1))
                                && java.util.Objects.equals(row.getRootId(), invocation.getArgument(2)))
                        .findFirst());
        when(repository.findByWorkspaceIdAndSliceRef(anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getWorkspaceId().equals(invocation.getArgument(0))
                                && java.util.Objects.equals(row.getSliceRef(), invocation.getArgument(1)))
                        .findFirst());
        when(repository.findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(anyString(), anyString()))
                .thenAnswer(invocation -> rows.stream()
                        .filter(row -> row.getWorkspaceId().equals(invocation.getArgument(0))
                                && !row.getState().equals(invocation.getArgument(1)))
                        .toList());
        when(repository.save(any(RunCheckpoint.class))).thenAnswer(invocation -> {
            RunCheckpoint row = invocation.getArgument(0);
            rows.removeIf(existing -> existing.getId().equals(row.getId()));
            rows.add(row);
            return row;
        });
        when(repository.markReverted(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    UUID id = invocation.getArgument(0);
                    for (RunCheckpoint row : rows) {
                        if (row.getId().equals(id) && isCaptured(row.getState())) {
                            return 1;
                        }
                    }
                    return 0;
                });
        when(repository.findDistinctRootIdsByWorkspaceId(anyString())).thenReturn(List.of());
        when(repository.markExpired(any(), any()))
                .thenAnswer(invocation -> {
                    UUID id = invocation.getArgument(0);
                    for (RunCheckpoint row : rows) {
                        if (row.getId().equals(id) && isCaptured(row.getState())) {
                            row.setState(RunCheckpoint.STATE_EXPIRED);
                            return 1;
                        }
                    }
                    return 0;
                });
        when(repository.countByWorkspaceId(anyString())).thenReturn(0L);
        when(repository.countSliceRefs(anyString())).thenReturn(0L);
        workspaceRootRepository = mock(
                com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository.class);
        service = new RunCheckpointService(repository, client, chatRunRepository,
                org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.chat.repository.SessionRepository.class),
                workspaceRootRepository, new ObjectMapper(), sseManager,
                mock(WorkspaceNestedReposService.class));
        workspaceRepository = mock(com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "workspaceRepository",
                workspaceRepository);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(any())).thenReturn(Optional.empty());
        when(workspaceRootRepository.findById(UUID.fromString(WORKING_ROOT_ID)))
                .thenReturn(Optional.of(rootRow(WORKING_ROOT_ID, (Instant) null)));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
        ((Logger) LoggerFactory.getLogger(RunCheckpointService.class)).detachAppender(captureLog);
        captureLog.stop();
    }

    void assertCaptureSummary(String counts) {
        assertTrue(captureLog.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("event=run_checkpoint_capture_summary")
                        && message.contains(counts)), "missing capture summary: " + counts);
    }

    static boolean isCaptured(String state) {
        return RunCheckpoint.STATE_CAPTURED.equals(state)
                || RunCheckpoint.STATE_ABNORMAL_CAPTURED.equals(state);
    }

    RunCheckpoint seedCapturedRow() {
        RunCheckpoint row = new RunCheckpoint();
        row.setId(UUID.randomUUID());
        row.setSourceRunId(RUN_ID);
        row.setWorkspaceId(WORKSPACE_ID);
        row.setRootId(WORKING_ROOT_ID);
        row.setState(RunCheckpoint.STATE_CAPTURED);
        row.setSliceRef(SLICE_REF);
        row.setChangedFiles("[{\"status\":\"M\",\"path\":\"src/a.txt\"}]");
        row.setCapturedAt(Instant.now());
        row.setSourceSessionId(SESSION_ID);
        row.setOpaqueNestedRepos("[]");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        rows.add(row);
        return row;
    }

    ChatRun runWithStatus(String status, String... extraRoots) {
        return runWithIdAndStatus(RUN_ID, status, extraRoots);
    }

    ChatRun runWithIdAndStatus(String runId, String status, String... extraRoots) {
        ChatRun run = new ChatRun(runId, SESSION_ID, USER_ID, WORKSPACE_ID,
                "idem-" + status + "-" + runId, "hash", "openai", "gpt-test", "none", status);
        com.cc01cc.p.xihe.cp.chat.entity.RunWorkingRootSnapshot workingRoot = run.getWorkingRoot();
        workingRoot.setRootId(UUID.fromString(WORKING_ROOT_ID));
        workingRoot.setHostPath("H:/ws/working");
        workingRoot.setSource("workspace_default");
        workingRoot.setResolvedAt(Instant.parse("2026-09-15T00:00:00Z"));
        var permissionSnapshot = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var roots = permissionSnapshot.putArray("roots");
        addFrozenRoot(roots, WORKING_ROOT_ID);
        for (String extraRoot : extraRoots) {
            addFrozenRoot(roots, extraRoot);
        }
        run.setPermissionSnapshot(permissionSnapshot);
        return run;
    }

    static void addFrozenRoot(tools.jackson.databind.node.ArrayNode roots, String rootId) {
        var root = roots.addObject();
        root.put("rootId", rootId);
        root.put("access", "write");
    }

    RuntimeCheckpointClient.CaptureResult captureOk(String sliceRef) {
        return new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK, RUN_ID, false,
                sliceRef, "ab12cd", "2026-09-15T00:00:00Z", RunCheckpoint.STATE_CAPTURED,
                List.of(new RuntimeCheckpointClient.ChangedFile("M", "src/a.txt")), List.of(), null, null);
    }

    RuntimeCheckpointClient.CaptureResult captureUnavailable(String reason) {
        return new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.UNAVAILABLE, RUN_ID,
                false, null, null, null, RunCheckpoint.STATE_DEGRADED, List.of(), List.of(), reason, null);
    }

    static String captureCallId(String runId) {
        return "run-terminal-capture:" + runId;
    }

    void assertPropagatedUnavailableReason(String reason) {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.UNAVAILABLE, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, reason));
        assertFalse(service.captureCheckpoint(RUN_ID));
        assertEquals(1, rows.size());
        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.get(0).getState());
        assertEquals(reason, rows.get(0).getUnrollableReason());
    }

    RuntimeCheckpointClient.RevertPreview previewOk() {
        return new RuntimeCheckpointClient.RevertPreview(RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.PreviewCounts(1, 0, 0),
                List.of(new RuntimeCheckpointClient.PreviewEntry("src/a.txt", "restore", "planned", null)),
                false, Map.of(), null, List.of());
    }

    RuntimeCheckpointClient.RevertResult revertOk(int restored, int failed, int suspectCount) {
        List<RuntimeCheckpointClient.ExecuteEntry> entries = new ArrayList<>();
        for (int i = 0; i < restored; i++) {
            entries.add(new RuntimeCheckpointClient.ExecuteEntry("r" + i + ".txt", "restored", null));
        }
        for (int i = 0; i < failed; i++) {
            entries.add(new RuntimeCheckpointClient.ExecuteEntry("f" + i + ".txt", "failed", "IO_ERROR"));
        }
        List<String> suspects = new ArrayList<>();
        for (int i = 0; i < suspectCount; i++) {
            suspects.add("suspect-" + i + ".txt");
        }
        return new RuntimeCheckpointClient.RevertResult(RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.ExecuteCounts(restored, 0, failed),
                entries, 12L, suspects, List.of(), Map.of(), null);
    }

    static final String SECONDARY_ROOT_ID = "33333333-3333-3333-3333-333333333333";

    com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot rootRow(String rootId, Instant deletedAt) {
        com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot root = new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot();
        root.setId(UUID.fromString(rootId));
        root.setWorkspaceId(UUID.fromString(WORKSPACE_ID));
        root.setDeletedAt(deletedAt);
        return root;
    }

    RuntimeCheckpointClient.RevertPreview previewOkDeletedRoot() {
        return new RuntimeCheckpointClient.RevertPreview(RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.PreviewCounts(2, 0, 0), List.of(), false, Map.of(), null, List.of());
    }
}
