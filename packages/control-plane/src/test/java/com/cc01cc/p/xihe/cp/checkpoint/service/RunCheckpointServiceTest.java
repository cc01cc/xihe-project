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
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0339 T0.4: workspace slice-checkpoint lifecycle — single terminal capture,
 * no-change omission, frozen degradation policy, domain-owned revert summaries and startup compensation.
 */
class RunCheckpointServiceTest {

    private static final String RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String WORKSPACE_ID = "22222222-2222-2222-2222-222222222222";
    private static final String WORKING_ROOT_ID = "66666666-6666-6666-6666-666666666666";
    private static final String USER_ID = "55555555-5555-5555-5555-555555555555";
    private static final String SESSION_ID = "44444444-4444-4444-4444-444444444444";
    private static final String SLICE_REF = "refs/xihe/slices/1757980000000-ab12cd";
    private static final String RAW_REQUEST_MARKER = "secret-revert-request-marker";

    private RunCheckpointRepository repository;
    private RuntimeCheckpointClient client;
    private ChatRunRepository chatRunRepository;
    private SseEmitterManager sseManager;
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository workspaceRootRepository;
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;
    private RunCheckpointService service;
    private final List<RunCheckpoint> rows = new CopyOnWriteArrayList<>();
    private ListAppender<ILoggingEvent> captureLog;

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

        // PLAN-0639 M8: one Run holds one row per captured root, so the (run, workspace)
        // lookup is a list and the idempotency lookup adds the root dimension.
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
        // PLAN-0641 T7.2：legacy-slice gate 通过 @Autowired **字段**读 workspace 仓储（构造器签名
        // 保持不变，真实 Spring 注入）。纯 Mockito 测试必须补这个字段，否则 revert 路径 NPE。
        // 这里返回空 workspace（legacy hostPath 形态由合成主根兜底），与本测试对 runtime 调用的桩一致。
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

    private void assertCaptureSummary(String counts) {
        assertTrue(captureLog.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("event=run_checkpoint_capture_summary")
                        && message.contains(counts)), "missing capture summary: " + counts);
    }

    private static boolean isCaptured(String state) {
        return RunCheckpoint.STATE_CAPTURED.equals(state)
                || RunCheckpoint.STATE_ABNORMAL_CAPTURED.equals(state);
    }

    private RunCheckpoint seedCapturedRow() {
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

    private ChatRun runWithStatus(String status, String... extraRoots) {
        return runWithIdAndStatus(RUN_ID, status, extraRoots);
    }

    private ChatRun runWithIdAndStatus(String runId, String status, String... extraRoots) {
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

    private static void addFrozenRoot(tools.jackson.databind.node.ArrayNode roots, String rootId) {
        var root = roots.addObject();
        root.put("rootId", rootId);
        root.put("access", "write");
    }

    private RuntimeCheckpointClient.CaptureResult captureOk(String sliceRef) {
        return new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK, RUN_ID, false,
                sliceRef, "ab12cd", "2026-09-15T00:00:00Z", RunCheckpoint.STATE_CAPTURED,
                List.of(new RuntimeCheckpointClient.ChangedFile("M", "src/a.txt")), List.of(), null, null);
    }

    private RuntimeCheckpointClient.CaptureResult captureUnavailable(String reason) {
        return new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.UNAVAILABLE, RUN_ID,
                false, null, null, null, RunCheckpoint.STATE_DEGRADED, List.of(), List.of(), reason, null);
    }

    private static String captureCallId(String runId) {
        return "run-terminal-capture:" + runId;
    }

    // ── PLAN-0338: terminal capture ─────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void terminalCaptureWritesCapturedRow() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(1, rows.size());
        RunCheckpoint row = rows.get(0);
        assertEquals(WORKING_ROOT_ID, row.getRootId());
        assertEquals(RunCheckpoint.STATE_CAPTURED, row.getState());
        assertEquals(SLICE_REF, row.getSliceRef());
        assertTrue(row.getChangedFiles().contains("src/a.txt"));
        assertFalse(row.getSourceSessionId().isBlank());
        assertNotNull(row.getCapturedAt());
        verify(client).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false);

    }

    @Test
    void captureWithoutFrozenWorkingRootFailsClosed() {
        ChatRun run = runWithStatus("succeeded");
        run.getWorkingRoot().setRootId(null);
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(run));

        assertFalse(service.captureCheckpoint(RUN_ID));
        assertTrue(rows.isEmpty());
        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
    }

    @Test
    void captureRejectsWorkingRootOutsideTheFrozenPermissionRoots() {
        ChatRun run = runWithStatus("succeeded");
        var permissionSnapshot = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        addFrozenRoot(permissionSnapshot.putArray("roots"), SECONDARY_ROOT_ID);
        run.setPermissionSnapshot(permissionSnapshot);
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(run));

        assertFalse(service.captureCheckpoint(RUN_ID));
        assertTrue(rows.isEmpty());
        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
    }

    // ── PLAN-0639 M8: one slice row per declared root ───────────────────────

    /**
     * M8's reason for existing: the same Run is captured once per declared root and
     * writes one row per root. Pre-M8 the second root never got a slice — the capture
     * call happened exactly once, for the workspace path.
     */
    @Test
    void terminalCaptureWritesOneRowPerDeclaredRoot() {
        String secondaryRoot = "33333333-3333-3333-3333-333333333333";
        String secondarySlice = "refs/xihe/slices/1757980000001-cd34ef";
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded", secondaryRoot)));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));
        when(client.capture(WORKSPACE_ID, secondaryRoot, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.OK, RUN_ID, false, secondarySlice,
                        "cd34ef", "2026-09-15T00:00:01Z", RunCheckpoint.STATE_CAPTURED,
                        List.of(new RuntimeCheckpointClient.ChangedFile("A", "vendor/lib/x.rs")),
                        List.of(), null, null));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(2, rows.size(), "one captured row per declared root");
        RunCheckpoint primaryRow = rows.stream()
                .filter(row -> WORKING_ROOT_ID.equals(row.getRootId())).findFirst().orElseThrow();
        RunCheckpoint secondaryRow = rows.stream()
                .filter(row -> secondaryRoot.equals(row.getRootId())).findFirst().orElseThrow();
        assertEquals(SLICE_REF, primaryRow.getSliceRef());
        assertEquals(secondarySlice, secondaryRow.getSliceRef());
        assertEquals(RunCheckpoint.STATE_CAPTURED, secondaryRow.getState(),
                "the secondary root keeps its own captured state");
        verify(client).capture(WORKSPACE_ID, secondaryRoot, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
    }

    /**
     * A failing secondary root must not block the primary one and must not abort the
     * loop: it records its own degraded row while the primary stays captured.
     */
    @Test
    void aFailingSecondaryRootDoesNotBlockThePrimaryRoot() {
        String secondaryRoot = "33333333-3333-3333-3333-333333333333";
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded", secondaryRoot)));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));
        when(client.capture(WORKSPACE_ID, secondaryRoot, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false))
                .thenThrow(new IllegalStateException("runtime unreachable for root"));

        assertTrue(service.captureCheckpoint(RUN_ID), "the primary root still captures");

        assertEquals(2, rows.size());
        assertEquals(RunCheckpoint.STATE_CAPTURED, rows.stream()
                .filter(row -> WORKING_ROOT_ID.equals(row.getRootId())).findFirst().orElseThrow()
                .getState());
        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.stream()
                .filter(row -> secondaryRoot.equals(row.getRootId())).findFirst().orElseThrow()
                .getState());
    }

    /** A single-root Run captures once at its frozen working root, never at workspaceId by convention. */
    @Test
    void singleRootCaptureUsesTheFrozenWorkingRoot() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(1, rows.size());
        assertEquals(WORKING_ROOT_ID, rows.get(0).getRootId());
        verify(client, times(1)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
    }

    @Test
    void terminalCapturePersistsOpaqueNestedRepos() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK,
                        RUN_ID, false, SLICE_REF, "ab12cd", "2026-09-15T00:00:00Z",
                        RunCheckpoint.STATE_CAPTURED,
                        List.of(new RuntimeCheckpointClient.ChangedFile("M", "src/a.txt")),
                        List.of("vendor/lib"), null, null));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(1, rows.size());
        assertEquals("[\"vendor/lib\"]", rows.get(0).getOpaqueNestedRepos());
        assertEquals(List.of("vendor/lib"), service.list(WORKSPACE_ID).get(0).opaqueNestedRepos());
    }

    @Test
    void abnormalTerminalCapturesAbnormalState() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("ambiguous")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), true))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK,
                        RUN_ID, false, SLICE_REF, "ab12cd", "2026-09-15T00:00:00Z",
                        RunCheckpoint.STATE_ABNORMAL_CAPTURED,
                        List.of(), List.of(), null, null));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(RunCheckpoint.STATE_ABNORMAL_CAPTURED, rows.get(0).getState());
        assertEquals(SESSION_ID, rows.get(0).getSourceSessionId());
    }

    @Test
    void succeededAndCancelledAreNormalTerminals() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("cancelled")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));

        verify(client).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false);
    }

    @Test
    void noChangeCaptureDoesNotWriteRowOrCountAsFailure() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK,
                        RUN_ID, true, null, null, null, RunCheckpoint.STATE_CAPTURED,
                        List.of(), List.of(), null, null));

        assertFalse(service.captureCheckpoint(RUN_ID));
        assertTrue(rows.isEmpty(), "a no-change capture must not create a slice row");
        assertCaptureSummary("roots=1 captured=0 failed=0 skipped=0 noChange=1");
    }

    @Test
    void captureSummaryDistinguishesMixedRootOutcomes() {
        String captured = "77777777-7777-7777-7777-777777777777";
        String failed = "88888888-8888-8888-8888-888888888888";
        String skipped = "99999999-9999-9999-9999-999999999999";
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded", captured, failed, skipped)));
        RunCheckpoint existing = seedCapturedRow();
        existing.setRootId(skipped);
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(RuntimeCheckpointClient.Outcome.OK,
                        RUN_ID, true, null, null, null, RunCheckpoint.STATE_CAPTURED,
                        List.of(), List.of(), null, null));
        when(client.capture(WORKSPACE_ID, captured, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));
        when(client.capture(WORKSPACE_ID, failed, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.captureCheckpoint(RUN_ID), "secondary capture does not persist primary");
        assertCaptureSummary("roots=4 captured=1 failed=1 skipped=1 noChange=1");
        verify(client, never()).capture(eq(WORKSPACE_ID), eq(skipped), anyString(), any(), any(), anyBoolean());
    }

    @Test
    void unavailableCaptureDegradesWithFrozenReason() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.UNAVAILABLE, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "git_unavailable"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertCaptureSummary("roots=1 captured=0 failed=1 skipped=0 noChange=0");

        assertEquals(1, rows.size());
        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.get(0).getState());
        assertEquals(RunCheckpointService.REASON_UNAVAILABLE, rows.get(0).getUnrollableReason());
    }

    @Test
    void nestedRepoLimitCaptureDegradesWithItsOwnReason() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.UNAVAILABLE, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "NESTED_REPO_LIMIT"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertEquals(1, rows.size());
        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.get(0).getState());
        assertEquals("NESTED_REPO_LIMIT", rows.get(0).getUnrollableReason());
    }

    @Test
    void gitUnavailableCaptureDegradesWithItsOwnReason() {
        assertPropagatedUnavailableReason("GIT_UNAVAILABLE");
    }

    @Test
    void gitTooOldCaptureDegradesWithItsOwnReason() {
        assertPropagatedUnavailableReason("GIT_TOO_OLD");
    }

    @Test
    void gitFailedCaptureDegradesWithItsOwnReason() {
        assertPropagatedUnavailableReason("GIT_FAILED");
    }

    @Test
    void workspaceUnknownCaptureDegradesWithItsOwnReason() {
        assertPropagatedUnavailableReason("WORKSPACE_UNKNOWN");
    }

    @Test
    void transportOutcomeDoesNotPropagateAnAllowlistedReason() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.TRANSPORT, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "GIT_FAILED"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertEquals(RunCheckpointService.REASON_UNAVAILABLE, rows.get(0).getUnrollableReason());
    }

    @Test
    void invalidRequestOutcomeIgnoresAnAllowlistedReason() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.INVALID_REQUEST, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "GIT_FAILED"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertEquals(RunCheckpointService.REASON_INVALID_REQUEST, rows.get(0).getUnrollableReason());
    }

    private void assertPropagatedUnavailableReason(String reason) {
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

    @Test
    void transportFailureDegradesInsteadOfThrowing() {        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.TRANSPORT, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "unreachable"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.get(0).getState());
        assertEquals(RunCheckpointService.REASON_UNAVAILABLE, rows.get(0).getUnrollableReason());
    }

    @Test
    void invalidCaptureRequestDegradesWithInvalidReason() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.INVALID_REQUEST, RUN_ID, false, null, null, null,
                        null, List.of(), List.of(), null, "CHECKPOINT_INVALID_REQUEST"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        assertEquals(RunCheckpoint.STATE_DEGRADED, rows.get(0).getState());
        assertEquals(RunCheckpointService.REASON_INVALID_REQUEST, rows.get(0).getUnrollableReason());
    }

    @Test
    void captureIsIdempotentPerRun() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));
        assertFalse(service.captureCheckpoint(RUN_ID), "a captured row must not capture twice");

        verify(client, times(1)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
        assertEquals(1, rows.size());
    }

    @Test
    void captureWithoutRunIsANoOp() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.empty());

        assertFalse(service.captureCheckpoint(RUN_ID));

        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
        assertTrue(rows.isEmpty());
    }

    @Test
    void unexpectedCaptureFailureIsSwallowed() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(repository.findBySourceRunIdAndWorkspaceId(anyString(), anyString()))
                .thenThrow(new IllegalStateException("checkpoint store down"));

        assertFalse(service.captureCheckpoint(RUN_ID));

        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
    }

    @Test
    void requestCaptureRunsAsynchronouslyAndNeverThrows() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        service.requestCapture(RUN_ID);

        verify(client, timeout(3000)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
    }

    @Test
    void requestCaptureForMissingRunNeverThrows() {
        service.requestCapture(RUN_ID);
        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
    }

    @Test
    void startupSweepCapturesTerminalRunWithoutRowOnce() {
        ChatRun terminal = runWithStatus("ambiguous");
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenReturn(List.of(terminal));
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(terminal));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), true))
                .thenReturn(captureOk(SLICE_REF));

        assertEquals(1, service.captureTerminalRuns());
        assertEquals(0, service.captureTerminalRuns(), "the sweep is idempotent");

        verify(client, times(1)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                captureCallId(RUN_ID), true);
        assertEquals(RunCheckpoint.STATE_CAPTURED, rows.get(0).getState());
    }

    @Test
    void startupSweepSkipsRunsThatAlreadyHaveARow() {
        seedCapturedRow();
        ChatRun terminal = runWithStatus("succeeded");
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenReturn(List.of(terminal));
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(terminal));

        assertEquals(0, service.captureTerminalRuns());

        verify(client, never()).capture(anyString(), anyString(), anyString(), any(), any(), anyBoolean());
    }

    @Test
    void startupSweepFailureNeverThrows() {
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenThrow(new IllegalStateException("checkpoint store down"));

        assertEquals(0, service.captureTerminalRuns());
    }

    /**
     * task-578: the sweep counter is what ops read ("how much did this round capture?") but it counts
     * Runs whose **primary** root persisted, so a multi-root Run whose primary root fails while a
     * secondary root is captured leaves a {@code captured} row in the table and still reports 0.
     */
    @Test
    void sweepCountsARunWhereOnlyTheSecondaryRootWasCaptured() {
        String secondaryRoot = "44444444-4444-4444-4444-444444444444";
        ChatRun terminal = runWithStatus("succeeded", secondaryRoot);
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenReturn(List.of(terminal));
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(terminal));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureUnavailable("root_unavailable"));
        when(client.capture(WORKSPACE_ID, secondaryRoot, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk("refs/xihe/slices/secondary-root"));

        assertEquals(1, service.captureTerminalRuns(),
                "a round that persisted a captured row must not report 0");
        assertTrue(rows.stream().anyMatch(row -> secondaryRoot.equals(row.getRootId())
                        && RunCheckpoint.STATE_CAPTURED.equals(row.getState())),
                "the table is the authority: the secondary root really was captured");
    }

    /**
     * task-591: a Run whose secondary root is already captured but whose primary root has no captured
     * row is selected again (the predicate is root-level), and the re-run writes **only** the missing
     * primary row — the captured secondary root is skipped, so the sweep stays idempotent.
     */
    @Test
    void sweepRefillsOnlyTheMissingPrimaryRoot() {
        String secondaryRoot = "55555555-5555-5555-5555-555555555555";
        RunCheckpoint secondary = new RunCheckpoint();
        secondary.setId(UUID.randomUUID());
        secondary.setSourceRunId(RUN_ID);
        secondary.setWorkspaceId(WORKSPACE_ID);
        secondary.setRootId(secondaryRoot);
        secondary.setState(RunCheckpoint.STATE_CAPTURED);
        secondary.setSliceRef("refs/xihe/slices/secondary-root");
        secondary.setChangedFiles("[]");
        secondary.setCapturedAt(Instant.now());
        secondary.setSourceSessionId(SESSION_ID);
        secondary.setOpaqueNestedRepos("[]");
        secondary.setCreatedAt(Instant.now());
        secondary.setUpdatedAt(Instant.now());
        rows.add(secondary);

        ChatRun terminal = runWithStatus("succeeded", secondaryRoot);
        when(chatRunRepository.findTerminalRunsWithoutPrimaryCheckpoint(any(), any()))
                .thenReturn(List.of(terminal));
        when(chatRunRepository.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(terminal));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertEquals(1, service.captureTerminalRuns());

        verify(client, times(1)).capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
        verify(client, never()).capture(WORKSPACE_ID, secondaryRoot, RUN_ID, USER_ID,
                captureCallId(RUN_ID), false);
        assertEquals(2, rows.size(), "only the missing primary root row is appended");
        assertTrue(rows.stream().anyMatch(row -> WORKING_ROOT_ID.equals(row.getRootId())
                        && RunCheckpoint.STATE_CAPTURED.equals(row.getState())),
                "the primary root row is what the re-run repairs");
    }

    @Test
    void checkpointCaptureDependsOnlyOnRunAndWorkspaceOwnership() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));

        assertEquals(1, rows.size());
    }

    // ── PLAN-0328 M3 W2: view / revert / file / git / retention ─────────────

    private RuntimeCheckpointClient.RevertPreview previewOk() {
        return new RuntimeCheckpointClient.RevertPreview(RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.PreviewCounts(1, 0, 0),
                List.of(new RuntimeCheckpointClient.PreviewEntry("src/a.txt", "restore", "planned", null)),
                false, Map.of(), null, List.of());
    }

    private RuntimeCheckpointClient.RevertResult revertOk(int restored, int failed, int suspectCount) {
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

    @Test
    void listWithoutRowsIsEmpty() {
        assertTrue(service.list(WORKSPACE_ID).isEmpty());
    }

    @Test
    void listCapsChangedFilesAndMarksTruncation() {
        RunCheckpoint row = seedCapturedRow();
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 25; i++) {
            if (i > 0) {
                json.append(",");
            }
            json.append("{\"status\":\"M\",\"path\":\"f").append(i).append(".txt\"}");
        }
        json.append("]");
        row.setChangedFiles(json.toString());

        RunCheckpointService.View view = service.list(WORKSPACE_ID).get(0);

        assertEquals(RunCheckpoint.STATE_CAPTURED, view.state());
        assertEquals(25, view.changedCount());
        assertEquals(20, view.changedFiles().size());
        assertEquals("f0.txt", view.changedFiles().get(0).path());
        assertTrue(view.truncated());
    }

    @Test
    void listProjectsRevertSummaryCounts() {
        RunCheckpoint row = seedCapturedRow();
        row.setRevertState(RunCheckpoint.REVERT_PARTIAL);
        row.setRevertedAt(Instant.parse("2026-09-15T10:00:00Z"));
        row.setRevertRef(SLICE_REF);
        row.setRevertSummary("{\"marker\":\"revert\",\"counts\":{\"restored\":2,\"deleted\":1,"
                + "\"failed\":0},\"sliceRef\":\"refs/xihe/slices/x\"}");

        RunCheckpointService.View view = service.list(WORKSPACE_ID).get(0);

        assertEquals(RunCheckpoint.REVERT_PARTIAL, view.revert().state());
        assertEquals(Instant.parse("2026-09-15T10:00:00Z"), view.revert().at());
        assertEquals(SLICE_REF, view.revert().ref());
        assertEquals(2, ((Number) view.revert().counts().get("restored")).intValue());
    }

    @Test
    void previewRevertBlocksMissingDegradedAndUncapturedRows() {
        RunCheckpointService.PreviewOutcome missing = service.previewRevert(WORKSPACE_ID, SLICE_REF);
        assertEquals(RunCheckpointService.Gate.NOT_AVAILABLE, missing.gate());
        assertEquals(RunCheckpointService.REASON_MISSING, missing.reason());

        RunCheckpoint degraded = seedCapturedRow();
        degraded.setState(RunCheckpoint.STATE_DEGRADED);
        degraded.setUnrollableReason(RunCheckpointService.REASON_UNAVAILABLE);
        RunCheckpointService.PreviewOutcome degradedOutcome =
                service.previewRevert(WORKSPACE_ID, SLICE_REF);
        assertEquals(RunCheckpointService.Gate.NOT_AVAILABLE, degradedOutcome.gate());
        assertEquals(RunCheckpointService.REASON_UNAVAILABLE, degradedOutcome.reason());

        degraded.setState(RunCheckpoint.STATE_CAPTURED);
        degraded.setUnrollableReason(null);
        verify(client, never()).previewRevert(anyString(), anyString(), anyString());
    }

    @Test
    void revertRefusesWhileARunIsActiveInTheWorkspace() {
        when(chatRunRepository.existsByWorkspaceIdAndStatusIn(eq(WORKSPACE_ID), any())).thenReturn(true);

        RunCheckpointService.PreviewOutcome preview = service.previewRevert(WORKSPACE_ID, SLICE_REF);
        assertEquals(RunCheckpointService.Gate.RUN_ACTIVE, preview.gate());
        assertEquals("RUN_ACTIVE", preview.reason());

        RunCheckpointService.RevertOutcome revert = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(RunCheckpointService.Gate.RUN_ACTIVE, revert.gate());
        assertEquals("RUN_ACTIVE", revert.reason());

        // The gate precedes slice resolution: no Runtime call is made.
        verify(client, never()).previewRevert(anyString(), anyString(), anyString());
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    /**
     * PLAN-0645 V9 (D45-09): the frozen judgement is workspace-level non-terminal **existence**,
     * so two concurrent in-flight runs are exactly the state the gate must hold on — for preview
     * and revert alike, and before any slice lookup or Runtime work. The query's frozen status set
     * is asserted directly: both runs (running / streaming / awaiting_approval) must be inside it,
     * otherwise a live run could slip past the gate.
     */
    @Test
    @SuppressWarnings("unchecked")
    void runActiveGateHoldsWithTwoInFlightRuns() {
        when(chatRunRepository.existsByWorkspaceIdAndStatusIn(eq(WORKSPACE_ID), any())).thenReturn(true);

        RunCheckpointService.PreviewOutcome preview = service.previewRevert(WORKSPACE_ID, SLICE_REF);
        assertEquals(RunCheckpointService.Gate.RUN_ACTIVE, preview.gate());
        assertEquals("RUN_ACTIVE", preview.reason());

        RunCheckpointService.RevertOutcome revert = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(RunCheckpointService.Gate.RUN_ACTIVE, revert.gate());
        assertEquals("RUN_ACTIVE", revert.reason());

        ArgumentCaptor<java.util.Collection<String>> statuses =
                ArgumentCaptor.forClass(java.util.Collection.class);
        verify(chatRunRepository, times(2))
                .existsByWorkspaceIdAndStatusIn(eq(WORKSPACE_ID), statuses.capture());
        for (java.util.Collection<String> queried : statuses.getAllValues()) {
            assertTrue(queried.contains("running") && queried.contains("streaming")
                            && queried.contains("awaiting_approval"),
                    "both in-flight runs must be inside the frozen non-terminal set: " + queried);
        }
        verify(client, never()).previewRevert(anyString(), anyString(), anyString());
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    @Test
    void previewRevertPassesSliceRefToRuntimePreview() {
        seedCapturedRow();
        when(client.previewRevert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF)).thenReturn(previewOk());

        RunCheckpointService.PreviewOutcome outcome = service.previewRevert(WORKSPACE_ID, SLICE_REF);

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        assertEquals(1, outcome.preview().counts().restore());
        assertEquals("planned", outcome.preview().entries().get(0).state());
        verify(client).previewRevert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF);
    }

    @Test
    void previewRevertFlipsCapturedRowToExpiredOnceWhenRuntimeSliceIsGone() {
        seedCapturedRow();
        when(client.previewRevert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF)).thenReturn(
                new RuntimeCheckpointClient.RevertPreview(RuntimeCheckpointClient.Outcome.NOT_FOUND,
                        null, null, List.of(), false, Map.of(), "http_404", List.of()));

        RunCheckpointService.PreviewOutcome first = service.previewRevert(WORKSPACE_ID, SLICE_REF);
        RunCheckpointService.PreviewOutcome second = service.previewRevert(WORKSPACE_ID, SLICE_REF);

        assertEquals(RunCheckpointService.Gate.NOT_AVAILABLE, first.gate());
        assertEquals(RunCheckpointService.REASON_EXPIRED, first.reason());
        assertEquals(RunCheckpoint.STATE_EXPIRED, rows.get(0).getState());
        assertEquals(RunCheckpointService.Gate.NOT_AVAILABLE, second.gate());
        assertEquals(RunCheckpointService.REASON_EXPIRED, second.reason());
        verify(repository, times(1)).markExpired(any(), any());
        verify(client, times(1)).previewRevert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF);
    }

    @Test
    void cleanupCallsRuntimeBeforeDeletingProjectionRows() {
        when(repository.findDistinctRootIdsByWorkspaceId(WORKSPACE_ID))
                .thenReturn(List.of("root-b", WORKSPACE_ID, "root-a"));
        when(client.cleanup(eq(WORKSPACE_ID), anyList())).thenReturn(
                new RuntimeCheckpointClient.CleanupResult(
                        RuntimeCheckpointClient.Outcome.OK, true, null, Map.of()));
        when(repository.deleteByWorkspaceId(WORKSPACE_ID)).thenReturn(3);

        RunCheckpointService.CleanupOutcome outcome = service.cleanup(WORKSPACE_ID);

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        assertTrue(outcome.removed());
        assertEquals(3, outcome.deletedRows());
        InOrder order = inOrder(repository, client);
        order.verify(repository).findDistinctRootIdsByWorkspaceId(WORKSPACE_ID);
        order.verify(client).cleanup(WORKSPACE_ID,
                List.of(WORKSPACE_ID, "root-a", "root-b"));
        order.verify(repository).deleteByWorkspaceId(WORKSPACE_ID);
    }

    @Test
    void cleanupFailureLeavesProjectionRowsForRetry() {
        when(client.cleanup(eq(WORKSPACE_ID), anyList())).thenReturn(
                new RuntimeCheckpointClient.CleanupResult(
                        RuntimeCheckpointClient.Outcome.UNAVAILABLE, false, "runtime_down", Map.of()));

        RunCheckpointService.CleanupOutcome outcome = service.cleanup(WORKSPACE_ID);

        assertEquals(RunCheckpointService.Gate.UNAVAILABLE, outcome.gate());
        assertEquals("runtime_down", outcome.reason());
        verify(repository, never()).deleteByWorkspaceId(anyString());
    }

    @Test
    void cleanupBusyLeavesProjectionRowsForRetry() {
        when(client.cleanup(eq(WORKSPACE_ID), anyList())).thenReturn(
                new RuntimeCheckpointClient.CleanupResult(
                        RuntimeCheckpointClient.Outcome.CLEANUP_BUSY, false, "CHECKPOINT_BUSY",
                        Map.of("code", "CHECKPOINT_BUSY")));

        RunCheckpointService.CleanupOutcome outcome = service.cleanup(WORKSPACE_ID);

        assertEquals(RunCheckpointService.Gate.CLEANUP_BUSY, outcome.gate());
        verify(repository, never()).deleteByWorkspaceId(anyString());
    }

    @Test
    void cleanupRootLookupFailureNeverCallsRuntimeOrDeletesRows() {
        when(repository.findDistinctRootIdsByWorkspaceId(WORKSPACE_ID))
                .thenThrow(new IllegalStateException("projection unavailable"));

        RunCheckpointService.CleanupOutcome outcome = service.cleanup(WORKSPACE_ID);

        assertEquals(RunCheckpointService.Gate.UNAVAILABLE, outcome.gate());
        assertEquals("PROJECTION_LOOKUP_FAILED", outcome.reason());
        verify(client, never()).cleanup(anyString(), anyList());
        verify(repository, never()).deleteByWorkspaceId(anyString());
    }

    @Test
    void revertHappyPathRecordsRolledBackOperationRecordAndAttemptCount() {
        seedCapturedRow();
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(RAW_REQUEST_MARKER), false, List.of()))
                .thenReturn(revertOk(2, 0, 0));

        RunCheckpointService.RevertOutcome outcome = service.revert(
                WORKSPACE_ID, SLICE_REF, List.of(RAW_REQUEST_MARKER), false, List.of());

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        RunCheckpoint row = rows.get(0);
        assertEquals(RunCheckpoint.REVERT_ROLLED_BACK, row.getRevertState());
        assertEquals(SLICE_REF, row.getRevertRef());
        assertEquals(1, row.getRevertAttemptCount());
        assertNotNull(row.getRevertedAt());
        verify(repository).markReverted(eq(row.getId()), eq(RunCheckpoint.REVERT_ROLLED_BACK),
                eq(SLICE_REF), any(), any());

        String summary = row.getRevertSummary();
        assertTrue(summary.contains("\"checkpointId\":\"" + row.getId() + "\""));
        assertTrue(summary.contains("\"sliceRef\":\"" + SLICE_REF + "\""));
        assertTrue(summary.contains("\"allowedBy\":\"user_ui\""));
        assertTrue(summary.contains("\"restored\":2"));
        assertTrue(summary.contains("\"reason\":null"));
        assertFalse(summary.contains(RAW_REQUEST_MARKER));
        assertFalse(summary.contains("arguments"));
        assertFalse(summary.contains("details"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(sseManager).send(eq(SESSION_ID), eq("run_checkpoint"), payload.capture());
        assertEquals(RunCheckpoint.STATE_CAPTURED, payload.getValue().get("state"));
        assertEquals(RUN_ID, payload.getValue().get("runId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> revert = (Map<String, Object>) payload.getValue().get("revert");
        assertEquals(RunCheckpoint.REVERT_ROLLED_BACK, revert.get("state"));
        // PLAN-0645 V8: `run_checkpoint` is producer-less — it must keep using the participant-less
        // send, so a client can never mistake it for a run's attributed output.
        verify(sseManager, never()).send(eq(SESSION_ID), eq("run_checkpoint"), any(), any());
    }

    @Test
    void revertPartialRecordsPartialStateAndCappedSuspects() {
        seedCapturedRow();
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF,
                List.of("c0.txt", RAW_REQUEST_MARKER), false, List.of()))
                .thenReturn(revertOk(1, 2, 25));

        RunCheckpointService.RevertOutcome outcome = service.revert(
                WORKSPACE_ID, SLICE_REF, List.of("c0.txt", RAW_REQUEST_MARKER), false, List.of());

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        RunCheckpoint row = rows.get(0);
        assertEquals(RunCheckpoint.REVERT_PARTIAL, row.getRevertState());
        String summary = row.getRevertSummary();
        assertTrue(summary.contains("\"reason\":\"FAILED\""));
        assertTrue(summary.contains("\"failed\":2"));
        long suspectCount = summary.split("\"suspect-", -1).length - 1;
        assertEquals(20, suspectCount, "suspects are capped at 20 in the checkpoint summary");
        assertFalse(summary.contains(RAW_REQUEST_MARKER));
        assertFalse(summary.contains("arguments"));
        assertFalse(summary.contains("details"));
    }

    @Test
    void revertWithFailuresStoresDomainSummary() {
        seedCapturedRow();
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(1, 2, 0));

        RunCheckpointService.RevertOutcome outcome = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        RunCheckpoint row = rows.get(0);
        assertEquals(RunCheckpoint.REVERT_PARTIAL, row.getRevertState());
        assertTrue(row.getRevertSummary().contains("\"reason\":\"FAILED\""));
    }

    /**
     * task-548 判据①②：回滚路径**真的**写了审计（谁 / 哪个 checkpoint / 结果）。这条用例存在的理由：
     * 审计组件为 null 时其余用例照样全绿 —— 不钉住接线，「构件存在但不在产品路径上」会再来一次。
     */
    @Test
    void revertWritesAuditRowWithWhoCheckpointAndResult() {
        seedCapturedRow();
        com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit audit =
                mock(com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit.class);
        service.setRevertAudit(audit);
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(1, 2, 0));

        RunCheckpointService.RevertOutcome outcome =
                service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate());
        RunCheckpoint row = rows.get(0);
        verify(audit, times(1)).reverted(any(), eq(WORKSPACE_ID), anyString(),
                eq(row.getRevertState()), eq(SLICE_REF), anyInt(), anyInt(), anyInt(), anyInt());
    }

    /**
     * 三态之二：记账被跳过（状态被并发改过）仍要留行，但结果标 skipped ——
     * 审计记的是「谁尝试做了什么」，跳过不等于没发生；标成 skipped 才是准确记录。
     */
    @Test
    void skippedBookkeepingWritesRowWithResultSkipped() {
        seedCapturedRow();
        com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit audit =
                mock(com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit.class);
        service.setRevertAudit(audit);
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(0, 0, 0));
        when(repository.markReverted(any(), anyString(), any(), any(), any())).thenReturn(0);

        service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        verify(audit, times(1)).reverted(any(), eq(WORKSPACE_ID), anyString(), eq("skipped"),
                eq(SLICE_REF), eq(0), eq(0), anyInt(), anyInt());
    }

    /** 组件没注入时也要留痕：计数 + 可 grep 事件名，否则这只回滚在审计面里彻底消失。 */
    @Test
    void unwiredAuditComponentIsCounted() {
        seedCapturedRow();
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(1, 0, 0));

        service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(1, service.revertAuditUnwiredCount(), "未接线必须计数，不能静默");
    }

    /** 三态之三：记账抛错（效果已发生）⇒ 结果标 failed，回滚本身不因此改判。 */
    @Test
    void bookkeepingFailureWritesRowWithResultFailed() {
        seedCapturedRow();
        com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit audit =
                mock(com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit.class);
        service.setRevertAudit(audit);
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(1, 0, 0));
        when(repository.markReverted(any(), anyString(), any(), any(), any()))
                .thenThrow(new IllegalStateException("db down"));

        RunCheckpointService.RevertOutcome outcome =
                service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate(), "记账失败不得把回滚改判成失败");
        verify(audit, times(1)).reverted(any(), eq(WORKSPACE_ID), anyString(), eq("failed"),
                eq(SLICE_REF), eq(0), eq(0), anyInt(), anyInt());
    }

    @Test
    void revertMapsRuntimeFailureGates() {
        RunCheckpoint row = seedCapturedRow();

        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of())).thenReturn(
                new RuntimeCheckpointClient.RevertResult(
                        RuntimeCheckpointClient.Outcome.TYPE_CHANGES_UNACKNOWLEDGED,
                        null, null, List.of(), 0L, List.of(), List.of(), Map.of(),
                        "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED"));
        RunCheckpointService.RevertOutcome conflicts = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(RunCheckpointService.Gate.TYPE_CHANGES_UNACKNOWLEDGED, conflicts.gate());

        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of())).thenReturn(
                new RuntimeCheckpointClient.RevertResult(RuntimeCheckpointClient.Outcome.RESTORE_LOCKED,
                        null, null, List.of(), 0L, List.of(), List.of(), Map.of(), "CHECKPOINT_RESTORE_LOCKED"));
        RunCheckpointService.RevertOutcome locked = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(RunCheckpointService.Gate.RESTORE_LOCKED, locked.gate());

        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of())).thenReturn(
                new RuntimeCheckpointClient.RevertResult(RuntimeCheckpointClient.Outcome.TRANSPORT,
                        null, null, List.of(), 0L, List.of(), List.of(), Map.of(), "unreachable"));
        RunCheckpointService.RevertOutcome transport = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(RunCheckpointService.Gate.UNAVAILABLE, transport.gate());
        assertEquals(RunCheckpointService.REASON_UNAVAILABLE, transport.reason());
        assertEquals(RunCheckpoint.STATE_CAPTURED, row.getState(), "failed reverts leave the row captured");
        assertEquals(RunCheckpoint.REVERT_NONE, row.getRevertState());
    }

    @Test
    void revertOnMissingRowNeverCallsRuntime() {
        RunCheckpointService.RevertOutcome outcome = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.NOT_AVAILABLE, outcome.gate());
        assertEquals(RunCheckpointService.REASON_MISSING, outcome.reason());
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    // ── PLAN-0639 D39-3: a soft-deleted root freezes execute-revert, preview stays readable ──

    private static final String SECONDARY_ROOT_ID = "33333333-3333-3333-3333-333333333333";

    private com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot rootRow(String rootId, Instant deletedAt) {
        com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot root = new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot();
        root.setId(UUID.fromString(rootId));
        root.setWorkspaceId(UUID.fromString(WORKSPACE_ID));
        root.setDeletedAt(deletedAt);
        return root;
    }

    private RuntimeCheckpointClient.RevertPreview previewOkDeletedRoot() {
        return new RuntimeCheckpointClient.RevertPreview(RuntimeCheckpointClient.Outcome.OK, SLICE_REF,
                new RuntimeCheckpointClient.PreviewCounts(2, 0, 0), List.of(), false, Map.of(), null, List.of());
    }

    @Test
    void revertOfADeletedRootIsRefusedWithRootDeleted() {
        RunCheckpoint row = seedCapturedRow();
        row.setRootId(SECONDARY_ROOT_ID);
        when(workspaceRootRepository.findById(UUID.fromString(SECONDARY_ROOT_ID)))
                .thenReturn(Optional.of(rootRow(SECONDARY_ROOT_ID, Instant.now())));

        RunCheckpointService.RevertOutcome outcome = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.ROOT_DELETED, outcome.gate());
        assertEquals("ROOT_DELETED", outcome.reason());
        assertEquals(SECONDARY_ROOT_ID, outcome.details().get("rootId"));
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    @Test
    void revertOfAnUnknownRootFailsClosed() {
        RunCheckpoint row = seedCapturedRow();
        row.setRootId(SECONDARY_ROOT_ID);
        when(workspaceRootRepository.findById(UUID.fromString(SECONDARY_ROOT_ID)))
                .thenReturn(Optional.empty());

        RunCheckpointService.RevertOutcome outcome = service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());

        assertEquals(RunCheckpointService.Gate.ROOT_DELETED, outcome.gate(),
                "a historical root that no longer exists must not be restored");
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    @Test
    void previewRevertOfADeletedRootStaysReadable() {
        RunCheckpoint row = seedCapturedRow();
        row.setRootId(SECONDARY_ROOT_ID);
        when(workspaceRootRepository.findById(UUID.fromString(SECONDARY_ROOT_ID)))
                .thenReturn(Optional.of(rootRow(SECONDARY_ROOT_ID, Instant.now())));
        when(client.previewRevert(WORKSPACE_ID, SECONDARY_ROOT_ID, SLICE_REF)).thenReturn(previewOkDeletedRoot());

        RunCheckpointService.PreviewOutcome outcome = service.previewRevert(WORKSPACE_ID, SLICE_REF);

        assertEquals(RunCheckpointService.Gate.OK, outcome.gate(),
                "frozen slices of a deleted root stay readable for preview/diff");
        assertNotNull(outcome.preview());
    }

    @Test
    void checkpointFileMapsOutcomes() {
        seedCapturedRow();
        when(client.checkpointBlob(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, "src/a.txt")).thenReturn(
                new RuntimeCheckpointClient.BlobResult(RuntimeCheckpointClient.Outcome.OK, "src/a.txt",
                        SLICE_REF, "hello", null, Map.of()));
        RunCheckpointService.FileOutcome ok = service.checkpointFile(WORKSPACE_ID, "src/a.txt", SLICE_REF);
        assertEquals(RunCheckpointService.Gate.OK, ok.gate());
        assertEquals("hello", ok.content());

        when(client.checkpointBlob(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, "big.bin")).thenReturn(
                new RuntimeCheckpointClient.BlobResult(RuntimeCheckpointClient.Outcome.TOO_LARGE,
                        "big.bin", SLICE_REF, null, "http_413",
                        Map.of("path", "big.bin", "size", 2, "max", 1)));
        RunCheckpointService.FileOutcome tooLarge = service.checkpointFile(WORKSPACE_ID, "big.bin", SLICE_REF);
        assertEquals(RunCheckpointService.Gate.TOO_LARGE, tooLarge.gate());
        assertEquals("big.bin", tooLarge.details().get("path"));

        when(client.checkpointBlob(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, "missing.txt")).thenReturn(
                new RuntimeCheckpointClient.BlobResult(RuntimeCheckpointClient.Outcome.NOT_FOUND,
                        "missing.txt", SLICE_REF, null, "http_404", Map.of()));
        RunCheckpointService.FileOutcome missing = service.checkpointFile(WORKSPACE_ID, "missing.txt", SLICE_REF);
        assertEquals(RunCheckpointService.Gate.FILE_NOT_FOUND, missing.gate());
        assertEquals(RunCheckpoint.STATE_CAPTURED, rows.get(0).getState(),
                "a missing blob path must never expire the checkpoint row");
    }

    @Test
    void gitStatusAndGcMapRuntimeOutcomes() {
        when(client.workspaceGitStatus(WORKSPACE_ID)).thenReturn(new RuntimeCheckpointClient.GitStatusResult(
                RuntimeCheckpointClient.Outcome.OK, true,
                List.of(new RuntimeCheckpointClient.GitStatusEntry("M", "a.txt")), null));
        RunCheckpointService.GitStatusOutcome status = service.gitStatus(WORKSPACE_ID);
        assertEquals(RunCheckpointService.Gate.OK, status.gate());
        assertTrue(status.isRepository());
        assertEquals(1, status.entries().size());

        when(client.workspaceGitStatus(WORKSPACE_ID)).thenReturn(new RuntimeCheckpointClient.GitStatusResult(
                RuntimeCheckpointClient.Outcome.UNAVAILABLE, false, List.of(), "git_unavailable"));
        RunCheckpointService.GitStatusOutcome degraded = service.gitStatus(WORKSPACE_ID);
        assertEquals(RunCheckpointService.Gate.UNAVAILABLE, degraded.gate());
        assertEquals("git_unavailable", degraded.reason());

        when(client.gc(WORKSPACE_ID)).thenReturn(new RuntimeCheckpointClient.GcResult(
                RuntimeCheckpointClient.Outcome.OK, Map.of("deleted", 2), null));
        RunCheckpointService.GcOutcome gc = service.gc(WORKSPACE_ID);
        assertEquals(RunCheckpointService.Gate.OK, gc.gate());
        assertEquals(2, ((Number) gc.counts().get("deleted")).intValue());

        when(client.gc(WORKSPACE_ID)).thenReturn(new RuntimeCheckpointClient.GcResult(
                RuntimeCheckpointClient.Outcome.TRANSPORT, Map.of(), "unreachable"));
        assertEquals(RunCheckpointService.Gate.UNAVAILABLE, service.gc(WORKSPACE_ID).gate());
    }

    @Test
    void retentionReturnsConstantsAndCounts() {
        when(repository.countByWorkspaceId(WORKSPACE_ID)).thenReturn(7L);
        when(repository.countSliceRefs(WORKSPACE_ID)).thenReturn(5L);

        RunCheckpointService.RetentionView view = service.retention(WORKSPACE_ID);

        assertEquals(50, view.maxRuns());
        assertEquals(30, view.ttlDays());
        assertTrue(view.unsealedNeverDeleted());
        assertEquals(7, view.currentRuns());
        assertEquals(5, view.currentRefs());
    }

    @Test
    @SuppressWarnings("unchecked")
    void capturedAndDegradedRowsEmitRunCheckpointSse() {
        when(chatRunRepository.findById(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runWithStatus("succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, RUN_ID, USER_ID, captureCallId(RUN_ID), false))
                .thenReturn(captureOk(SLICE_REF));

        assertTrue(service.captureCheckpoint(RUN_ID));

        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(sseManager).send(eq(SESSION_ID), eq("run_checkpoint"), payload.capture());
        assertEquals(RunCheckpoint.STATE_CAPTURED, payload.getValue().get("state"));
        assertEquals(1, payload.getValue().get("changedCount"));

        String otherRun = "99999999-9999-9999-9999-999999999999";
        when(chatRunRepository.findById(UUID.fromString(otherRun)))
                .thenReturn(Optional.of(runWithIdAndStatus(otherRun, "succeeded")));
        when(client.capture(WORKSPACE_ID, WORKING_ROOT_ID, otherRun, USER_ID, captureCallId(otherRun), false))
                .thenReturn(new RuntimeCheckpointClient.CaptureResult(
                        RuntimeCheckpointClient.Outcome.UNAVAILABLE, otherRun, false, null, null, null,
                        null, List.of(), List.of(), null, "git_unavailable"));

        assertFalse(service.captureCheckpoint(otherRun));

        ArgumentCaptor<Map<String, Object>> degradedPayload = ArgumentCaptor.forClass(Map.class);
        verify(sseManager, times(2)).send(eq(SESSION_ID), eq("run_checkpoint"), degradedPayload.capture());
        assertEquals(RunCheckpoint.STATE_DEGRADED, degradedPayload.getAllValues().get(1).get("state"));
        assertEquals(RunCheckpointService.REASON_UNAVAILABLE,
                degradedPayload.getAllValues().get(1).get("unrollableReason"));
    }
}
