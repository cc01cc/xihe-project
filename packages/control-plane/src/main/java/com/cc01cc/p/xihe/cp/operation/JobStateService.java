package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import com.cc01cc.p.xihe.cp.operation.repository.WorkspaceJobRepository;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class JobStateService {
    private static final Logger logger = LoggerFactory.getLogger(JobStateService.class);
    public static final int SCHEMA_VERSION = 1;
    public static final String SCOPE_RUN = "run";
    public static final String SCOPE_SESSION = "session";
    public static final String SCOPE_WORKSPACE = "workspace";
    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_INTERRUPTED = "interrupted";
    private static final Set<String> ACTIVE = Set.of(STATUS_PENDING, STATUS_RUNNING);
    private static final Set<String> TERMINAL =
            Set.of("succeeded", "cancelled", "timeout", "orphaned", STATUS_INTERRUPTED);
    public static final String REASON_USER_CANCEL = "user_cancel";
    public static final String REASON_SCOPE_RUN_END = "scope_run_end";
    public static final String REASON_SCOPE_SESSION_STOP = "scope_session_stop";
    public static final String REASON_WORKSPACE_DESTROY = "workspace_destroy";
    public static final String REASON_RUNTIME_RESTART = "runtime_restart";
    public static final String REASON_DESTROY_ORPHAN = "destroy_orphan";
    public static final String REASON_JOB_MISSING = "job_missing";
    private static final String TOOL_START = "start_background_process";
    private static final String TOOL_GET = "get_background_process";
    private static final String TOOL_CANCEL = "cancel_background_process";
    private static final Set<String> JOB_TOOLS = Set.of(TOOL_START, TOOL_GET, TOOL_CANCEL);
    private final WorkspaceJobRepository jobs;
    private final WorkspaceJobHistoryWriter historyWriter;
    private final DbLockTimeout dbLockTimeout;
    private final ObjectMapper objectMapper;
    private final ApplicationContext applicationContext;
    private final TriggerEventPublisher triggerEvents;
    private final JobStateToolSync toolSync;
    private final JobStateStateWriter stateWriter;
    public JobStateService(WorkspaceJobRepository jobs,
                           WorkspaceJobHistoryWriter historyWriter,
                           DbLockTimeout dbLockTimeout,
                           ObjectMapper objectMapper,
                           ApplicationContext applicationContext,
                           TriggerEventPublisher triggerEvents) {
        this.jobs = jobs;
        this.historyWriter = historyWriter;
        this.dbLockTimeout = dbLockTimeout;
        this.objectMapper = objectMapper;
        this.applicationContext = applicationContext;
        this.triggerEvents = triggerEvents;
        this.toolSync = new JobStateToolSync(this, objectMapper);
        this.stateWriter = new JobStateStateWriter(jobs, historyWriter, objectMapper, triggerEvents);
    }
    private JobStateService self() {
        return applicationContext.getBean(JobStateService.class);
    }
    public record ToolJobProvenance(String workspaceId, String userId,
                                    String sessionId, String runId, String toolCallId) { }
    public void applyToolResult(ToolJobProvenance provenance, String toolName, String responseBody) {
        toolSync.apply(provenance, toolName, responseBody);
    }
    public void syncJobInfoById(UUID workspaceJobId, String workspaceId, JsonNode job) {
        toolSync.syncJobInfoById(workspaceJobId, workspaceId, job);
    }
    public void upsertWithProvenance(ToolJobProvenance provenance, Map<String, Object> incoming) {
        if (provenance == null || incoming == null || incoming.isEmpty()) {
            return;
        }
        try {
            self().upsertWithProvenanceInNewTx(provenance, incoming);
        } catch (DataIntegrityViolationException race) {
            logger.info("[LIFECYCLE] service=cp event=job_state_create_race toolCallId={}",
                    provenance.toolCallId());
            try {
                self().upsertWithProvenanceInNewTx(provenance, incoming);
            } catch (RuntimeException retryFailure) {
                logger.warn("[LIFECYCLE] service=cp event=job_state_upsert_failed toolCallId={} error={}",
                        provenance.toolCallId(), retryFailure.getMessage());
            }
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_upsert_failed toolCallId={} error={}",
                    provenance.toolCallId(), e.getMessage());
        }
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void upsertWithProvenanceInNewTx(ToolJobProvenance provenance,
                                            Map<String, Object> incoming) {
        dbLockTimeout.apply();
        WorkspaceJob row = null;
        UUID toolCallId = JobStateStateWriter.parseUuid(provenance.toolCallId());
        if (toolCallId != null) {
            row = jobs.findByToolCallIdForUpdate(toolCallId).orElse(null);
        }
        if (row == null) {
            stateWriter.createFromProvenance(provenance, incoming);
            return;
        }
        stateWriter.applyIncoming(row, incoming);
    }
    public void upsertById(UUID workspaceJobId, Map<String, Object> incoming) {
        if (workspaceJobId == null || incoming == null || incoming.isEmpty()) {
            return;
        }
        Object incomingStatus = incoming.get("status");
        if (incomingStatus != null && TERMINAL.contains(JobStateStateWriter.str(incomingStatus))) {
            upsertByIdOrThrow(workspaceJobId, incoming);
            return;
        }
        try {
            self().upsertByIdInNewTx(workspaceJobId, incoming);
        } catch (DataIntegrityViolationException race) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_upsert_conflict jobId={}",
                    workspaceJobId, race);
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_upsert_failed jobId={}",
                    workspaceJobId, e);
        }
    }
    public void upsertByIdOrThrow(UUID workspaceJobId, Map<String, Object> incoming) {
        if (workspaceJobId == null || incoming == null || incoming.isEmpty()) {
            throw new IllegalArgumentException("workspaceJobId and incoming state are required");
        }
        self().upsertByIdInNewTx(workspaceJobId, incoming);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void upsertByIdInNewTx(UUID workspaceJobId, Map<String, Object> incoming) {
        dbLockTimeout.apply();
        WorkspaceJob row = jobs.findByIdForUpdate(workspaceJobId)
                .orElseThrow(() -> new IllegalStateException(
                        "workspace_jobs row not found: " + workspaceJobId));
        stateWriter.applyIncoming(row, incoming);
    }
    public WorkspaceJob createJob(WorkspaceJob row, Map<String, Object> initialState) {
        return stateWriter.createJob(row, initialState);
    }
    @Transactional(readOnly = true)
    public Optional<JobArchive> findByJobId(UUID workspaceJobId) {
        if (workspaceJobId == null) {
            return Optional.empty();
        }
        return jobs.findById(workspaceJobId).map(this::toArchive);
    }
    @Transactional(readOnly = true)
    public Optional<JobArchive> findOwned(UUID workspaceJobId, String workspaceId) {
        if (workspaceJobId == null || workspaceId == null || workspaceId.isBlank()) {
            return Optional.empty();
        }
        WorkspaceJob row = jobs.findById(workspaceJobId).orElse(null);
        if (row == null || !workspaceId.equals(row.getWorkspaceId().toString())) {
            return Optional.empty();
        }
        return Optional.of(toArchive(row));
    }
    @Transactional(readOnly = true)
    public List<JobStateRef> findRunningSince(Instant createdAfter) {
        List<JobStateRef> refs = new ArrayList<>();
        for (WorkspaceJob row : jobs.findByStatusAndCreatedAtAfter(STATUS_RUNNING, createdAfter)) {
            if (row.getRuntimeJobId() == null || row.getRuntimeJobId().isBlank()) {
                continue;
            }
            refs.add(new JobStateRef(row.getId(), row.getRuntimeJobId(), row.getWorkspaceId().toString()));
        }
        return refs;
    }
    @Transactional(readOnly = true)
    public boolean hasRunningForWorkspace(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return false;
        }
        UUID id = JobStateStateWriter.parseUuid(workspaceId);
        return id != null && jobs.existsByWorkspaceIdAndStatusIn(id, ACTIVE);
    }
    @Transactional(readOnly = true)
    public int activeJobCount(String workspaceId) {
        UUID id = JobStateStateWriter.parseUuid(workspaceId);
        if (id == null) {
            return 0;
        }
        return jobs.findByWorkspaceIdAndStatusInOrderByCreatedAtAsc(id, ACTIVE).size();
    }
    public int markOrphanedForWorkspace(String workspaceId, Set<String> aliveJobIds) {
        if (workspaceId == null) {
            return 0;
        }
        UUID id = JobStateStateWriter.parseUuid(workspaceId);
        if (id == null) {
            return 0;
        }
        int marked = 0;
        for (WorkspaceJob row : jobs.findByWorkspaceIdAndStatusInOrderByCreatedAtAsc(id, ACTIVE)) {
            if (aliveJobIds != null && (row.getRuntimeJobId() == null
                    || !aliveJobIds.contains(row.getRuntimeJobId()))) {
                continue;
            }
            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("status", "orphaned");
            incoming.put("cancelReason", "destroy_orphan");
            upsertByIdOrThrow(row.getId(), incoming);
            marked++;
        }
        if (marked > 0) {
            logger.info("[LIFECYCLE] service=cp event=job_state_orphaned workspaceId={} count={} enumeration={}",
                    workspaceId, marked, aliveJobIds == null ? "failed" : "ok");
        }
        return marked;
    }
    public record JobStateRef(UUID workspaceJobId, String jobId, String workspaceId) { }
    public record JobArchive(String jobId, String workspaceId, String scope,
                             String status, String startedAt, Integer exitCode, Long timeoutSecs,
                             String cancelReason, String endedAt,
                             String backendKind, String executionMode, String source, String actorType,
                             String createdAt, String cleanupStatus, String errorCode,
                             String runtimeBootId, String sessionId, String runId) {
        public boolean terminal() {
            return TERMINAL.contains(status);
        }
        public boolean active() {
            return status != null && ACTIVE.contains(status);
        }
    }
    public record ActiveJob(UUID workspaceJobId, JobArchive archive) { }
    JobArchive toArchive(WorkspaceJob row) {
        Map<String, Object> payload = stateWriter.readJson(row.getState());
        return new JobArchive(
                row.getRuntimeJobId(),
                row.getWorkspaceId().toString(),
                row.getScope(),
                row.getStatus(),
                JobStateStateWriter.str(payload.get("startedAt")),
                payload.get("exitCode") instanceof Number number ? number.intValue() : null,
                payload.get("timeoutSecs") instanceof Number number ? number.longValue() : null,
                row.getCancelReason(),
                row.getEndedAt() == null ? JobStateStateWriter.str(payload.get("endedAt")) : row.getEndedAt().toString(),
                JobStateStateWriter.str(payload.get("backendKind")), JobStateStateWriter.str(payload.get("executionMode")),
                row.getSource(), JobStateStateWriter.str(payload.get("actorType")),
                row.getCreatedAt() == null ? JobStateStateWriter.str(payload.get("createdAt"))
                        : row.getCreatedAt().toString(),
                JobStateStateWriter.str(payload.get("cleanupStatus")),
                row.getErrorCode(), JobStateStateWriter.str(payload.get("runtimeBootId")),
                row.getSessionId() == null ? null : row.getSessionId().toString(),
                row.getRunId() == null ? null : row.getRunId().toString());
    }
    @Transactional(readOnly = true)
    public List<ActiveJob> findActiveForWorkspace(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return List.of();
        }
        UUID id = JobStateStateWriter.parseUuid(workspaceId);
        if (id == null) {
            return List.of();
        }
        List<ActiveJob> active = new ArrayList<>();
        for (WorkspaceJob row : jobs.findByWorkspaceIdAndStatusInOrderByCreatedAtAsc(id, ACTIVE)) {
            active.add(new ActiveJob(row.getId(), toArchive(row)));
        }
        return active;
    }
    @Transactional(readOnly = true)
    public List<ActiveJob> findActiveForScope(String scope, String boundaryKey) {
        String normalized = JobStateStateWriter.normalizeScope(scope);
        if (boundaryKey == null || boundaryKey.isBlank()) {
            return List.of();
        }
        UUID key = JobStateStateWriter.parseUuid(boundaryKey);
        if (key == null) {
            return List.of();
        }
        List<WorkspaceJob> rows = switch (normalized) {
            case SCOPE_RUN -> jobs.findByScopeAndRunIdAndStatusIn(normalized, key, ACTIVE);
            case SCOPE_WORKSPACE -> jobs.findByScopeAndWorkspaceIdAndStatusIn(normalized, key, ACTIVE);
            default -> jobs.findByScopeAndSessionIdAndStatusIn(normalized, key, ACTIVE);
        };
        List<ActiveJob> active = new ArrayList<>();
        for (WorkspaceJob row : rows) {
            active.add(new ActiveJob(row.getId(), toArchive(row)));
        }
        return active;
    }
    public int markInterruptedForRuntimeRestart(String workspaceId, String currentBootId) {
        if (workspaceId == null || currentBootId == null || currentBootId.isBlank()) {
            return 0;
        }
        int marked = 0;
        for (ActiveJob job : findActiveForWorkspace(workspaceId)) {
            String recorded = job.archive().runtimeBootId();
            if (recorded == null || recorded.isBlank() || currentBootId.equals(recorded)) {
                continue;
            }
            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("status", STATUS_INTERRUPTED);
            incoming.put("cancelReason", REASON_RUNTIME_RESTART);
            incoming.put("errorCode", "RUNTIME_RESTART");
            incoming.put("cleanupStatus", "failed");
            if (job.workspaceJobId() == null) {
                continue;
            }
            upsertByIdOrThrow(job.workspaceJobId(), incoming);
            marked++;
        }
        if (marked > 0) {
            logger.info("[LIFECYCLE] service=cp event=job_state_runtime_restart workspaceId={} count={}",
                    workspaceId, marked);
        }
        return marked;
    }
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listView(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return List.of();
        }
        UUID id = JobStateStateWriter.parseUuid(workspaceId);
        if (id == null) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (WorkspaceJob row : jobs.findByWorkspaceIdOrderByCreatedAtDesc(id)) {
            result.add(wireView(row));
        }
        return result;
    }
    @Transactional(readOnly = true)
    public Optional<Map<String, Object>> wireViewById(UUID workspaceJobId) {
        if (workspaceJobId == null) {
            return Optional.empty();
        }
        return jobs.findById(workspaceJobId).map(this::wireView);
    }
    public Map<String, Object> wireView(WorkspaceJob row) {
        Map<String, Object> payload = stateWriter.readJson(row.getState());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("jobId", row.getId().toString());
        view.put("runtimeJobId", row.getRuntimeJobId());
        view.put("workspaceId", row.getWorkspaceId().toString());
        view.put("sessionId", row.getSessionId() == null ? null : row.getSessionId().toString());
        view.put("runId", row.getRunId() == null ? null : row.getRunId().toString());
        view.put("source", row.getSource());
        view.put("scope", row.getScope());
        view.put("status", row.getStatus());
        view.put("startedAt", JobStateStateWriter.str(payload.get("startedAt")));
        view.put("endedAt", row.getEndedAt() == null ? JobStateStateWriter.str(payload.get("endedAt"))
                : row.getEndedAt().toString());
        view.put("exitCode", payload.get("exitCode") instanceof Number number ? number.intValue() : null);
        view.put("timeoutSecs", payload.get("timeoutSecs") instanceof Number number
                ? number.longValue() : null);
        view.put("cancelReason", row.getCancelReason());
        view.put("backendKind", JobStateStateWriter.str(payload.get("backendKind")));
        view.put("executionMode", JobStateStateWriter.str(payload.get("executionMode")));
        view.put("actorType", JobStateStateWriter.str(payload.get("actorType")));
        view.put("createdAt", row.getCreatedAt() == null ? JobStateStateWriter.str(payload.get("createdAt"))
                : row.getCreatedAt().toString());
        view.put("cleanupStatus", JobStateStateWriter.str(payload.get("cleanupStatus")));
        view.put("errorCode", row.getErrorCode());
        return view;
    }
    @Transactional(readOnly = true)
    public Optional<WorkspaceJob> findForReplay(String userId, String workspaceId,
                                                String sessionId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        UUID user = JobStateStateWriter.parseUuid(userId);
        UUID workspace = JobStateStateWriter.parseUuid(workspaceId);
        if (user == null || workspace == null) {
            return Optional.empty();
        }
        if (sessionId == null || sessionId.isBlank()) {
            return jobs.findSessionLessByKey(user, workspace, idempotencyKey);
        }
        UUID session = JobStateStateWriter.parseUuid(sessionId);
        if (session == null) {
            return Optional.empty();
        }
        return jobs.findByUserIdAndSessionIdAndIdempotencyKey(user, session, idempotencyKey);
    }
    @Transactional(readOnly = true)
    public List<WorkspaceJob> listByRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        UUID id = JobStateStateWriter.parseUuid(runId);
        if (id == null) {
            return List.of();
        }
        return jobs.findByRunIdOrderByCreatedAtAsc(id);
    }
    static boolean isTerminal(String status) {
        return TERMINAL.contains(Objects.toString(status, ""));
    }
    public static boolean isJobTool(String toolName) {
        return toolName != null && JOB_TOOLS.contains(toolName);
    }
}
