package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJobHistory;
import com.cc01cc.p.xihe.cp.operation.repository.WorkspaceJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** State payload merge, column sync and terminal event publication for workspace jobs. */
final class JobStateStateWriter {
    private static final Logger logger = LoggerFactory.getLogger(JobStateService.class);
    private static final Set<String> SCOPES = Set.of(JobStateService.SCOPE_RUN, JobStateService.SCOPE_SESSION,
            JobStateService.SCOPE_WORKSPACE);
    private static final Set<String> SOURCES = Set.of("ui", "agent", "runtime", "system", "mcp");
    private static final List<String> MERGE_KEYS =
            List.of("jobId", "workspaceId", "scope", "status", "startedAt", "exitCode", "timeoutSecs",
                    "cancelReason", "endedAt", "backendKind", "executionMode", "source", "actorType",
                    "createdAt", "cleanupStatus", "errorCode", "runtimeBootId", "sessionId", "runId");
    private final WorkspaceJobRepository jobs;
    private final WorkspaceJobHistoryWriter historyWriter;
    private final ObjectMapper objectMapper;
    private final TriggerEventPublisher triggerEvents;

    JobStateStateWriter(WorkspaceJobRepository jobs, WorkspaceJobHistoryWriter historyWriter,
                        ObjectMapper objectMapper, TriggerEventPublisher triggerEvents) {
        this.jobs = jobs;
        this.historyWriter = historyWriter;
        this.objectMapper = objectMapper;
        this.triggerEvents = triggerEvents;
    }

    WorkspaceJob createJob(WorkspaceJob row, Map<String, Object> initialState) {
        Map<String, Object> payload = initialPayload(initialState, row);
        row.setState(writeJson(payload));
        syncColumns(row, payload);
        jobs.saveAndFlush(row);
        appendHistory(row, null, row.getStatus(), WorkspaceJobHistory.EVENT_START);
        logger.info("[LIFECYCLE] service=cp event=workspace_job_row_created jobId={} status={}",
                row.getId(), row.getStatus());
        return row;
    }
    void createFromProvenance(JobStateService.ToolJobProvenance provenance, Map<String, Object> incoming) {
        String workspaceId = str(incoming.get("workspaceId"));
        if (workspaceId == null || workspaceId.isBlank()) {
            workspaceId = provenance.workspaceId();
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_workspace_missing toolCallId={}",
                    provenance.toolCallId());
            return;
        }
        String userId = provenance.userId();
        if (userId == null || userId.isBlank()) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_owner_missing toolCallId={}",
                    provenance.toolCallId());
            return;
        }
        String source = str(incoming.get("source"));
        if (source == null || source.isBlank()) {
            source = "mcp";
        }
        WorkspaceJob row = new WorkspaceJob();
        row.setId(UUID.randomUUID());
        row.setWorkspaceId(firstUuid(workspaceId, null));
        row.setUserId(firstUuid(userId, null));
        String sessionPreferred = provenance.sessionId() != null && !provenance.sessionId().isBlank()
                ? provenance.sessionId() : str(incoming.get("sessionId"));
        row.setSessionId(firstUuid(sessionPreferred, null));
        String runPreferred = provenance.runId() != null && !provenance.runId().isBlank()
                ? provenance.runId() : str(incoming.get("runId"));
        row.setRunId(firstUuid(runPreferred, null));
        row.setToolCallId(firstUuid(provenance.toolCallId(), null));
        row.setSource(normalizeSource(source));
        row.setScope(normalizeScope(incoming.get("scope")));
        Map<String, Object> payload = initialPayload(incoming, row);
        row.setState(writeJson(payload));
        syncColumns(row, payload);
        jobs.saveAndFlush(row);
        appendHistory(row, null, row.getStatus(), WorkspaceJobHistory.EVENT_START);
        logger.info("[LIFECYCLE] service=cp event=job_state_created jobId={} toolCallId={} runId={} status={}",
                payload.get("jobId"), row.getToolCallId(), row.getRunId(), row.getStatus());
    }
    void applyIncoming(WorkspaceJob row, Map<String, Object> incoming) {
        Map<String, Object> current = readJson(row.getState());
        current.putIfAbsent("scope", JobStateService.SCOPE_SESSION);
        Map<String, Object> merged = mergeForward(current, incoming);
        if (merged == null) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_stale_write_dropped jobId={} current={} incoming={}",
                    row.getId(), current.get("status"), incoming.get("status"));
            return;
        }
        sealTerminal(merged);
        String before = row.getStatus();
        row.setState(writeJson(merged));
        syncColumns(row, merged);
        jobs.saveAndFlush(row);
        String after = row.getStatus();
        boolean terminalTransition = before != null
                && !JobStateService.isTerminal(before)
                && JobStateService.isTerminal(after)
                && !Objects.equals(before, after);
        if (!Objects.equals(before, after)) {
            appendHistory(row, before, after, historyEvent(after));
        }
        if (terminalTransition) {
            publishJobTerminal(row, merged, after);
        }
        logger.info("[LIFECYCLE] service=cp event=job_state_updated jobId={} runtimeJobId={} status={}",
                row.getId(), row.getRuntimeJobId(), after);
    }
    void publishJobTerminal(WorkspaceJob row, Map<String, Object> state, String status) {
        Instant endedAt = row.getEndedAt();
        if (endedAt == null) {
            endedAt = instantOrNull(str(state.get("endedAt")));
        }
        if (endedAt == null) {
            endedAt = Instant.now();
        }
        String jobId = row.getId().toString();
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("jobId", jobId);
        payload.put("status", status);
        payload.put("scope", row.getScope());
        putIfPresent(payload, "sessionId", row.getSessionId() == null
                ? str(state.get("sessionId")) : row.getSessionId().toString());
        putIfPresent(payload, "runId", row.getRunId() == null
                ? str(state.get("runId")) : row.getRunId().toString());
        payload.put("endedAt", endedAt.toString());
        if (state.get("exitCode") instanceof Number exitCode) {
            payload.put("exitCode", exitCode.intValue());
        }
        putIfPresent(payload, "cancelReason", row.getCancelReason());
        putIfPresent(payload, "errorCode", row.getErrorCode());
        TriggerRecords.Origin origin = TriggerRecords.Origin.fromJson(row.getTriggerContext());
        triggerEvents.publish(new TriggerRecords.EventDraft(
                "job.terminal:" + jobId,
                TriggerTypes.EventType.JOB_TERMINAL,
                row.getWorkspaceId(),
                TriggerTypes.SourceKind.WORKSPACE_JOB,
                jobId,
                TriggerTypes.ActorKind.SYSTEM,
                "system",
                "workspace_job",
                jobId,
                null,
                TriggerTypes.Visibility.WORKSPACE,
                endedAt,
                payload,
                null,
                origin.causationEventId(),
                origin.rootEventId(),
                origin.automationDepth()));
    }
    void appendHistory(WorkspaceJob row, String fromStatus, String toStatus, String eventType) {
        if (eventType == null || toStatus == null) {
            return;
        }
        historyWriter.append(row.getId(), eventType, fromStatus, toStatus,
                row.getCancelReason(), row.getErrorCode(), null);
    }
    Map<String, Object> mergeForward(Map<String, Object> current, Map<String, Object> incoming) {
        String currentStatus = str(current.get("status"));
        String nextStatus = incoming.containsKey("status") ? str(incoming.get("status")) : null;
        if (nextStatus != null) {
            if (JobStateService.isTerminal(currentStatus) && !currentStatus.equals(nextStatus)) {
                return null;
            }
            if (!JobStateService.isTerminal(currentStatus) && !JobStateService.isTerminal(nextStatus)
                    && !JobStateService.STATUS_RUNNING.equals(nextStatus)) {
                return null;
            }
        }
        Map<String, Object> merged = new LinkedHashMap<>(current);
        for (String key : MERGE_KEYS) {
            Object value = incoming.get(key);
            if (value != null) {
                merged.put(key, value);
            }
        }
        return merged;
    }
    void sealTerminal(Map<String, Object> payload) {
        if (JobStateService.isTerminal(str(payload.get("status"))) && payload.get("endedAt") == null) {
            payload.put("endedAt", Instant.now().toString());
        }
    }
    static void putIfPresent(ObjectNode target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
    Map<String, Object> initialPayload(Map<String, Object> incoming, WorkspaceJob row) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", incoming.get("jobId"));
        payload.put("workspaceId", row.getWorkspaceId().toString());
        payload.put("scope", normalizeScope(incoming.get("scope") != null
                ? incoming.get("scope") : row.getScope()));
        payload.put("status", incoming.getOrDefault("status", JobStateService.STATUS_RUNNING));
        payload.put("startedAt", incoming.get("startedAt"));
        payload.put("exitCode", incoming.get("exitCode"));
        payload.put("timeoutSecs", incoming.get("timeoutSecs"));
        payload.put("cancelReason", incoming.get("cancelReason"));
        payload.put("endedAt", incoming.get("endedAt"));
        payload.put("backendKind", incoming.get("backendKind"));
        payload.put("executionMode", incoming.get("executionMode"));
        payload.put("source", incoming.getOrDefault("source", row.getSource()));
        payload.put("actorType", incoming.get("actorType"));
        payload.put("createdAt", incoming.getOrDefault("createdAt", Instant.now().toString()));
        payload.put("cleanupStatus", incoming.getOrDefault("cleanupStatus", "not_started"));
        payload.put("errorCode", incoming.get("errorCode"));
        payload.put("runtimeBootId", incoming.get("runtimeBootId"));
        payload.put("sessionId", row.getSessionId() == null ? str(incoming.get("sessionId"))
                : row.getSessionId().toString());
        payload.put("runId", row.getRunId() == null ? str(incoming.get("runId"))
                : row.getRunId().toString());
        sealTerminal(payload);
        return payload;
    }
    static void syncColumns(WorkspaceJob row, Map<String, Object> state) {
        String status = str(state.get("status"));
        if (status != null) {
            row.setStatus(status);
        }
        row.setScope(normalizeScope(state.get("scope")));
        row.setCancelReason(str(state.get("cancelReason")));
        row.setErrorCode(str(state.get("errorCode")));
        row.setRuntimeJobId(str(state.get("jobId")));
        row.setStartedAt(instantOrNull(str(state.get("startedAt"))));
        row.setEndedAt(instantOrNull(str(state.get("endedAt"))));
    }
    static String historyEvent(String status) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case JobStateService.STATUS_RUNNING -> WorkspaceJobHistory.EVENT_RUNNING;
            case "succeeded", "timeout" -> WorkspaceJobHistory.EVENT_SETTLE;
            case "cancelled" -> WorkspaceJobHistory.EVENT_CANCEL;
            case "orphaned" -> WorkspaceJobHistory.EVENT_ORPHANED;
            case JobStateService.STATUS_INTERRUPTED -> WorkspaceJobHistory.EVENT_INTERRUPTED;
            default -> null;
        };
    }
    static String normalizeSource(String source) {
        if (source == null || source.isBlank()) {
            return "system";
        }
        String normalized = source.trim().toLowerCase(Locale.ROOT);
        return SOURCES.contains(normalized) ? normalized : "system";
    }
    Map<String, Object> readJson(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(json, new tools.jackson.core.type.TypeReference<>() { });
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_payload_unparseable error={}", e.getMessage());
            return new LinkedHashMap<>();
        }
    }
    String writeJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("workspace_jobs state serialization failed", e);
        }
    }
    static String normalizeScope(Object value) {
        String scope = value == null ? JobStateService.SCOPE_SESSION : String.valueOf(value);
        return SCOPES.contains(scope) ? scope : JobStateService.SCOPE_SESSION;
    }
    static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
    static UUID firstUuid(String preferred, String fallback) {
        UUID value = parseUuid(preferred);
        return value != null ? value : parseUuid(fallback);
    }
    static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    static Instant instantOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            return null;
        }
    }
}