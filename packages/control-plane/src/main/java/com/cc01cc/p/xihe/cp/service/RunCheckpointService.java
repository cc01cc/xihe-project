package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.entity.Workspace;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/**
 * PLAN-0338: Run slice-checkpoint lifecycle on the CP side.
 *
 * <p>The Runtime owns the slice refs; this service keeps the durable CP
 * projection and wires it to the chat Run lifecycle:</p>
 * <ul>
 *   <li>{@link #captureCheckpoint} — single capture at the Run terminal
 *       transition (no-change → no slice ref); a failed capture records
 *       {@code degraded} + {@code unrollableReason} instead of blocking the
 *       terminal transition;</li>
 *   <li>{@link #requestCapture} — fire-and-forget trigger used by every terminal
 *       path;</li>
 *   <li>{@link #captureTerminalRuns} — startup sweep: terminal Runs without a
 *       checkpoint projection row (the slice model has no pre-dispatch row).</li>
 * </ul>
 *
 * <p>The {@code run_checkpoints} row owns checkpoint lifecycle and revert state.</p>
 */
@Service
public class RunCheckpointService implements AuditFailOpenMetricSource {

    private static final Logger logger = LoggerFactory.getLogger(RunCheckpointService.class);

    public static final String REASON_UNAVAILABLE = "UNAVAILABLE";

    /** Frozen reason vocabulary for {@code 409 CHECKPOINT_NOT_AVAILABLE}. */
    public static final String REASON_MISSING = "MISSING";
    public static final String REASON_EXPIRED = "EXPIRED";
    public static final String REASON_DEGRADED = "DEGRADED";
    public static final String REASON_INVALID_REQUEST = "INVALID_REQUEST";
    public static final String REASON_TOO_LARGE = "TOO_LARGE";

    /**
     * Capture reasons that survive into the durable {@code unrollableReason}.
     * Only {@link RuntimeCheckpointClient.Outcome#UNAVAILABLE} may propagate these;
     * gate-only reasons ({@link #REASON_EXPIRED}, {@link #REASON_MISSING},
     * {@link #REASON_DEGRADED}, {@link #REASON_TOO_LARGE}) and unknown/transport
     * values still normalize to {@link #REASON_UNAVAILABLE}.
     */
    private static final Set<String> PROPAGATED_CAPTURE_REASONS = Set.of(
            "GIT_UNAVAILABLE",
            "GIT_TOO_OLD",
            "GIT_FAILED",
            "WORKSPACE_UNKNOWN",
            "NESTED_REPO_LIMIT");

    /** Retention constants: newest N slices + TTL days per workspace. */
    public static final int RETENTION_MAX_RUNS = 50;
    public static final int RETENTION_TTL_DAYS = 30;

    /** Changed-file projection cap of the public checkpoint view. */
    static final int MAX_VIEW_FILES = 20;
    /** Suspect entries kept in the revert summary. */
    static final int MAX_SUMMARY_SUSPECTS = 20;
    /** PLAN-0338: startup compensation batch bound per boot. */
    static final int MAX_SWEEP_RUNS = 100;

    /** SSE event announcing checkpoint lifecycle changes on the session channel. */
    static final String SSE_EVENT_RUN_CHECKPOINT = "run_checkpoint";

    /** ChatRun terminal statuses (mirrors {@code ChatController} terminal transitions). */
    private static final List<String> TERMINAL_RUN_STATUSES = List.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");

    /** ChatRun non-terminal statuses (mirrors {@code ChatRunCancellationService}); revert refuses while any is present. */
    private static final List<String> NON_TERMINAL_RUN_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "dispatching", "cancelling");

    /** PLAN-0338: a terminal Run counts as abnormal unless it succeeded or was cancelled. */
    private static final List<String> NORMAL_RUN_STATUSES = List.of("succeeded", "cancelled");

    private final RunCheckpointRepository checkpoints;
    private final RuntimeCheckpointClient runtime;
    /** PLAN-0641 M3 T4.2: durable audit for forced (dirty-nested-repo) reverts. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger;

    /** task-548：回滚进 audit_logs（fail-open，效果已在 Runtime 发生、不可撤销）。 */
    private com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit revertAudit;

    /** 未注入审计组件时被静默跳过的回滚数（0 才正常；非 0 = 有回滚没进审计面）。 */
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

    /**
     * 回滚审计的唯一出口：组件没注入时也留痕（可 grep 事件名 + 计数），
     * 否则「没发生」与「没记录」在事后无法区分。
     */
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
    /** PLAN-0641 T7.2 fix: legacy-gate root paths resolve against the workspace hostPath. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.repository.WorkspaceRepository workspaceRepository;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sseManager;
    private final AtomicLong captureSequence = new AtomicLong();
    private final java.util.Set<String> captureInFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService captureExecutor;

    /** PLAN-0641 F1 warm (contract §3): best-effort cache warm from primary-root captures. */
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

    /** Fire-and-forget capture used by terminal transitions; never throws or blocks them. */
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

    /**
     * Captures one Run into one slice **per declared root** (PLAN-0639 M8).
     *
     * <p>Before M8 this method issued exactly one capture, so a workspace with a
     * second declared root got no slice for it (the "silent no-op" M7 exposed).
     * Now the Run is captured once per root: the primary root first
     * ({@code root_id == workspaceId}), then every other active declared root in
     * stable root-id order. Each root is independent — a failing root records its
     * own {@code degraded} row and never blocks the remaining roots — and the
     * aggregate is one {@code run_checkpoint_capture_summary} log line.</p>
     *
     * <p>Idempotent per (run, root): an already captured root is skipped. The
     * boolean result keeps its pre-M8 meaning = "this call persisted the primary
     * root's captured row". task-578: that is **not** the same fact as "how many
     * rows this round wrote" — a multi-root Run can persist a secondary root while
     * its primary root degrades — so the startup sweep no longer derives its
     * counter from this boolean; it reads {@link CaptureOutcome#rowsCaptured()}.</p>
     */
    public boolean captureCheckpoint(String runId) {
        return captureRun(runId).primaryPersisted();
    }

    /** task-578: one Run's capture round told apart by what it persisted. */
    private record CaptureOutcome(boolean primaryPersisted, int rowsCaptured) {
        static final CaptureOutcome NONE = new CaptureOutcome(false, 0);
    }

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
            List<String> roots = captureRoots(workspaceId);
            Set<String> alreadyCaptured = capturedRoots(runId, workspaceId);
            boolean abnormal = isAbnormalStatus(run.getStatus());
            boolean primaryPersisted = false;
            int captured = 0;
            int failed = 0;
            int skipped = 0;
            for (String rootId : roots) {
                if (alreadyCaptured.contains(rootId)) {
                    skipped++;
                    continue;
                }
                boolean rootPersisted = captureOneRoot(run, rootId, abnormal);
                if (rootPersisted) {
                    captured++;
                    if (rootId.equals(workspaceId)) {
                        primaryPersisted = true;
                    }
                } else {
                    failed++;
                }
            }
            if (roots.size() > 1 || captured > 0 || failed > 0) {
                logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_summary runId={} "
                                + "workspaceId={} roots={} captured={} failed={} skipped={}",
                        runId, workspaceId, roots.size(), captured, failed, skipped);
            }
            return new CaptureOutcome(primaryPersisted, captured);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_failed runId={} failureType={}",
                    runId, e.getClass().getName());
            return CaptureOutcome.NONE;
        } finally {
            captureInFlight.remove(runId);
        }
    }

    /**
     * One root of one Run: capture, persist, and never throw upward so the caller's
     * loop can continue with the remaining roots.
     */
    private boolean captureOneRoot(ChatRun run, String rootId, boolean abnormal) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        try {
            // Primary root keeps the 5-argument (pre-M8) call so its request body stays
            // byte-identical; only a declared non-primary root adds `rootId`.
            RuntimeCheckpointClient.CaptureResult result = rootId.equals(workspaceId)
                    ? runtime.capture(workspaceId, runId, run.getUserId(), captureCallId(runId), abnormal)
                    : runtime.capture(workspaceId, rootId, runId, run.getUserId(),
                            captureCallId(runId), abnormal);
            return switch (result.outcome()) {
                case OK -> {
                    // PLAN-0641 F1 warm (contract §3): best-effort, never fails the capture.
                    nestedReposService.warmFromCapture(workspaceId, rootId, result.nestedRepos());
                    yield persistCaptured(run, rootId, result, abnormal);
                }
                case INVALID_REQUEST -> {
                    persistDegraded(run, rootId, REASON_INVALID_REQUEST, result.reason());
                    yield false;
                }
                case UNAVAILABLE -> {
                    String reason = result.reason();
                    String durable = reason != null && PROPAGATED_CAPTURE_REASONS.contains(reason)
                            ? reason
                            : REASON_UNAVAILABLE;
                    persistDegraded(run, rootId, durable, reason);
                    yield false;
                }
                default -> {
                    // Transport/404/unknown outcomes never propagate a capture reason,
                    // even if a proxy happens to echo an allowlisted token.
                    persistDegraded(run, rootId, REASON_UNAVAILABLE, result.reason());
                    yield false;
                }
            };
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_failed runId={} "
                            + "workspaceId={} rootId={} failureType={} detail={}",
                    runId, workspaceId, rootId, e.getClass().getName(), e.getMessage());
            // A thrown capture for this root is still a capture failure for this root:
            // record the degraded attribution instead of leaving the root silently
            // missing from the projection, then let the caller continue with the rest.
            try {
                persistDegraded(run, rootId, REASON_UNAVAILABLE, e.getClass().getName());
            } catch (Exception persistError) {
                logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_capture_root_degrade_failed "
                                + "runId={} rootId={} failureType={}",
                        runId, rootId, persistError.getClass().getName());
            }
            return false;
        }
    }

    /**
     * The ordered roots one Run must be captured for: the primary root first
     * ({@code root_id == workspaceId}, the primary-root invariant), then the other
     * active declared roots sorted by root id so the capture order is stable
     * across runs and processes.
     *
     * <p>A workspace with no declared-root rows degrades to the single primary root,
     * which is exactly the pre-M8 behaviour for legacy and unmaterialized
     * workspaces.</p>
     *
     * <p>A **read failure is not degraded**: if the root set cannot be read we cannot
     * know which roots this Run owns, and capturing only the primary root would
     * silently leave the other roots without a slice. The exception propagates to
     * {@link #captureCheckpoint}'s outer catch, which aborts this capture and leaves
     * the Run for the next terminal/sweep attempt (fail-closed, pre-M8 shape).</p>
     */
    private List<String> captureRoots(String workspaceId) {
        if (isBlank(workspaceId)) {
            return List.of();
        }
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        ordered.add(workspaceId);
        List<WorkspaceRoot> roots =
                workspaceRoots.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(
                        UUID.fromString(workspaceId));
        roots.stream()
                .map(root -> root.getId() == null ? null : root.getId().toString())
                .filter(Objects::nonNull)
                .filter(rootId -> !rootId.equals(workspaceId))
                .sorted()
                .forEach(ordered::add);
        return List.copyOf(ordered);
    }

    /**
     * Roots of this Run that already hold a captured row (per-root idempotency).
     *
     * <p>A row without {@code root_id} is read as the primary root: the database has
     * enforced {@code NOT NULL} since V76 and backfilled every legacy row from
     * {@code workspace_id}, so a null here can only come from an unmigrated dev
     * database or an in-memory fixture — treating it as "unknown root" would
     * re-capture a root that already has a slice.</p>
     *
     * <p>A read failure propagates for the same reason as {@link #captureRoots}:
     * without the idempotency view a capture could duplicate an existing row.</p>
     */
    private Set<String> capturedRoots(String runId, String workspaceId) {
        return checkpoints.findBySourceRunIdAndWorkspaceId(runId, workspaceId).stream()
                .filter(row -> isCapturedState(row.getState()))
                .map(row -> isBlank(row.getRootId()) ? workspaceId : row.getRootId())
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Startup sweep (PLAN-0338 slice model): capture terminal Runs whose **primary root** has no
     * captured row — a CP crash before the terminal capture, an upgrade from the interval model, or
     * (task-591) a multi-root Run where the primary root degraded while a secondary root succeeded.
     * The selection predicate and {@link #capturedRoots} must agree on what "captured" means, at the
     * root level, or a partially captured Run is never repaired.
     * Bounded to {@link #MAX_SWEEP_RUNS} rows per boot; each capture is
     * idempotent, so repeating the sweep is safe. Returns the number of Runs
     * this pass persisted at least one captured row for.
     */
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
        // task-578: two facts, two names. "How many Runs did this round capture" and "how many rows did
        // it write" differ on multi-root Runs (a secondary root can persist while the primary degrades),
        // so the log no longer prints one number called "captured" for both readers.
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

    // ── PLAN-0328 M3 W2: public checkpoint surface (view / revert / file / git) ──

    /** Service-level gate verdict; the controller maps each value to one HTTP shape. */
    public enum Gate {
        OK,
        /** 409 CHECKPOINT_NOT_AVAILABLE {reason} — missing/expired/degraded row. */
        NOT_AVAILABLE,
        /** 409 CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED — type changes not acknowledged. */
        TYPE_CHANGES_UNACKNOWLEDGED,
        /** 409 CHECKPOINT_RESTORE_LOCKED — another restore holds the workspace restore lock. */
        RESTORE_LOCKED,
        /** 409 RUN_ACTIVE — a ChatRun is active in the workspace; revert must wait. */
        RUN_ACTIVE,
        /** 409 ROOT_DELETED — the slice's root was soft-deleted; frozen readable, execute-revert refused. */
        ROOT_DELETED,
        /** 400 CHECKPOINT_INVALID_REQUEST — malformed blob request. */
        INVALID_REQUEST,
        /** 413 CHECKPOINT_BLOB_TOO_LARGE — preview cap exceeded. */
        TOO_LARGE,
        /** 404 CHECKPOINT_NOT_FOUND — the path is absent from the slice tree. */
        FILE_NOT_FOUND,
        /** 503 CHECKPOINT_UNAVAILABLE {reason} — Runtime slice refs unreachable. */
        UNAVAILABLE,
        /** 409 CHECKPOINT_BUSY — Runtime cleanup overlaps capture or restore. */
        CLEANUP_BUSY,
        /** 409 NESTED_REPO_DIRTY — undeclared nested repos have uncommitted changes (force overrides). */
        NESTED_REPO_DIRTY,
        /** 409 NESTED_REPO_UNCONFIRMED — head-drifted nested repos not fully acknowledged. */
        NESTED_REPO_UNCONFIRMED,
        /** 409 CROSS_ROOT_LEGACY_SLICE — the slice predates a child root declaration (PLAN-0641 M4). */
        CROSS_ROOT_LEGACY_SLICE
    }

    /** Revert projection of the checkpoint view ({state,at,counts,ref,attemptCount}). */
    public record RevertView(String state, Instant at, Map<String, Object> counts, String ref,
                             int attemptCount) {}

    /**
     * PLAN-0640 T1: one descendant session whose post-target work overlaps the
     * paths a revert to the target slice will roll back. Explanatory only — the
     * warning never blocks the restore (D40-2: data is forward-recoverable).
     */
    public record DescendantImpact(String sessionId, List<String> overlappingPaths) {}

    /**
     * Public workspace slice projection. Expired rows are omitted by {@link #list}.
     * {@code actorPrincipalId} mirrors {@code chat_runs.agent_principal_id}
     * (PLAN-0623 V92); it stays null on legacy rows — no backfill, no migration.
     */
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

    /** Retention constants plus the workspace's current run/ref counts (read-only). */
    public record RetentionView(int maxRuns, int ttlDays, boolean unsealedNeverDeleted,
                                long currentRuns, long currentRefs) {}

    /** Lists all non-expired checkpoint slices for a workspace. */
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

    /**
     * PLAN-0640 T2: one batch lookup of {@code chat_runs.agent_principal_id} for the
     * whole projection (JOIN via {@code findAllById}), keeping the run table the single
     * source of truth instead of a second durable column.
     */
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

    /**
     * PLAN-0641 M4 T5.1/T5.2: legacy-slice boundary for one row — see
     * {@link LegacySliceBoundary}. The roots are read through the same active-root query the capture
     * path uses, so a soft-deleted root never re-enters the gate (its slices are refused earlier with
     * ROOT_DELETED).
     */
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
        // legacy hostPath 形态没有持久化的主根行：先合成主根（rootId = workspaceId），否则
        // 分界函数拿不到切片根路径；声明根的 workspace 相对路径按主根解析为绝对路径。
        java.util.List<LegacySliceBoundary.RootRef> roots = new java.util.ArrayList<>();
        roots.add(new LegacySliceBoundary.RootRef(workspaceId, primaryPath,
                workspace == null ? null : workspace.getCreatedAt()));
        roots.addAll(workspaceRoots
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId))
                .stream()
                .filter(root -> root.getId() != null && !root.getId().toString().equals(workspaceId))
                .map(root -> new LegacySliceBoundary.RootRef(
                        root.getId() == null ? null : root.getId().toString(),
                        absoluteRootPath(primaryPath, root.getHostPath()),
                        root.getCreatedAt()))
                .toList());
        return LegacySliceBoundary.legacyChildRoots(roots, sliceRootId, row.getCapturedAt());
    }

    /** 相对声明根路径按主根 hostPath 解析为绝对路径（与执行 spec 的 roots 同源）。 */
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

    /**
     * Read-only revert dry-run against the row's slice ref. A Runtime 404 for a row
     * the CP still considers captured flips the row to {@code expired} once
     * (decision #74 first consumer) and answers
     * {@code 409 CHECKPOINT_NOT_AVAILABLE {reason=EXPIRED}}.
     */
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
        // PLAN-0639 D39-3: preview stays allowed for a soft-deleted root — its slices are frozen
        // readable (the shadow repo is archived in place); only execute-revert is refused.
        // PLAN-0639 M8: the primary root keeps the pre-M8 call shape (and wire body);
        // only a declared non-primary root switches to the root-routed overload.
        String previewRoot = wireRootId(capturedRow);
        RuntimeCheckpointClient.RevertPreview preview = previewRoot == null
                ? runtime.previewRevert(workspaceId, sliceRef)
                : runtime.previewRevert(workspaceId, previewRoot, sliceRef);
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

    /**
     * Executes the restore to the row's slice ref. On success/partial the CP
     * records {@code revert_state}/{@code revert_ref}/{@code revert_summary}/
     * {@code reverted_at} plus the attempt counter under a captured-state guard;
     * bookkeeping is best-effort and never rewrites the Runtime's result.
     */
    public RevertOutcome revert(String workspaceId, String sliceRef,
                                List<String> acknowledgeTypeChanges, boolean force,
                                List<String> acknowledgeNestedRepos) {
        // task-548: 审计要回答「谁」。调用面（controller/tests）不带 principal，这里从租户上下文取；
        // 取不到就记 none —— 不编造主体，也不因此阻断回滚。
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
        // PLAN-0639 D39-3: a soft-deleted root keeps its historical slices readable (preview
        // still works) but must never be written back. The root's host path is no longer in the
        // declared set, so a restore could only fail later as a SymlinkEscape at the fs layer;
        // the service layer answers the explicit 409 ROOT_DELETED instead.
        if (rootWasDeleted(capturedRow)) {
            return new RevertOutcome(Gate.ROOT_DELETED, "ROOT_DELETED", null,
                    Map.of("rootId", capturedRow.getRootId()));
        }
        // PLAN-0641 M4 T5.2 (B4=(a)): a slice captured before a child root was declared still carries
        // that child path flat inside this root's shadow slice; writing it back would land in another
        // declared root's host directory (per-root invariant). Refuse the execute; the read faces
        // (list/diff/preview) stay available and the rescue path is documented in the PLAN evidence.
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
        RuntimeCheckpointClient.RevertResult result = revertRoot == null
                ? runtime.revert(workspaceId, sliceRef, acknowledgeTypeChanges, force,
                        acknowledgeNestedRepos)
                : runtime.revert(workspaceId, revertRoot, sliceRef, acknowledgeTypeChanges, force,
                        acknowledgeNestedRepos);
        return switch (result.outcome()) {
            case OK -> {
                recordRevert(capturedRow, result, actorUserId);
                // PLAN-0641 M3 T4.2: a forced revert over dirty nested repos is audited
                // with the repository roots (never file content / arguments).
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
            // PLAN-0641 M3 T4.2: the Runtime names the repo roots in the problem's `nestedRepos`;
            // the client keeps the parsed problem, so pass the list through for the UI.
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

    /**
     * Reads one plain-text file from the run's slice tree. A Runtime
     * {@code NOT_FOUND} is passed through unchanged (it may be a missing path
     * inside a healthy slice — never treated as expiry here).
     */
    public FileOutcome checkpointFile(String workspaceId, String path, String sliceRef) {
        RunCheckpoint row = findSlice(workspaceId, sliceRef);
        GateVerdict verdict = rowGate(row);
        if (verdict != null) {
            return new FileOutcome(verdict.gate(), verdict.reason(), null, null, Map.of());
        }
        String blobRoot = wireRootId(row);
        RuntimeCheckpointClient.BlobResult blob = blobRoot == null
                ? runtime.checkpointBlob(workspaceId, sliceRef, path)
                : runtime.checkpointBlob(workspaceId, blobRoot, sliceRef, path);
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

    /** Read-only user-repository status (dual-diff "待提交" side). */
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

    /** Retention constants plus current slice/ref counts of one workspace. */
    public RetentionView retention(String workspaceId) {
        long slices = checkpoints.countByWorkspaceId(workspaceId);
        long refs = checkpoints.countSliceRefs(workspaceId);
        return new RetentionView(RETENTION_MAX_RUNS, RETENTION_TTL_DAYS, true, slices, refs);
    }

    /** Runs the Runtime retention sweep and returns its counts. */
    public GcOutcome gc(String workspaceId) {
        RuntimeCheckpointClient.GcResult result = runtime.gc(workspaceId);
        return switch (result.outcome()) {
            case OK -> new GcOutcome(Gate.OK, null, result.counts());
            case UNAVAILABLE -> new GcOutcome(Gate.UNAVAILABLE,
                    valueOrDefault(result.reason(), REASON_UNAVAILABLE), Map.of());
            default -> new GcOutcome(Gate.UNAVAILABLE, REASON_UNAVAILABLE, Map.of());
        };
    }

    /** Cleans Runtime first, then physically removes the workspace projection rows. */
    public CleanupOutcome cleanup(String workspaceId) {
        RuntimeCheckpointClient.CleanupResult result = runtime.cleanup(workspaceId);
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
                            + "workspaceId={} removed={} deletedRows={}",
                    workspaceId, result.removed(), deletedRows);
            return new CleanupOutcome(Gate.OK, null, result.removed(), deletedRows, Map.of());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_cleanup_projection_failed "
                            + "workspaceId={} failureType={}", workspaceId, e.getClass().getName(), e);
            return new CleanupOutcome(Gate.UNAVAILABLE, "PROJECTION_DELETE_FAILED", result.removed(), 0,
                    Map.of());
        }
    }

    /** Gate verdict for row-state dependent operations; null when the row is usable. */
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
        return null;
    }

    private record GateVerdict(Gate gate, String reason) {}

    /** Flips a captured row to expired exactly once (conditional update). */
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

    /**
     * Revert bookkeeping conditionally updates the checkpoint row with the
     * frozen summary JSON; suspects are capped at {@link #MAX_SUMMARY_SUSPECTS}.
     */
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
            // 带资源标识：将来有人查「哪几次回滚被跳过」，日志是唯一线索，不带标识的 WARN 等于没有。
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_revert_bookkeeping_skipped runId={} "
                            + "workspaceId={} checkpointId={} sliceRef={} revertState={} reason={}",
                    row.getSourceRunId(), row.getWorkspaceId(), row.getId(), result.sliceRef(),
                    revertState, bookkeepingFailed ? "bookkeeping_failed" : "state_changed");
            // task-548: 记的是「谁尝试做了什么」——被跳过/记账失败的尝试同样要留行，结果标准确值。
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
        // task-548: 记账成功后才记审计 —— 记账被跳过（状态被并发改过）的回滚不造假记录。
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
        // PLAN-0338: the Runtime no longer writes a rollback audit ref; the
        // restored slice ref is recorded instead (until the PLAN-0339 rebuild).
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

    /**
     * Emits the {@code run_checkpoint} SSE on the run's session channel. Best-effort:
     * a missing emitter or a send failure never affects the lifecycle transition.
     */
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

    /** The row of one (run, workspace, root) — the per-root idempotency lookup. */
    private RunCheckpoint findSourceRun(String sourceRunId, String workspaceId, String rootId) {
        if (isBlank(sourceRunId) || isBlank(workspaceId) || isBlank(rootId)) {
            return null;
        }
        return checkpoints.findBySourceRunIdAndWorkspaceIdAndRootId(sourceRunId, workspaceId, rootId)
                .orElse(null);
    }

    /**
     * PLAN-0639 M8: the `rootId` to put on the Runtime wire for one row — {@code null}
     * when the row belongs to the primary root, so a single-root workspace keeps the
     * pre-M8 request body and the pre-M8 Runtime path.
     */
    private static String wireRootId(RunCheckpoint row) {
        if (row == null || isBlank(row.getRootId()) || row.getRootId().equals(row.getWorkspaceId())) {
            return null;
        }
        return row.getRootId();
    }

    /**
     * PLAN-0639 D39-3: whether the slice's root is **known and soft-deleted**.
     *
     * <p>A row without {@code root_id}, a malformed id, or an id with no {@code workspace_roots}
     * row (legacy/unmigrated fixture) is <b>not</b> treated as deleted: those predate root CRUD and
     * must keep the pre-M8 revert behaviour. Only a persisted row that belongs to this workspace
     * and carries {@code deleted_at} blocks the restore.</p>
     */
    private boolean rootWasDeleted(RunCheckpoint row) {
        if (row == null || isBlank(row.getRootId())) {
            return false;
        }
        try {
            UUID rootId = UUID.fromString(row.getRootId());
            UUID workspaceId = UUID.fromString(row.getWorkspaceId());
            return workspaceRoots.findById(rootId)
                    .map(root -> root.getDeletedAt() != null
                            && workspaceId.equals(root.getWorkspaceId()))
                    .orElse(false);
        } catch (IllegalArgumentException malformedId) {
            return false;
        }
    }

    private RunCheckpoint findSlice(String workspaceId, String sliceRef) {
        if (isBlank(workspaceId) || isBlank(sliceRef)) {
            return null;
        }
        return checkpoints.findByWorkspaceIdAndSliceRef(workspaceId, sliceRef).orElse(null);
    }

    /** Restoring under an active ChatRun is unsafe: revert refuses while the workspace has one. */
    private boolean hasActiveRun(String workspaceId) {
        return !isBlank(workspaceId)
                && chatRuns.existsByWorkspaceIdAndStatusIn(workspaceId, NON_TERMINAL_RUN_STATUSES);
    }

    /**
     * PLAN-0640 T1: BFS the durable V37 spawn edge
     * ({@code sessions.spawned_from_session_id}, kind={@code spawn}) starting from the
     * reverted slice's session, then intersect each descendant session's post-target
     * slice paths with the paths the revert will roll back (the union of all captured
     * slices captured after the target). Defensive visited set: delegation edges are
     * acyclic by construction, but the probe must never loop or fail the revert.
     */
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

    /** Transitive spawn descendants of one session (the root itself is excluded). */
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
                // Defensive: a malformed session id simply cannot expand any further.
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

    /** Persists a changed capture; no-change captures deliberately have no CP row. */
    private boolean persistCaptured(ChatRun run, String rootId, RuntimeCheckpointClient.CaptureResult result, boolean abnormal) {
        String runId = run.getId().toString();
        String workspaceId = run.getWorkspaceId();
        if (result.noChange()) {
            logger.info("[LIFECYCLE] service=cp event=run_checkpoint_capture_no_change "
                            + "runId={} workspaceId={}", runId, workspaceId);
            return false;
        }
        if (isBlank(result.sliceRef())) {
            persistDegraded(run, rootId, REASON_UNAVAILABLE, "missing_slice_ref");
            return false;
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
        // PLAN-0639 M7 (VM11): the root the Runtime actually captured instead of a
        // hardcoded workspace guess. A pre-M7 Runtime reports no root, and a
        // primary-root capture reports the workspace id, so single-root rows keep
        // the historical attribution byte-for-byte.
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
            return false;
        }
        logger.info("[LIFECYCLE] service=cp event=run_checkpoint_captured runId={} workspaceId={} state={} "
                        + "noChange={} changedFiles={}",
                runId, workspaceId, state, result.noChange(), result.changedFiles().size());
        emitRunCheckpoint(row, null);
        return true;
    }

    /** Records one failed capture as a degraded row; never overwrites a captured row. */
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
            // PLAN-0639 M8: the row is attributed to the root this capture attempt
            // targeted (not the workspace), so a failed secondary root keeps its own
            // degraded row while the primary root stays independent.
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
