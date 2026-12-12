package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunCheckpointServiceRevertTest extends RunCheckpointServiceTestBase {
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
        verify(client, never()).previewRevert(anyString(), anyString(), anyString());
        verify(client, never()).revert(anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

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

    @Test
    void unwiredAuditComponentIsCounted() {
        seedCapturedRow();
        when(client.revert(WORKSPACE_ID, WORKING_ROOT_ID, SLICE_REF, List.of(), false, List.of()))
                .thenReturn(revertOk(1, 0, 0));
        service.revert(WORKSPACE_ID, SLICE_REF, List.of(), false, List.of());
        assertEquals(1, service.revertAuditUnwiredCount(), "未接线必须计数，不能静默");
    }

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
