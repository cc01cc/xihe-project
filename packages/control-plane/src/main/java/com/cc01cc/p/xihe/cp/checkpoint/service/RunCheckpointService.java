package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RunCheckpointService implements AuditFailOpenMetricSource {
    private static final Logger logger = LoggerFactory.getLogger(RunCheckpointService.class);
    public static final String REASON_UNAVAILABLE = "UNAVAILABLE";
    public static final String REASON_MISSING = "MISSING";
    public static final String REASON_EXPIRED = "EXPIRED";
    public static final String REASON_DEGRADED = "DEGRADED";
    public static final String REASON_INVALID_REQUEST = "INVALID_REQUEST";
    public static final String REASON_TOO_LARGE = "TOO_LARGE";
    static final Set<String> PROPAGATED_CAPTURE_REASONS = Set.of(
            "GIT_UNAVAILABLE",
            "GIT_TOO_OLD",
            "GIT_FAILED",
            "WORKSPACE_UNKNOWN",
            "NESTED_REPO_LIMIT");
    public static final int RETENTION_MAX_RUNS = 50;
    public static final int RETENTION_TTL_DAYS = 30;
    static final int MAX_VIEW_FILES = 20;
    static final int MAX_SUMMARY_SUSPECTS = 20;
    static final int MAX_SWEEP_RUNS = 100;
    static final String SSE_EVENT_RUN_CHECKPOINT = "run_checkpoint";
    static final List<String> TERMINAL_RUN_STATUSES = List.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");
    static final List<String> NON_TERMINAL_RUN_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "dispatching", "cancelling");
    private static final List<String> NORMAL_RUN_STATUSES = List.of("succeeded", "cancelled");
    private final RunCheckpointRepository checkpoints;
    private final RuntimeCheckpointClient runtime;
    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger;
    com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit revertAudit;
    private final java.util.concurrent.atomic.AtomicLong revertAuditUnwired =
            new java.util.concurrent.atomic.AtomicLong();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRevertAudit(com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit revertAudit) {
        this.revertAudit = revertAudit;
    }
    public long revertAuditUnwiredCount() {
        return revertAuditUnwired.get();
    }
    @Override
    public String auditFailOpenComponent() {
        return "checkpoint_revert_unwired";
    }
    @Override
    public long auditFailOpenFailureCount() {
        return revertAuditUnwiredCount();
    }
    void writeRevertAudit(String actorUserId, RunCheckpoint row, String resultValue,
            String sliceRef, int restored, int deleted, int failed, int attempt) {
        if (revertAudit == null) {
            long count = revertAuditUnwired.incrementAndGet();
            logger.warn("[AUDIT] event=checkpoint_revert_audit_unwired workspaceId={} checkpointId={} "
                            + "result={} count={}",
                    row.getWorkspaceId(), row.getId(), resultValue, count);
            return;
        }
        revertAudit.reverted(actorUserId, row.getWorkspaceId(), String.valueOf(row.getId()),
                resultValue, sliceRef, restored, deleted, failed, attempt);
    }
    private final ChatRunRepository chatRuns;
    private final SessionRepository sessions;
    private final WorkspaceRootRepository workspaceRoots;
    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sseManager;
    private final AtomicLong captureSequence = new AtomicLong();
    private final java.util.Set<String> captureInFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService captureExecutor;
    private final WorkspaceNestedReposService nestedReposService;
    RunCheckpointCaptureService captureSupport;
    RunCheckpointRevertService revertSupport;
    RunCheckpointViewService viewSupport;
    public RunCheckpointService(RunCheckpointRepository checkpoints,
                                RuntimeCheckpointClient runtime,
                                ChatRunRepository chatRuns,
                                SessionRepository sessions,
                                WorkspaceRootRepository workspaceRoots,
                                ObjectMapper objectMapper,
                                SseEmitterManager sseManager,
                                WorkspaceNestedReposService nestedReposService) {
        this.checkpoints = checkpoints;
        this.runtime = runtime;
        this.chatRuns = chatRuns;
        this.sessions = sessions;
        this.workspaceRoots = workspaceRoots;
        this.objectMapper = objectMapper;
        this.sseManager = sseManager;
        this.nestedReposService = nestedReposService;
        this.captureExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "xihe-checkpoint-capture-" + captureSequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        this.captureSupport = new RunCheckpointCaptureService(
                this,
                checkpoints,
                runtime,
                chatRuns,
                captureInFlight,
                captureExecutor,
                nestedReposService);
        this.revertSupport = new RunCheckpointRevertService(
                this,
                checkpoints,
                runtime,
                chatRuns,
                workspaceRoots,
                objectMapper,
                sseManager);
        this.viewSupport = new RunCheckpointViewService(
                this,
                checkpoints,
                chatRuns,
                sessions,
                workspaceRoots,
                objectMapper);
    }
    @PreDestroy
    public void shutdown() {
        captureExecutor.shutdownNow();
    }
    public void requestCapture(String runId) {
        captureSupport.requestCapture(runId);
    }
    public boolean captureCheckpoint(String runId) {
        return captureSupport.captureCheckpoint(runId);
    }
    record CaptureOutcome(boolean primaryPersisted, int rowsCaptured) {
        static final CaptureOutcome NONE = new CaptureOutcome(false, 0);
    }
    enum RootCaptureOutcome { CAPTURED, NO_CHANGE, FAILED, SKIPPED }
    public int captureTerminalRuns() {
        return captureSupport.captureTerminalRuns();
    }
    public enum Gate {
        OK,
        NOT_AVAILABLE,
        TYPE_CHANGES_UNACKNOWLEDGED,
        RESTORE_LOCKED,
        RUN_ACTIVE,
        ROOT_DELETED,
        INVALID_REQUEST,
        TOO_LARGE,
        FILE_NOT_FOUND,
        UNAVAILABLE,
        CLEANUP_BUSY,
        NESTED_REPO_DIRTY,
        NESTED_REPO_UNCONFIRMED,
        CROSS_ROOT_LEGACY_SLICE
    }
    public record RevertView(String state, Instant at, Map<String, Object> counts, String ref,
                             int attemptCount) {}
    public record DescendantImpact(String sessionId, List<String> overlappingPaths) {}
    public record View(UUID id, String sliceRef, Instant capturedAt, String sourceRunId,
                       String sourceSessionId, String actorPrincipalId, String predecessorRef,
                       String state, String unrollableReason, int changedCount,
                       List<RuntimeCheckpointClient.ChangedFile> changedFiles,
                       boolean truncated, List<String> opaqueNestedRepos, RevertView revert) {}
    public record PreviewOutcome(Gate gate, String reason, RuntimeCheckpointClient.RevertPreview preview,
                                 Map<String, Object> details) {}
    public record RevertOutcome(Gate gate, String reason, RuntimeCheckpointClient.RevertResult result,
                                Map<String, Object> details) {}
    public record FileOutcome(Gate gate, String reason, String content, String path,
                              Map<String, Object> details) {}
    public record GitStatusOutcome(Gate gate, String reason, boolean isRepository,
                                   List<RuntimeCheckpointClient.GitStatusEntry> entries) {}
    public record GcOutcome(Gate gate, String reason, Map<String, Object> counts) {}
    public record CleanupOutcome(Gate gate, String reason, boolean removed, int deletedRows,
                                 Map<String, Object> details) {}
    public record RetentionView(int maxRuns, int ttlDays, boolean unsealedNeverDeleted,
                                long currentRuns, long currentRefs) {}
    public List<View> list(String workspaceId) {
        return viewSupport.list(workspaceId);
    }
    public PreviewOutcome previewRevert(String workspaceId, String sliceRef) {
        return revertSupport.previewRevert(workspaceId, sliceRef);
    }
    public RevertOutcome revert(String workspaceId, String sliceRef,
                                List<String> acknowledgeTypeChanges, boolean force,
                                List<String> acknowledgeNestedRepos) {
        return revertSupport.revert(workspaceId, sliceRef, acknowledgeTypeChanges, force, acknowledgeNestedRepos);
    }
    public FileOutcome checkpointFile(String workspaceId, String path, String sliceRef) {
        return revertSupport.checkpointFile(workspaceId, path, sliceRef);
    }
    public GitStatusOutcome gitStatus(String workspaceId) {
        return revertSupport.gitStatus(workspaceId);
    }
    public RetentionView retention(String workspaceId) {
        return revertSupport.retention(workspaceId);
    }
    public GcOutcome gc(String workspaceId) {
        return revertSupport.gc(workspaceId);
    }
    public CleanupOutcome cleanup(String workspaceId) {
        return revertSupport.cleanup(workspaceId);
    }
    record GateVerdict(Gate gate, String reason) {}
    Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_summary_unparsable");
            return Map.of();
        }
    }
    static Map<String, Object> toObjectMap(Map<?, ?> raw) {
        Map<String, Object> mapped = new LinkedHashMap<>();
        raw.forEach((key, value) -> mapped.put(String.valueOf(key), value));
        return mapped;
    }
    static String asString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
    static String valueOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
    RootCaptureOutcome persistCaptured(ChatRun run, String rootId, RuntimeCheckpointClient.CaptureResult result, boolean abnormal) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        if (result.noChange()) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_no_change "
                            + "runId={} workspaceId={} rootId={}", runId, workspaceId, rootId);
            return RootCaptureOutcome.NO_CHANGE;
        }
        if (isBlank(result.sliceRef())) {
            persistDegraded(run, rootId, REASON_UNAVAILABLE, "missing_slice_ref");
            return RootCaptureOutcome.FAILED;
        }
        Instant now = Instant.now();
        Instant capturedAt = parseInstant(result.capturedAt());
        String state = valueOrDefault(result.state(),
                abnormal ? RunCheckpoint.STATE_ABNORMAL_CAPTURED : RunCheckpoint.STATE_CAPTURED);
        RunCheckpoint row = revertSupport.findSourceRun(runId, workspaceId, rootId);
        if (row == null) {
            row = new RunCheckpoint();
            row.setId(UUID.randomUUID());
            row.setSourceRunId(runId);
            row.setWorkspaceId(workspaceId);
            row.setSourceSessionId(run.getSessionId());
            row.setCreatedAt(now);
        }
        row.setRootId(valueOrDefault(result.rootId(), rootId));
        row.setState(state);
        row.setSliceRef(result.sliceRef());
        row.setCapturedAt(capturedAt == null ? now : capturedAt);
        row.setPredecessorRef(result.predecessor());
        row.setChangedFiles(serializeChangedFiles(result.changedFiles()));
        row.setOpaqueNestedRepos(serializeStringList(result.opaqueNestedRepos()));
        row.setUnrollableReason(null);
        row.setUpdatedAt(now);
        try {
            checkpoints.save(row);
        } catch (DataIntegrityViolationException e) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_raced runId={} workspaceId={}",
                    runId, workspaceId);
            return RootCaptureOutcome.SKIPPED;
        }
        logger.info("[LIFECYCLE] service=cp event=run_checkpoint_captured runId={} workspaceId={} state={} "
                        + "noChange={} changedFiles={}",
                runId, workspaceId, state, result.noChange(), result.changedFiles().size());
        revertSupport.emitRunCheckpoint(row, null);
        return RootCaptureOutcome.CAPTURED;
    }
    void persistDegraded(ChatRun run, String rootId, String reason, String detail) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        Instant now = Instant.now();
        RunCheckpoint row = revertSupport.findSourceRun(runId, workspaceId, rootId);
        if (row != null && isCapturedState(row.getState())) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_degrade_skipped runId={} workspaceId={} "
                            + "reason=already_captured",
                    runId, workspaceId);
            return;
        }
        if (row == null) {
            row = new RunCheckpoint();
            row.setId(UUID.randomUUID());
            row.setSourceRunId(runId);
            row.setWorkspaceId(workspaceId);
            row.setRootId(rootId);
            row.setSourceSessionId(run.getSessionId());
            row.setChangedFiles("[]");
            row.setOpaqueNestedRepos("[]");
            row.setCreatedAt(now);
        }
        row.setState(RunCheckpoint.STATE_DEGRADED);
        row.setUnrollableReason(reason);
        row.setUpdatedAt(now);
        try {
            checkpoints.save(row);
        } catch (DataIntegrityViolationException e) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_raced runId={} workspaceId={}",
                    runId, workspaceId);
            return;
        }
        logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_degraded runId={} workspaceId={} reason={} detail={}",
                runId, workspaceId, reason, detail);
        revertSupport.emitRunCheckpoint(row, null);
    }
    private String serializeChangedFiles(List<RuntimeCheckpointClient.ChangedFile> files) {
        if (files == null || files.isEmpty()) {
            return "[]";
        }
        List<Map<String, Object>> payload = new ArrayList<>();
        for (RuntimeCheckpointClient.ChangedFile file : files) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("status", file.status());
            entry.put("path", file.path());
            payload.add(entry);
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_changed_files_unserializable");
            return "[]";
        }
    }
    private String serializeStringList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_nested_repos_unserializable "
                    + "failureType={}", e.getClass().getName());
            return "[]";
        }
    }
    List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_nested_repos_unparsable "
                    + "failureType={}", e.getClass().getName());
            return List.of();
        }
    }
    static boolean isCapturedState(String state) {
        return RunCheckpoint.STATE_CAPTURED.equals(state)
                || RunCheckpoint.STATE_ABNORMAL_CAPTURED.equals(state);
    }
    static boolean isAbnormalStatus(String status) {
        return status == null || !NORMAL_RUN_STATUSES.contains(status);
    }
    static String captureCallId(String runId) {
        return "run-terminal-capture:" + runId;
    }
    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }
    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
