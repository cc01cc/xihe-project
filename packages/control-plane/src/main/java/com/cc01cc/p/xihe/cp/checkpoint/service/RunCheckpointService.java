package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.workspace.service.LegacySliceBoundary;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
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
    private static final Set<String> PROPAGATED_CAPTURE_REASONS = Set.of(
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
    private static final List<String> TERMINAL_RUN_STATUSES = List.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");
    private static final List<String> NON_TERMINAL_RUN_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "dispatching", "cancelling");
    private static final List<String> NORMAL_RUN_STATUSES = List.of("succeeded", "cancelled");
    private final RunCheckpointRepository checkpoints;
    private final RuntimeCheckpointClient runtime;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger;
    private com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit revertAudit;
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
    private void writeRevertAudit(String actorUserId, RunCheckpoint row, String resultValue,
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
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sseManager;
    private final AtomicLong captureSequence = new AtomicLong();
    private final java.util.Set<String> captureInFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService captureExecutor;
    private final WorkspaceNestedReposService nestedReposService;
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
    }
    @PreDestroy
    public void shutdown() {
        captureExecutor.shutdownNow();
    }
    public void requestCapture(String runId) {
        if (isBlank(runId)) {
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
    private record CaptureOutcome(boolean primaryPersisted, int rowsCaptured) {
        static final CaptureOutcome NONE = new CaptureOutcome(false, 0);
    }
    private enum RootCaptureOutcome { CAPTURED, NO_CHANGE, FAILED, SKIPPED }
    private CaptureOutcome captureRun(String runId) {
        if (isBlank(runId)) {
            return CaptureOutcome.NONE;
        }
        if (!captureInFlight.add(runId)) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_skipped runId={} reason=in_flight",
                    runId);
            return CaptureOutcome.NONE;
        }
        try {
            ChatRun run = findRun(runId);
            if (run == null) {
                logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_skipped runId={} reason=run_missing",
                        runId);
                return CaptureOutcome.NONE;
            }
            String workspaceId = run.getWorkspaceId();
            List<String> roots = captureRoots(run);
            String workingRootId = run.getWorkingRoot().getRootId().toString();
            Set<String> alreadyCaptured = capturedRoots(runId, workspaceId);
            boolean abnormal = isAbnormalStatus(run.getStatus());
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
            return new CaptureOutcome(primaryPersisted, captured);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_failed runId={} failureType={}",
                    runId, e.getClass().getName());
            return CaptureOutcome.NONE;
        } finally {
            captureInFlight.remove(runId);
        }
    }
    private RootCaptureOutcome captureOneRoot(ChatRun run, String rootId, boolean abnormal) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        try {
            RuntimeCheckpointClient.CaptureResult result = runtime.capture(
                    workspaceId, rootId, runId, run.getUserId(),
                    captureCallId(runId), abnormal);
            return switch (result.outcome()) {
                case OK -> {
                    nestedReposService.warmFromCapture(workspaceId, rootId, result.nestedRepos());
                    yield persistCaptured(run, rootId, result, abnormal);
                }
                case INVALID_REQUEST -> {
                    persistDegraded(run, rootId, REASON_INVALID_REQUEST, result.reason());
                    yield RootCaptureOutcome.FAILED;
                }
                case UNAVAILABLE -> {
                    String reason = result.reason();
                    String durable = reason != null && PROPAGATED_CAPTURE_REASONS.contains(reason)
                            ? reason
                            : REASON_UNAVAILABLE;
                    persistDegraded(run, rootId, durable, reason);
                    yield RootCaptureOutcome.FAILED;
                }
                default -> {
                    persistDegraded(run, rootId, REASON_UNAVAILABLE, result.reason());
                    yield RootCaptureOutcome.FAILED;
                }
            };
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_failed runId={} "
                            + "workspaceId={} rootId={} failureType={} detail={}",
                    runId, workspaceId, rootId, e.getClass().getName(), e.getMessage());
            try {
                persistDegraded(run, rootId, REASON_UNAVAILABLE, e.getClass().getName());
            } catch (Exception persistError) {
                logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_degrade_failed "
                                + "runId={} rootId={} failureType={}",
                        runId, rootId, persistError.getClass().getName());
            }
            return RootCaptureOutcome.FAILED;
        }
    }
    private List<String> captureRoots(ChatRun run) {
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
    private Set<String> capturedRoots(String runId, String workspaceId) {
        return checkpoints.findBySourceRunIdAndWorkspaceId(runId, workspaceId).stream()
                .filter(row -> isCapturedState(row.getState()))
                .map(RunCheckpoint::getRootId)
                .filter(rootId -> !isBlank(rootId))
                .collect(java.util.stream.Collectors.toSet());
    }
    public int captureTerminalRuns() {
        List<ChatRun> runs;
        try {
            runs = chatRuns.findTerminalRunsWithoutPrimaryCheckpoint(TERMINAL_RUN_STATUSES,
                    PageRequest.of(0, MAX_SWEEP_RUNS));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_sweep_failed failureType={}",
                    e.getClass().getName());
            return 0;
        }
        int runsCaptured = 0;
        int rowsCaptured = 0;
        for (ChatRun run : runs) {
            CaptureOutcome outcome = captureRun(run.getId().toString());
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
        List<RunCheckpoint> rows = checkpoints.findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(
                        workspaceId, RunCheckpoint.STATE_EXPIRED)
                .stream()
                .sorted(Comparator.comparing(RunCheckpoint::getCapturedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        Map<String, String> principals = actorPrincipalsByRunId(rows);
        return rows.stream().map(row -> toView(row, principals)).toList();
    }
    private Map<String, String> actorPrincipalsByRunId(List<RunCheckpoint> rows) {
        List<UUID> runIds = rows.stream()
                .map(RunCheckpoint::getSourceRunId)
                .filter(Objects::nonNull)
                .filter(RunCheckpointService::isUuid)
                .distinct()
                .map(UUID::fromString)
                .toList();
        if (runIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> principals = new LinkedHashMap<>();
        for (ChatRun run : chatRuns.findAllById(runIds)) {
            principals.put(run.getId().toString(),
                    run.getAgentPrincipalId() == null ? null : run.getAgentPrincipalId().toString());
        }
        return principals;
    }
    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
    private View toView(RunCheckpoint row, Map<String, String> principals) {
        List<RuntimeCheckpointClient.ChangedFile> changed = parseChangedFiles(row.getChangedFiles());
        List<RuntimeCheckpointClient.ChangedFile> capped = changed.size() > MAX_VIEW_FILES
                ? List.copyOf(changed.subList(0, MAX_VIEW_FILES))
                : changed;
        return new View(row.getId(), row.getSliceRef(), row.getCapturedAt(), row.getSourceRunId(),
                row.getSourceSessionId(), principals.get(row.getSourceRunId()), row.getPredecessorRef(),
                row.getState(), row.getUnrollableReason(), changed.size(), capped,
                changed.size() > MAX_VIEW_FILES, parseStringList(row.getOpaqueNestedRepos()), revertView(row));
    }
    private List<LegacySliceBoundary.LegacyRoot> legacySliceConflicts(RunCheckpoint row) {
        String workspaceId = row.getWorkspaceId();
        if (isBlank(workspaceId)) {
            return List.of();
        }
        String sliceRootId = isBlank(row.getRootId()) ? workspaceId : row.getRootId();
        Workspace workspace = workspaceRepository
                .findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                .orElse(null);
        String primaryPath = workspace == null ? null : workspace.getHostPath();
        java.util.List<LegacySliceBoundary.RootRef> roots = new java.util.ArrayList<>();
        roots.addAll(workspaceRoots
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId))
                .stream()
                .filter(root -> root.getId() != null)
                .map(root -> new LegacySliceBoundary.RootRef(
                        root.getId() == null ? null : root.getId().toString(),
                        absoluteRootPath(primaryPath, root.getHostPath()),
                        root.getCreatedAt()))
                .toList());
        return LegacySliceBoundary.legacyChildRoots(roots, sliceRootId, row.getCapturedAt());
    }
    private static String absoluteRootPath(String primaryPath, String rootPath) {
        if (rootPath == null || rootPath.isBlank()) {
            return null;
        }
        java.nio.file.Path candidate = java.nio.file.Path.of(rootPath);
        if (candidate.isAbsolute()) {
            return candidate.normalize().toString();
        }
        if (primaryPath == null || primaryPath.isBlank()) {
            return null;
        }
        return java.nio.file.Path.of(primaryPath).resolve(candidate).normalize().toString();
    }
    public PreviewOutcome previewRevert(String workspaceId, String sliceRef) {
        if (hasActiveRun(workspaceId)) {
            return new PreviewOutcome(Gate.RUN_ACTIVE, "RUN_ACTIVE", null, Map.of());
        }
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new PreviewOutcome(verdict.gate(), verdict.reason(), null, Map.of());
        }
        RunCheckpoint capturedRow = Objects.requireNonNull(row);
        String previewRoot = wireRootId(capturedRow);
        RuntimeCheckpointClient.RevertPreview preview =
                runtime.previewRevert(workspaceId, previewRoot, sliceRef);
        return switch (preview.outcome()) {
            case OK -> {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("opaqueNestedRepos", parseStringList(capturedRow.getOpaqueNestedRepos()));
                details.put("descendantsAffected", computeDescendantsAffected(capturedRow));
                yield new PreviewOutcome(Gate.OK, null, preview, details);
            }
            case TYPE_CHANGES_UNACKNOWLEDGED -> new PreviewOutcome(Gate.TYPE_CHANGES_UNACKNOWLEDGED,
                    "TYPE_CHANGES_UNACKNOWLEDGED", null, Map.of());
            case RESTORE_LOCKED -> new PreviewOutcome(Gate.RESTORE_LOCKED, "RESTORE_LOCKED", null, Map.of());
            case UNAVAILABLE -> new PreviewOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(preview.reason(), REASON_UNAVAILABLE), null, Map.of());
            case NOT_FOUND -> {
                expireCapturedRow(capturedRow);
                yield new PreviewOutcome(Gate.NOT_AVAILABLE, REASON_EXPIRED, null, Map.of());
            }
            default -> new PreviewOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, null, Map.of());
        };
    }
    public RevertOutcome revert(String workspaceId, String sliceRef,
                                List<String> acknowledgeTypeChanges, boolean force,
                                List<String> acknowledgeNestedRepos) {
        String actorUserId = com.cc01cc.p.xihe.cp.config.TenantContext.getUserId();
        if (hasActiveRun(workspaceId)) {
            return new RevertOutcome(Gate.RUN_ACTIVE, "RUN_ACTIVE", null, Map.of());
        }
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new RevertOutcome(verdict.gate(), verdict.reason(), null, Map.of());
        }
        RunCheckpoint capturedRow = Objects.requireNonNull(row);
        if (rootWasDeleted(capturedRow)) {
            return new RevertOutcome(Gate.ROOT_DELETED, "ROOT_DELETED", null,
                    Map.of("rootId", capturedRow.getRootId()));
        }
        List<LegacySliceBoundary.LegacyRoot> legacyRoots = legacySliceConflicts(capturedRow);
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
            return new RevertOutcome(Gate.CROSS_ROOT_LEGACY_SLICE, "CROSS_ROOT_LEGACY_SLICE",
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
                        auditLogger.recordDurableChange(null,
                                workspaceId, "nested_repo_force_revert", "run_checkpoint",
                                String.valueOf(capturedRow.getId()),
                                "sliceRef=" + sliceRef + " repos=" + dirtyRepos);
                    }
                }
                yield new RevertOutcome(Gate.OK, null, result,
                        Map.of("descendantsAffected", computeDescendantsAffected(capturedRow)));
            }
            case TYPE_CHANGES_UNACKNOWLEDGED -> new RevertOutcome(Gate.TYPE_CHANGES_UNACKNOWLEDGED,
                    "TYPE_CHANGES_UNACKNOWLEDGED", null, Map.of());
            case NESTED_REPO_DIRTY -> new RevertOutcome(Gate.NESTED_REPO_DIRTY,
                    "NESTED_REPO_DIRTY", null, problemDetails(result.problem(), "nestedRepos"));
            case NESTED_REPO_UNCONFIRMED -> new RevertOutcome(Gate.NESTED_REPO_UNCONFIRMED,
                    "NESTED_REPO_UNCONFIRMED", null, problemDetails(result.problem(), "nestedRepos"));
            case RESTORE_LOCKED -> new RevertOutcome(Gate.RESTORE_LOCKED, "RESTORE_LOCKED", null, Map.of());
            case UNAVAILABLE -> new RevertOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(result.reason(), REASON_UNAVAILABLE), null, Map.of());
            case NOT_FOUND -> {
                expireCapturedRow(capturedRow);
                yield new RevertOutcome(Gate.NOT_AVAILABLE, REASON_EXPIRED, null, Map.of());
            }
            default -> new RevertOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, null, Map.of());
        };
    }
    public FileOutcome checkpointFile(String workspaceId, String path, String sliceRef) {
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new FileOutcome(verdict.gate(), verdict.reason(), null, null, Map.of());
        }
        String blobRoot = wireRootId(row);
        RuntimeCheckpointClient.BlobResult blob =
                runtime.checkpointBlob(workspaceId, blobRoot, sliceRef, path);
        return switch (blob.outcome()) {
            case OK -> new FileOutcome(Gate.OK, null, blob.content(), blob.path(), Map.of());
            case INVALID_REQUEST -> new FileOutcome(Gate.INVALID_REQUEST, REASON_INVALID_REQUEST,
                    null, null, Map.of());
            case TOO_LARGE -> new FileOutcome(Gate.TOO_LARGE, REASON_TOO_LARGE, null, null,
                    problemDetails(blob.problem(), "path", "size", "max"));
            case NOT_FOUND -> new FileOutcome(Gate.FILE_NOT_FOUND, "FILE_NOT_FOUND", null, null, Map.of());
            case UNAVAILABLE -> new FileOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(blob.reason(), REASON_UNAVAILABLE), null, null, Map.of());
            default -> new FileOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, null, null, Map.of());
        };
    }
    public GitStatusOutcome gitStatus(String workspaceId) {
        RuntimeCheckpointClient.GitStatusResult result = runtime.workspaceGitStatus(workspaceId);
        return switch (result.outcome()) {
            case OK -> new GitStatusOutcome(Gate.OK, null, result.isRepository(), result.entries());
            case INVALID_REQUEST -> new GitStatusOutcome(Gate.INVALID_REQUEST,
                    REASON_INVALID_REQUEST, false, List.of());
            case UNAVAILABLE -> new GitStatusOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(result.reason(), REASON_UNAVAILABLE), false, List.of());
            default -> new GitStatusOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, false, List.of());
        };
    }
    public RetentionView retention(String workspaceId) {
        long slices = checkpoints.countByWorkspaceId(workspaceId);
        long refs = checkpoints.countSliceRefs(workspaceId);
        return new RetentionView(RETENTION_MAX_RUNS, RETENTION_TTL_DAYS, true, slices, refs);
    }
    public GcOutcome gc(String workspaceId) {
        RuntimeCheckpointClient.GcResult result = runtime.gc(workspaceId);
        return switch (result.outcome()) {
            case OK -> new GcOutcome(Gate.OK, null, result.counts());
            case UNAVAILABLE -> new GcOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(result.reason(), REASON_UNAVAILABLE), Map.of());
            default -> new GcOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, Map.of());
        };
    }
    public CleanupOutcome cleanup(String workspaceId) {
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
            return new CleanupOutcome(Gate.UNAVAILABLE, "PROJECTION_LOOKUP_FAILED", false, 0,
                    Map.of());
        }
        RuntimeCheckpointClient.CleanupResult result = runtime.cleanup(workspaceId, rootIds);
        if (result.outcome() == RuntimeCheckpointClient.Outcome.CLEANUP_BUSY) {
            return new CleanupOutcome(Gate.CLEANUP_BUSY, "CHECKPOINT_BUSY", false, 0,
                    result.problem());
        }
        if (result.outcome() != RuntimeCheckpointClient.Outcome.OK) {
            String reason = valueOrDefault(result.reason(), REASON_UNAVAILABLE);
            Gate gate = result.outcome() == RuntimeCheckpointClient.Outcome.INVALID_REQUEST
                    ? Gate.INVALID_REQUEST : Gate.UNAVAILABLE;
            return new CleanupOutcome(gate, reason, false, 0, result.problem());
        }
        try {
            int deletedRows = checkpoints.deleteByWorkspaceId(workspaceId);
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_completed "
                            + "workspaceId={} removed={} deletedRows={} roots={}",
                    workspaceId, result.removed(), deletedRows, rootIds.size());
            return new CleanupOutcome(Gate.OK, null, result.removed(), deletedRows, Map.of());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_projection_failed "
                            + "workspaceId={} failureType={}", workspaceId, e.getClass().getName(), e);
            return new CleanupOutcome(Gate.UNAVAILABLE, "PROJECTION_DELETE_FAILED", result.removed(), 0,
                    Map.of());
        }
    }
    private GateVerdict rowGate(RunCheckpoint row) {
        if (row == null) {
            return new GateVerdict(Gate.NOT_AVAILABLE, REASON_MISSING);
        }
        if (RunCheckpoint.STATE_DEGRADED.equals(row.getState())) {
            return new GateVerdict(Gate.NOT_AVAILABLE,
                    valueOrDefault(row.getUnrollableReason(), REASON_DEGRADED));
        }
        if (RunCheckpoint.STATE_EXPIRED.equals(row.getState())) {
            return new GateVerdict(Gate.NOT_AVAILABLE, REASON_EXPIRED);
        }
        if (!isCapturedState(row.getState())) {
            return new GateVerdict(Gate.NOT_AVAILABLE, REASON_MISSING);
        }
        if (isBlank(row.getRootId())) {
            return new GateVerdict(Gate.NOT_AVAILABLE, REASON_MISSING);
        }
        return null;
    }
    private record GateVerdict(Gate gate, String reason) {}
    private void expireCapturedRow(RunCheckpoint row) {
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
    private void recordRevert(RunCheckpoint row, RuntimeCheckpointClient.RevertResult result,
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
            writeRevertAudit(actorUserId, row,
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
        writeRevertAudit(actorUserId, row, revertState, result.sliceRef(), counts.restored(),
                counts.deleted(), counts.failed(), row.getRevertAttemptCount());
        logger.info("[LIFECYCLE] service=cp event=run_checkpoint_reverted runId={} workspaceId={} "
                        + "revertState={} restored={} deleted={} failed={} attempt={}",
                row.getSourceRunId(), row.getWorkspaceId(), revertState, counts.restored(), counts.deleted(),
                counts.failed(), row.getRevertAttemptCount());
        emitRunCheckpoint(row, revertView(row));
    }
    private String buildRevertSummary(RunCheckpoint row, RuntimeCheckpointClient.RevertResult result,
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
            if (suspects.size() >= MAX_SUMMARY_SUSPECTS) {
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
    private static String revertReason(RuntimeCheckpointClient.ExecuteCounts counts) {
        return counts.failed() > 0 ? "FAILED" : null;
    }
    private RevertView revertView(RunCheckpoint row) {
        Map<String, Object> summary = parseJsonObject(row.getRevertSummary());
        Map<String, Object> counts = summary.get("counts") instanceof Map<?, ?> rawCounts
                ? toObjectMap(rawCounts) : null;
        String ref = row.getRevertRef() != null ? row.getRevertRef() : asString(summary.get("sliceRef"));
        return new RevertView(
                valueOrDefault(row.getRevertState(), RunCheckpoint.REVERT_NONE),
                row.getRevertedAt(), counts, ref, row.getRevertAttemptCount());
    }
    private void emitRunCheckpoint(RunCheckpoint row, RevertView revert) {
        try {
            String sessionId = row.getSourceSessionId();
            if (sessionId == null) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("runId", row.getSourceRunId());
            payload.put("sessionId", sessionId);
            payload.put("state", row.getState());
            payload.put("changedCount", parseChangedFiles(row.getChangedFiles()).size());
            if (row.getUnrollableReason() != null) {
                payload.put("unrollableReason", row.getUnrollableReason());
            }
            if (revert != null) {
                payload.put("revert", revertViewPayload(revert));
            }
            sseManager.send(sessionId, SSE_EVENT_RUN_CHECKPOINT, payload);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_sse_failed runId={} failureType={}",
                    row.getSourceRunId(), e.getClass().getName());
        }
    }
    private static Map<String, Object> revertViewPayload(RevertView revert) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("state", revert.state());
        view.put("at", revert.at() == null ? null : revert.at().toString());
        view.put("counts", revert.counts());
        view.put("ref", revert.ref());
        return view;
    }
    private ChatRun findRun(String runId) {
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
    private RunCheckpoint findSourceRun(String sourceRunId, String workspaceId, String rootId) {
        if (isBlank(sourceRunId) || isBlank(workspaceId) || isBlank(rootId)) {
            return null;
        }
        return checkpoints.findBySourceRunIdAndWorkspaceIdAndRootId(sourceRunId, workspaceId, rootId)
                .orElse(null);
    }
    private static String wireRootId(RunCheckpoint row) {
        if (row == null || isBlank(row.getRootId())) {
            throw new IllegalStateException("Run checkpoint row has no explicit root identity");
        }
        return row.getRootId();
    }
    private boolean rootWasDeleted(RunCheckpoint row) {
        if (row == null || isBlank(row.getRootId()) || isBlank(row.getWorkspaceId())) {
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
    private RunCheckpoint findSlice(String workspaceId, String sliceRef) {
        if (isBlank(workspaceId) || isBlank(sliceRef)) {
            return null;
        }
        return checkpoints.findByWorkspaceIdAndSliceRef(workspaceId, sliceRef).orElse(null);
    }
    private boolean hasActiveRun(String workspaceId) {
        return !isBlank(workspaceId)
                && chatRuns.existsByWorkspaceIdAndStatusIn(workspaceId, NON_TERMINAL_RUN_STATUSES);
    }
    private List<DescendantImpact> computeDescendantsAffected(RunCheckpoint targetRow) {
        try {
            if (targetRow.getCapturedAt() == null) {
                return List.of();
            }
            Set<String> descendantIds = descendantSessionIds(targetRow.getSourceSessionId());
            if (descendantIds.isEmpty()) {
                return List.of();
            }
            Set<String> rollbackPaths = new LinkedHashSet<>();
            Map<String, Set<String>> descendantPaths = new LinkedHashMap<>();
            for (RunCheckpoint row : checkpoints.findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(
                    targetRow.getWorkspaceId(), RunCheckpoint.STATE_EXPIRED)) {
                if (!isCapturedState(row.getState()) || row.getCapturedAt() == null
                        || !row.getCapturedAt().isAfter(targetRow.getCapturedAt())) {
                    continue;
                }
                List<String> paths = parseChangedFiles(row.getChangedFiles()).stream()
                        .map(RuntimeCheckpointClient.ChangedFile::path)
                        .filter(Objects::nonNull)
                        .toList();
                rollbackPaths.addAll(paths);
                if (row.getSourceSessionId() != null && descendantIds.contains(row.getSourceSessionId())) {
                    descendantPaths.computeIfAbsent(row.getSourceSessionId(), ignored -> new LinkedHashSet<>())
                            .addAll(paths);
                }
            }
            List<DescendantImpact> impacted = new ArrayList<>();
            for (Map.Entry<String, Set<String>> entry : descendantPaths.entrySet()) {
                List<String> overlapping = entry.getValue().stream()
                        .filter(rollbackPaths::contains)
                        .sorted()
                        .toList();
                if (!overlapping.isEmpty()) {
                    impacted.add(new DescendantImpact(entry.getKey(), overlapping));
                }
            }
            if (!impacted.isEmpty()) {
                logger.info("[LIFECYCLE] service=cp event=run_checkpoint_descendants_affected "
                                + "workspaceId={} sliceRef={} descendants={} impacts={}",
                        targetRow.getWorkspaceId(), targetRow.getSliceRef(), impacted.size(), impacted);
            }
            return impacted;
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_descendants_probe_failed "
                            + "workspaceId={} failureType={}",
                    targetRow.getWorkspaceId(), e.getClass().getName());
            return List.of();
        }
    }
    private Set<String> descendantSessionIds(String rootSessionId) {
        Set<String> descendantIds = new HashSet<>();
        if (isBlank(rootSessionId)) {
            return descendantIds;
        }
        Set<String> visited = new HashSet<>();
        Deque<String> frontier = new ArrayDeque<>();
        visited.add(rootSessionId);
        frontier.add(rootSessionId);
        while (!frontier.isEmpty()) {
            String current = frontier.poll();
            List<Session> children;
            try {
                children = sessions.findBySpawnedFromSessionIdAndKind(
                        UUID.fromString(current), Session.KIND_SPAWN);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (Session child : children) {
                String childId = child.getId().toString();
                if (visited.add(childId)) {
                    descendantIds.add(childId);
                    frontier.add(childId);
                }
            }
        }
        return descendantIds;
    }
    private static Map<String, Object> problemDetails(Map<String, Object> problem, String... keys) {
        if (problem == null || problem.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        for (String key : keys) {
            Object value = problem.get(key);
            if (value != null) {
                details.put(key, value);
            }
        }
        return details;
    }
    private List<RuntimeCheckpointClient.ChangedFile> parseChangedFiles(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(json,
                    new TypeReference<List<Map<String, Object>>>() {});
            List<RuntimeCheckpointClient.ChangedFile> files = new ArrayList<>();
            for (Map<String, Object> entry : raw) {
                files.add(new RuntimeCheckpointClient.ChangedFile(
                        asString(entry.get("status")), asString(entry.get("path"))));
            }
            return List.copyOf(files);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_changed_files_unparsable");
            return List.of();
        }
    }
    private Map<String, Object> parseJsonObject(String json) {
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
    private static Map<String, Object> toObjectMap(Map<?, ?> raw) {
        Map<String, Object> mapped = new LinkedHashMap<>();
        raw.forEach((key, value) -> mapped.put(String.valueOf(key), value));
        return mapped;
    }
    private static String asString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
    private static String valueOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
    private RootCaptureOutcome persistCaptured(ChatRun run, String rootId, RuntimeCheckpointClient.CaptureResult result, boolean abnormal) {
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
        RunCheckpoint row = findSourceRun(runId, workspaceId, rootId);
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
        emitRunCheckpoint(row, null);
        return RootCaptureOutcome.CAPTURED;
    }
    private void persistDegraded(ChatRun run, String rootId, String reason, String detail) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        Instant now = Instant.now();
        RunCheckpoint row = findSourceRun(runId, workspaceId, rootId);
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
        emitRunCheckpoint(row, null);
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
    private List<String> parseStringList(String json) {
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
    private static boolean isCapturedState(String state) {
        return RunCheckpoint.STATE_CAPTURED.equals(state)
                || RunCheckpoint.STATE_ABNORMAL_CAPTURED.equals(state);
    }
    private static boolean isAbnormalStatus(String status) {
        return status == null || !NORMAL_RUN_STATUSES.contains(status);
    }
    private static String captureCallId(String runId) {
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
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
