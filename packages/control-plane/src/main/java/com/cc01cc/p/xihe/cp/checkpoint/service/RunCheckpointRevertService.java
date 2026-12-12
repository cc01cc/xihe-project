package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.workspace.service.LegacySliceBoundary;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/** Revert preview, apply, retention and cleanup. */
final class RunCheckpointRevertService {
    private static final Logger logger = LoggerFactory.getLogger(RunCheckpointService.class);
    private final RunCheckpointService owner;
    private final RunCheckpointRepository checkpoints;
    private final RuntimeCheckpointClient runtime;
    private final ChatRunRepository chatRuns;
    private final WorkspaceRootRepository workspaceRoots;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sseManager;

    RunCheckpointRevertService(RunCheckpointService owner, RunCheckpointRepository checkpoints,
                               RuntimeCheckpointClient runtime, ChatRunRepository chatRuns,
                               WorkspaceRootRepository workspaceRoots, ObjectMapper objectMapper,
                               SseEmitterManager sseManager) {
        this.owner = owner;
        this.checkpoints = checkpoints;
        this.runtime = runtime;
        this.chatRuns = chatRuns;
        this.workspaceRoots = workspaceRoots;
        this.objectMapper = objectMapper;
        this.sseManager = sseManager;
    }
    public RunCheckpointService.PreviewOutcome previewRevert(String workspaceId, String sliceRef) {
        if (hasActiveRun(workspaceId)) {
            return new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.RUN_ACTIVE, "RUN_ACTIVE", null, Map.of());
        }
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        RunCheckpointService.GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new RunCheckpointService.PreviewOutcome(verdict.gate(), verdict.reason(), null, Map.of());
        }
        RunCheckpoint capturedRow = Objects.requireNonNull(row);
        String previewRoot = wireRootId(capturedRow);
        RuntimeCheckpointClient.RevertPreview preview =
                runtime.previewRevert(workspaceId, previewRoot, sliceRef);
        return switch (preview.outcome()) {
            case OK -> {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("opaqueNestedRepos", owner.parseStringList(capturedRow.getOpaqueNestedRepos()));
                details.put("descendantsAffected", owner.viewSupport.computeDescendantsAffected(capturedRow));
                yield new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.OK, null, preview, details);
            }
            case TYPE_CHANGES_UNACKNOWLEDGED -> new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.TYPE_CHANGES_UNACKNOWLEDGED,
                    "TYPE_CHANGES_UNACKNOWLEDGED", null, Map.of());
            case RESTORE_LOCKED -> new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.RESTORE_LOCKED, "RESTORE_LOCKED", null, Map.of());
            case UNAVAILABLE -> new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.UNAVAILABLE,
                    RunCheckpointService.valueOrDefault(preview.reason(), RunCheckpointService.REASON_UNAVAILABLE), null, Map.of());
            case NOT_FOUND -> {
                expireCapturedRow(capturedRow);
                yield new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_EXPIRED, null, Map.of());
            }
            default -> new RunCheckpointService.PreviewOutcome(RunCheckpointService.Gate.UNAVAILABLE, RunCheckpointService.REASON_UNAVAILABLE, null, Map.of());
        };
    }
    public RunCheckpointService.RevertOutcome revert(String workspaceId, String sliceRef,
                                List<String> acknowledgeTypeChanges, boolean force,
                                List<String> acknowledgeNestedRepos) {
        String actorUserId = com.cc01cc.p.xihe.cp.config.TenantContext.getUserId();
        if (hasActiveRun(workspaceId)) {
            return new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.RUN_ACTIVE, "RUN_ACTIVE", null, Map.of());
        }
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        RunCheckpointService.GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new RunCheckpointService.RevertOutcome(verdict.gate(), verdict.reason(), null, Map.of());
        }
        RunCheckpoint capturedRow = Objects.requireNonNull(row);
        if (rootWasDeleted(capturedRow)) {
            return new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.ROOT_DELETED, "ROOT_DELETED", null,
                    Map.of("rootId", capturedRow.getRootId()));
        }
        List<LegacySliceBoundary.LegacyRoot> legacyRoots = owner.viewSupport.legacySliceConflicts(capturedRow);
        if (!legacyRoots.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("sliceCapturedAt", capturedRow.getCapturedAt());
            details.put("legacyRoots", legacyRoots.stream()
                    .map(root -> {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("rootId", root.rootId());
                        entry.put("path", root.path());
                        entry.put("declaredAt", root.declaredAt());
                        return entry;
                    })
                    .toList());
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_legacy_slice_refused "
                            + "workspaceId={} sliceRef={} childRoots={}",
                    workspaceId, sliceRef, legacyRoots.size());
            return new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.CROSS_ROOT_LEGACY_SLICE, "CROSS_ROOT_LEGACY_SLICE",
                    null, details);
        }
        String revertRoot = wireRootId(capturedRow);
        RuntimeCheckpointClient.RevertResult result = runtime.revert(
                workspaceId, revertRoot, sliceRef, acknowledgeTypeChanges, force,
                acknowledgeNestedRepos);
        return switch (result.outcome()) {
            case OK -> {
                recordRevert(capturedRow, result, actorUserId);
                if (force) {
                    List<String> dirtyRepos = result.nestedRepoAffected().stream()
                            .filter(RuntimeCheckpointClient.NestedRepoAffected::dirty)
                            .map(RuntimeCheckpointClient.NestedRepoAffected::repoPath)
                            .toList();
                    if (!dirtyRepos.isEmpty()) {
                        owner.auditLogger.recordDurableChange(null,
                                workspaceId, "nested_repo_force_revert", "run_checkpoint",
                                String.valueOf(capturedRow.getId()),
                                "sliceRef=" + sliceRef + " repos=" + dirtyRepos);
                    }
                }
                yield new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.OK, null, result,
                        Map.of("descendantsAffected", owner.viewSupport.computeDescendantsAffected(capturedRow)));
            }
            case TYPE_CHANGES_UNACKNOWLEDGED -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.TYPE_CHANGES_UNACKNOWLEDGED,
                    "TYPE_CHANGES_UNACKNOWLEDGED", null, Map.of());
            case NESTED_REPO_DIRTY -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.NESTED_REPO_DIRTY,
                    "NESTED_REPO_DIRTY", null, RunCheckpointViewService.problemDetails(result.problem(), "nestedRepos"));
            case NESTED_REPO_UNCONFIRMED -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.NESTED_REPO_UNCONFIRMED,
                    "NESTED_REPO_UNCONFIRMED", null, RunCheckpointViewService.problemDetails(result.problem(), "nestedRepos"));
            case RESTORE_LOCKED -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.RESTORE_LOCKED, "RESTORE_LOCKED", null, Map.of());
            case UNAVAILABLE -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.UNAVAILABLE,
                    RunCheckpointService.valueOrDefault(result.reason(), RunCheckpointService.REASON_UNAVAILABLE), null, Map.of());
            case NOT_FOUND -> {
                expireCapturedRow(capturedRow);
                yield new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_EXPIRED, null, Map.of());
            }
            default -> new RunCheckpointService.RevertOutcome(RunCheckpointService.Gate.UNAVAILABLE, RunCheckpointService.REASON_UNAVAILABLE, null, Map.of());
        };
    }
    public RunCheckpointService.FileOutcome checkpointFile(String workspaceId, String path, String sliceRef) {
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        RunCheckpointService.GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new RunCheckpointService.FileOutcome(verdict.gate(), verdict.reason(), null, null, Map.of());
        }
        String blobRoot = wireRootId(row);
        RuntimeCheckpointClient.BlobResult blob =
                runtime.checkpointBlob(workspaceId, blobRoot, sliceRef, path);
        return switch (blob.outcome()) {
            case OK -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.OK, null, blob.content(), blob.path(), Map.of());
            case INVALID_REQUEST -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.INVALID_REQUEST, RunCheckpointService.REASON_INVALID_REQUEST,
                    null, null, Map.of());
            case TOO_LARGE -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.TOO_LARGE, RunCheckpointService.REASON_TOO_LARGE, null, null,
                    RunCheckpointViewService.problemDetails(blob.problem(), "path", "size", "max"));
            case NOT_FOUND -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.FILE_NOT_FOUND, "FILE_NOT_FOUND", null, null, Map.of());
            case UNAVAILABLE -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.UNAVAILABLE,
                    RunCheckpointService.valueOrDefault(blob.reason(), RunCheckpointService.REASON_UNAVAILABLE), null, null, Map.of());
            default -> new RunCheckpointService.FileOutcome(RunCheckpointService.Gate.UNAVAILABLE, RunCheckpointService.REASON_UNAVAILABLE, null, null, Map.of());
        };
    }
    public RunCheckpointService.GitStatusOutcome gitStatus(String workspaceId) {
        RuntimeCheckpointClient.GitStatusResult result = runtime.workspaceGitStatus(workspaceId);
        return switch (result.outcome()) {
            case OK -> new RunCheckpointService.GitStatusOutcome(RunCheckpointService.Gate.OK, null, result.isRepository(), result.entries());
            case INVALID_REQUEST -> new RunCheckpointService.GitStatusOutcome(RunCheckpointService.Gate.INVALID_REQUEST,
                    RunCheckpointService.REASON_INVALID_REQUEST, false, List.of());
            case UNAVAILABLE -> new RunCheckpointService.GitStatusOutcome(RunCheckpointService.Gate.UNAVAILABLE,
                    RunCheckpointService.valueOrDefault(result.reason(), RunCheckpointService.REASON_UNAVAILABLE), false, List.of());
            default -> new RunCheckpointService.GitStatusOutcome(RunCheckpointService.Gate.UNAVAILABLE, RunCheckpointService.REASON_UNAVAILABLE, false, List.of());
        };
    }
    public RunCheckpointService.RetentionView retention(String workspaceId) {
        long slices = checkpoints.countByWorkspaceId(workspaceId);
        long refs = checkpoints.countSliceRefs(workspaceId);
        return new RunCheckpointService.RetentionView(RunCheckpointService.RETENTION_MAX_RUNS, RunCheckpointService.RETENTION_TTL_DAYS, true, slices, refs);
    }
    public RunCheckpointService.GcOutcome gc(String workspaceId) {
        RuntimeCheckpointClient.GcResult result = runtime.gc(workspaceId);
        return switch (result.outcome()) {
            case OK -> new RunCheckpointService.GcOutcome(RunCheckpointService.Gate.OK, null, result.counts());
            case UNAVAILABLE -> new RunCheckpointService.GcOutcome(RunCheckpointService.Gate.UNAVAILABLE,
                    RunCheckpointService.valueOrDefault(result.reason(), RunCheckpointService.REASON_UNAVAILABLE), Map.of());
            default -> new RunCheckpointService.GcOutcome(RunCheckpointService.Gate.UNAVAILABLE, RunCheckpointService.REASON_UNAVAILABLE, Map.of());
        };
    }
    public RunCheckpointService.CleanupOutcome cleanup(String workspaceId) {
        List<String> rootIds;
        try {
            LinkedHashSet<String> declared = new LinkedHashSet<>();
            declared.add(workspaceId);
            declared.addAll(checkpoints.findDistinctRootIdsByWorkspaceId(workspaceId));
            rootIds = declared.stream()
                    .filter(root -> root != null && !root.isBlank())
                    .sorted()
                    .toList();
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_root_lookup_failed "
                    + "workspaceId={} failureType={}", workspaceId, e.getClass().getName());
            return new RunCheckpointService.CleanupOutcome(RunCheckpointService.Gate.UNAVAILABLE, "PROJECTION_LOOKUP_FAILED", false, 0,
                    Map.of());
        }
        RuntimeCheckpointClient.CleanupResult result = runtime.cleanup(workspaceId, rootIds);
        if (result.outcome() == RuntimeCheckpointClient.Outcome.CLEANUP_BUSY) {
            return new RunCheckpointService.CleanupOutcome(RunCheckpointService.Gate.CLEANUP_BUSY, "CHECKPOINT_BUSY", false, 0,
                    result.problem());
        }
        if (result.outcome() != RuntimeCheckpointClient.Outcome.OK) {
            String reason = RunCheckpointService.valueOrDefault(result.reason(), RunCheckpointService.REASON_UNAVAILABLE);
            RunCheckpointService.Gate gate = result.outcome() == RuntimeCheckpointClient.Outcome.INVALID_REQUEST
                    ? RunCheckpointService.Gate.INVALID_REQUEST : RunCheckpointService.Gate.UNAVAILABLE;
            return new RunCheckpointService.CleanupOutcome(gate, reason, false, 0, result.problem());
        }
        try {
            int deletedRows = checkpoints.deleteByWorkspaceId(workspaceId);
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_completed "
                            + "workspaceId={} removed={} deletedRows={} roots={}",
                    workspaceId, result.removed(), deletedRows, rootIds.size());
            return new RunCheckpointService.CleanupOutcome(RunCheckpointService.Gate.OK, null, result.removed(), deletedRows, Map.of());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_projection_failed "
                            + "workspaceId={} failureType={}", workspaceId, e.getClass().getName(), e);
            return new RunCheckpointService.CleanupOutcome(RunCheckpointService.Gate.UNAVAILABLE, "PROJECTION_DELETE_FAILED", result.removed(), 0,
                    Map.of());
        }
    }
    RunCheckpointService.GateVerdict rowGate(RunCheckpoint row) {
        if (row == null) {
            return new RunCheckpointService.GateVerdict(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_MISSING);
        }
        if (RunCheckpoint.STATE_DEGRADED.equals(row.getState())) {
            return new RunCheckpointService.GateVerdict(RunCheckpointService.Gate.NOT_AVAILABLE,
                    RunCheckpointService.valueOrDefault(row.getUnrollableReason(), RunCheckpointService.REASON_DEGRADED));
        }
        if (RunCheckpoint.STATE_EXPIRED.equals(row.getState())) {
            return new RunCheckpointService.GateVerdict(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_EXPIRED);
        }
        if (!RunCheckpointService.isCapturedState(row.getState())) {
            return new RunCheckpointService.GateVerdict(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_MISSING);
        }
        if (RunCheckpointService.isBlank(row.getRootId())) {
            return new RunCheckpointService.GateVerdict(RunCheckpointService.Gate.NOT_AVAILABLE, RunCheckpointService.REASON_MISSING);
        }
        return null;
    }
    void expireCapturedRow(RunCheckpoint row) {
        try {
            int updated = checkpoints.markExpired(row.getId(), Instant.now());
            if (updated > 0) {
                row.setState(RunCheckpoint.STATE_EXPIRED);
                logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_expired runId={} workspaceId={} "
                                + "reason=runtime_refs_missing",
                        row.getSourceRunId(), row.getWorkspaceId());
            }
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_expire_failed runId={} failureType={}",
                    row.getSourceRunId(), e.getClass().getName());
        }
    }
    void recordRevert(RunCheckpoint row, RuntimeCheckpointClient.RevertResult result,
                              String actorUserId) {
        RuntimeCheckpointClient.ExecuteCounts counts = result.counts();
        boolean clean = counts.failed() == 0;
        String revertState = clean ? RunCheckpoint.REVERT_ROLLED_BACK : RunCheckpoint.REVERT_PARTIAL;
        String reason = revertReason(counts);
        Instant now = Instant.now();
        String summary = buildRevertSummary(row, result, counts, reason);
        int updated = 0;
        boolean bookkeepingFailed = false;
        try {
            updated = checkpoints.markReverted(row.getId(), revertState, result.sliceRef(), summary, now);
        } catch (Exception e) {
            bookkeepingFailed = true;
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_revert_bookkeeping_failed runId={} "
                            + "failureType={}",
                    row.getSourceRunId(), e.getClass().getName());
        }
        if (updated == 0) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_revert_bookkeeping_skipped runId={} "
                            + "workspaceId={} checkpointId={} sliceRef={} revertState={} reason={}",
                    row.getSourceRunId(), row.getWorkspaceId(), row.getId(), result.sliceRef(),
                    revertState, bookkeepingFailed ? "bookkeeping_failed" : "state_changed");
            owner.writeRevertAudit(actorUserId, row,
                    bookkeepingFailed
                            ? com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit.RESULT_FAILED
                            : com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit.RESULT_SKIPPED,
                    result.sliceRef(), 0, 0, counts.failed(), row.getRevertAttemptCount());
            return;
        }
        row.setRevertState(revertState);
        row.setRevertRef(result.sliceRef());
        row.setRevertSummary(summary);
        row.setRevertedAt(now);
        row.setRevertAttemptCount(row.getRevertAttemptCount() + 1);
        owner.writeRevertAudit(actorUserId, row, revertState, result.sliceRef(), counts.restored(),
                counts.deleted(), counts.failed(), row.getRevertAttemptCount());
        logger.info("[LIFECYCLE] service=cp event=run_checkpoint_reverted runId={} workspaceId={} "
                        + "revertState={} restored={} deleted={} failed={} attempt={}",
                row.getSourceRunId(), row.getWorkspaceId(), revertState, counts.restored(), counts.deleted(),
                counts.failed(), row.getRevertAttemptCount());
        emitRunCheckpoint(row, revertView(row));
    }
    String buildRevertSummary(RunCheckpoint row, RuntimeCheckpointClient.RevertResult result,
                                      RuntimeCheckpointClient.ExecuteCounts counts, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("marker", "revert");
        payload.put("checkpointId", row.getId().toString());
        payload.put("sourceRunId", row.getSourceRunId());
        payload.put("sliceRef", result.sliceRef());
        Map<String, Object> countView = new LinkedHashMap<>();
        countView.put("restored", counts.restored());
        countView.put("deleted", counts.deleted());
        countView.put("failed", counts.failed());
        payload.put("counts", countView);
        List<String> suspects = new ArrayList<>();
        for (String suspect : result.suspects()) {
            if (suspects.size() >= RunCheckpointService.MAX_SUMMARY_SUSPECTS) {
                break;
            }
            suspects.add(suspect);
        }
        payload.put("suspects", suspects);
        payload.put("allowedBy", "user_ui");
        payload.put("reason", reason);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_revert_summary_failed checkpointId={}",
                    row.getId());
            return null;
        }
    }
    static String revertReason(RuntimeCheckpointClient.ExecuteCounts counts) {
        return counts.failed() > 0 ? "FAILED" : null;
    }
    RunCheckpointService.RevertView revertView(RunCheckpoint row) {
        Map<String, Object> summary = owner.parseJsonObject(row.getRevertSummary());
        Map<String, Object> counts = summary.get("counts") instanceof Map<?, ?> rawCounts
                ? RunCheckpointService.toObjectMap(rawCounts) : null;
        String ref = row.getRevertRef() != null ? row.getRevertRef() : RunCheckpointService.asString(summary.get("sliceRef"));
        return new RunCheckpointService.RevertView(
                RunCheckpointService.valueOrDefault(row.getRevertState(), RunCheckpoint.REVERT_NONE),
                row.getRevertedAt(), counts, ref, row.getRevertAttemptCount());
    }
    void emitRunCheckpoint(RunCheckpoint row, RunCheckpointService.RevertView revert) {
        try {
            String sessionId = row.getSourceSessionId();
            if (sessionId == null) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("runId", row.getSourceRunId());
            payload.put("sessionId", sessionId);
            payload.put("state", row.getState());
            payload.put("changedCount", owner.viewSupport.parseChangedFiles(row.getChangedFiles()).size());
            if (row.getUnrollableReason() != null) {
                payload.put("unrollableReason", row.getUnrollableReason());
            }
            if (revert != null) {
                payload.put("revert", revertViewPayload(revert));
            }
            sseManager.send(sessionId, RunCheckpointService.SSE_EVENT_RUN_CHECKPOINT, payload);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_sse_failed runId={} failureType={}",
                    row.getSourceRunId(), e.getClass().getName());
        }
    }
    static Map<String, Object> revertViewPayload(RunCheckpointService.RevertView revert) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("state", revert.state());
        view.put("at", revert.at() == null ? null : revert.at().toString());
        view.put("counts", revert.counts());
        view.put("ref", revert.ref());
        return view;
    }
    ChatRun findRun(String runId) {
        try {
            return chatRuns.findById(UUID.fromString(runId)).orElse(null);
        } catch (IllegalArgumentException e) {
            logger.debug("[LIFECYCLE] service=cp event=run_checkpoint_run_id_invalid runId={}", runId);
            return null;
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_run_lookup_failed runId={} failureType={}",
                    runId, e.getClass().getName());
            return null;
        }
    }
    RunCheckpoint findSourceRun(String sourceRunId, String workspaceId, String rootId) {
        if (RunCheckpointService.isBlank(sourceRunId) || RunCheckpointService.isBlank(workspaceId) || RunCheckpointService.isBlank(rootId)) {
            return null;
        }
        return checkpoints.findBySourceRunIdAndWorkspaceIdAndRootId(sourceRunId, workspaceId, rootId)
                .orElse(null);
    }
    static String wireRootId(RunCheckpoint row) {
        if (row == null || RunCheckpointService.isBlank(row.getRootId())) {
            throw new IllegalStateException("Run checkpoint row has no explicit root identity");
        }
        return row.getRootId();
    }
    boolean rootWasDeleted(RunCheckpoint row) {
        if (row == null || RunCheckpointService.isBlank(row.getRootId()) || RunCheckpointService.isBlank(row.getWorkspaceId())) {
            return true;
        }
        try {
            UUID rootId = UUID.fromString(row.getRootId());
            UUID workspaceId = UUID.fromString(row.getWorkspaceId());
            return workspaceRoots.findById(rootId)
                    .map(root -> root.getDeletedAt() != null
                            || !workspaceId.equals(root.getWorkspaceId()))
                    .orElse(true);
        } catch (IllegalArgumentException malformedId) {
            return true;
        }
    }
    RunCheckpoint findSlice(String workspaceId, String sliceRef) {
        if (RunCheckpointService.isBlank(workspaceId) || RunCheckpointService.isBlank(sliceRef)) {
            return null;
        }
        return checkpoints.findByWorkspaceIdAndSliceRef(workspaceId, sliceRef).orElse(null);
    }
    boolean hasActiveRun(String workspaceId) {
        return !RunCheckpointService.isBlank(workspaceId)
                && chatRuns.existsByWorkspaceIdAndStatusIn(workspaceId, RunCheckpointService.NON_TERMINAL_RUN_STATUSES);
    }
}
