package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunCheckpointServiceTest extends RunCheckpointServiceTestBase {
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
}
