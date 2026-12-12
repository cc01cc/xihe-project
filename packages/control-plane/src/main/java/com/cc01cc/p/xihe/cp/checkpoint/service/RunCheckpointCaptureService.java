package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import tools.jackson.databind.JsonNode;

/** Run capture orchestration and terminal sweep. */
final class RunCheckpointCaptureService {
    private static final Logger logger = LoggerFactory.getLogger(RunCheckpointService.class);
    private final RunCheckpointService owner;
    private final RunCheckpointRepository checkpoints;
    private final RuntimeCheckpointClient runtime;
    private final ChatRunRepository chatRuns;
    private final java.util.Set<String> captureInFlight;
    private final ExecutorService captureExecutor;
    private final WorkspaceNestedReposService nestedReposService;

    RunCheckpointCaptureService(RunCheckpointService owner, RunCheckpointRepository checkpoints,
                                RuntimeCheckpointClient runtime, ChatRunRepository chatRuns,
                                java.util.Set<String> captureInFlight, ExecutorService captureExecutor,
                                WorkspaceNestedReposService nestedReposService) {
        this.owner = owner;
        this.checkpoints = checkpoints;
        this.runtime = runtime;
        this.chatRuns = chatRuns;
        this.captureInFlight = captureInFlight;
        this.captureExecutor = captureExecutor;
        this.nestedReposService = nestedReposService;
    }
    public void requestCapture(String runId) {
        if (RunCheckpointService.isBlank(runId)) {
            return;
        }
        try {
            captureExecutor.execute(() -> captureCheckpoint(runId));
        } catch (RejectedExecutionException e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_rejected runId={}", runId);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_request_failed runId={} failureType={}",
                    runId, e.getClass().getName());
        }
    }
    public boolean captureCheckpoint(String runId) {
        return captureRun(runId).primaryPersisted();
    }
    RunCheckpointService.CaptureOutcome captureRun(String runId) {
        if (RunCheckpointService.isBlank(runId)) {
            return RunCheckpointService.CaptureOutcome.NONE;
        }
        if (!captureInFlight.add(runId)) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_skipped runId={} reason=in_flight",
                    runId);
            return RunCheckpointService.CaptureOutcome.NONE;
        }
        try {
            ChatRun run = owner.revertSupport.findRun(runId);
            if (run == null) {
                logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_skipped runId={} reason=run_missing",
                        runId);
                return RunCheckpointService.CaptureOutcome.NONE;
            }
            String workspaceId = run.getWorkspaceId();
            List<String> roots = captureRoots(run);
            String workingRootId = run.getWorkingRoot().getRootId().toString();
            Set<String> alreadyCaptured = capturedRoots(runId, workspaceId);
            boolean abnormal = RunCheckpointService.isAbnormalStatus(run.getStatus());
            boolean primaryPersisted = false;
            int captured = 0;
            int failed = 0;
            int skipped = 0;
            int noChange = 0;
            for (String rootId : roots) {
                if (alreadyCaptured.contains(rootId)) {
                    skipped++;
                    continue;
                }
                switch (captureOneRoot(run, rootId, abnormal)) {
                    case CAPTURED -> {
                        captured++;
                        if (rootId.equals(workingRootId)) {
                            primaryPersisted = true;
                        }
                    }
                    case NO_CHANGE -> noChange++;
                    case FAILED -> failed++;
                    case SKIPPED -> skipped++;
                }
            }
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_summary runId={} "
                            + "workspaceId={} roots={} captured={} failed={} skipped={} noChange={}",
                    runId, workspaceId, roots.size(), captured, failed, skipped, noChange);
            return new RunCheckpointService.CaptureOutcome(primaryPersisted, captured);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_failed runId={} failureType={}",
                    runId, e.getClass().getName());
            return RunCheckpointService.CaptureOutcome.NONE;
        } finally {
            captureInFlight.remove(runId);
        }
    }
    RunCheckpointService.RootCaptureOutcome captureOneRoot(ChatRun run, String rootId, boolean abnormal) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        try {
            RuntimeCheckpointClient.CaptureResult result = runtime.capture(
                    workspaceId, rootId, runId, run.getUserId(),
                    RunCheckpointService.captureCallId(runId), abnormal);
            return switch (result.outcome()) {
                case OK -> {
                    nestedReposService.warmFromCapture(workspaceId, rootId, result.nestedRepos());
                    yield owner.persistCaptured(run, rootId, result, abnormal);
                }
                case INVALID_REQUEST -> {
                    owner.persistDegraded(run, rootId, RunCheckpointService.REASON_INVALID_REQUEST, result.reason());
                    yield RunCheckpointService.RootCaptureOutcome.FAILED;
                }
                case UNAVAILABLE -> {
                    String reason = result.reason();
                    String durable = reason != null && RunCheckpointService.PROPAGATED_CAPTURE_REASONS.contains(reason)
                            ? reason
                            : RunCheckpointService.REASON_UNAVAILABLE;
                    owner.persistDegraded(run, rootId, durable, reason);
                    yield RunCheckpointService.RootCaptureOutcome.FAILED;
                }
                default -> {
                    owner.persistDegraded(run, rootId, RunCheckpointService.REASON_UNAVAILABLE, result.reason());
                    yield RunCheckpointService.RootCaptureOutcome.FAILED;
                }
            };
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_failed runId={} "
                            + "workspaceId={} rootId={} failureType={} detail={}",
                    runId, workspaceId, rootId, e.getClass().getName(), e.getMessage());
            try {
                owner.persistDegraded(run, rootId, RunCheckpointService.REASON_UNAVAILABLE, e.getClass().getName());
            } catch (Exception persistError) {
                logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_degrade_failed "
                                + "runId={} rootId={} failureType={}",
                        runId, rootId, persistError.getClass().getName());
            }
            return RunCheckpointService.RootCaptureOutcome.FAILED;
        }
    }
    List<String> captureRoots(ChatRun run) {
        JsonNode snapshot = run.getPermissionSnapshot();
        JsonNode frozen = snapshot == null ? null : snapshot.path("roots");
        UUID workingRootId = run.getWorkingRoot().getRootId();
        if (workingRootId == null || frozen == null || !frozen.isArray()) {
            throw new IllegalStateException(
                    "Run checkpoint requires a frozen working root and permission roots");
        }
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        List<String> others = new ArrayList<>();
        boolean workingRootFrozen = false;
        for (JsonNode root : frozen) {
            String rootId = root.path("rootId").asText("");
            if (rootId.isBlank() || rootId.endsWith(":git")) {
                continue;
            }
            if (rootId.equals(workingRootId.toString())) {
                workingRootFrozen = true;
            } else {
                others.add(rootId);
            }
        }
        if (!workingRootFrozen) {
            throw new IllegalStateException(
                    "Run working root is not part of the frozen permission roots");
        }
        ordered.add(workingRootId.toString());
        others.sort(String::compareTo);
        ordered.addAll(others);
        return List.copyOf(ordered);
    }
    Set<String> capturedRoots(String runId, String workspaceId) {
        return checkpoints.findBySourceRunIdAndWorkspaceId(runId, workspaceId).stream()
                .filter(row -> RunCheckpointService.isCapturedState(row.getState()))
                .map(RunCheckpoint::getRootId)
                .filter(rootId -> !RunCheckpointService.isBlank(rootId))
                .collect(java.util.stream.Collectors.toSet());
    }
    public int captureTerminalRuns() {
        List<ChatRun> runs;
        try {
            runs = chatRuns.findTerminalRunsWithoutPrimaryCheckpoint(RunCheckpointService.TERMINAL_RUN_STATUSES,
                    PageRequest.of(0, RunCheckpointService.MAX_SWEEP_RUNS));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_sweep_failed failureType={}",
                    e.getClass().getName());
            return 0;
        }
        int runsCaptured = 0;
        int rowsCaptured = 0;
        for (ChatRun run : runs) {
            RunCheckpointService.CaptureOutcome outcome = captureRun(run.getId().toString());
            rowsCaptured += outcome.rowsCaptured();
            if (outcome.rowsCaptured() > 0) {
                runsCaptured++;
            }
        }
        if (runsCaptured > 0) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_sweep_completed runsCaptured={} rowsCaptured={}",
                    runsCaptured, rowsCaptured);
        }
        return runsCaptured;
    }
}
