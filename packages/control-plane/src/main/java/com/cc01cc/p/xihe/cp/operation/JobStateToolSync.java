package com.cc01cc.p.xihe.cp.operation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Tool-result ingestion that folds runtime job output into workspace job rows. */
final class JobStateToolSync {
    private static final Logger logger = LoggerFactory.getLogger(JobStateService.class);
    private static final String TOOL_START = "start_background_process";
    private static final String TOOL_GET = "get_background_process";
    private static final String TOOL_CANCEL = "cancel_background_process";
    private final JobStateService owner;
    private final ObjectMapper objectMapper;

    JobStateToolSync(JobStateService owner, ObjectMapper objectMapper) {
        this.owner = owner;
        this.objectMapper = objectMapper;
    }


    void apply(JobStateService.ToolJobProvenance provenance, String toolName, String responseBody) {
        if (provenance == null || provenance.workspaceId() == null || toolName == null
                || responseBody == null || !JobStateService.isJobTool(toolName)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode result = root.path("result");
            if (!result.isObject() || result.path("isError").asBoolean(false)) {
                return;
            }
            JsonNode content = result.path("content");
            if (!content.isArray() || content.isEmpty()) {
                return;
            }
            JsonNode textNode = content.get(0).path("text");
            if (textNode.isMissingNode() || textNode.isNull()) {
                return;
            }
            String text = textNode.asText();
            switch (toolName) {
                case TOOL_START -> onStartResult(provenance, text);
                case TOOL_GET -> onGetResult(provenance, text);
                case TOOL_CANCEL -> onCancelResult(provenance, text);
                default -> { }
            }
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_sync_failed toolCallId={} tool={} error={}",
                    provenance.toolCallId(), toolName, e.getMessage());
        }
    }
    void syncJobInfoById(UUID workspaceJobId, String workspaceId, JsonNode job) {
        if (workspaceJobId == null || job == null || !job.isObject()) {
            return;
        }
        owner.upsertById(workspaceJobId, mapJobInfo(job, workspaceId));
    }

    void onStartResult(JobStateService.ToolJobProvenance provenance, String text) {
        String jobId = text == null ? "" : text.trim();
        if (jobId.length() >= 2 && jobId.startsWith("\"") && jobId.endsWith("\"")) {
            jobId = jobId.substring(1, jobId.length() - 1);
        }
        if (jobId.isBlank()) {
            return;
        }
        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("jobId", jobId);
        incoming.put("workspaceId", provenance.workspaceId());
        incoming.put("status", JobStateService.STATUS_RUNNING);
        incoming.put("scope", JobStateService.SCOPE_SESSION);
        putIfPresent(incoming, "sessionId", provenance.sessionId());
        putIfPresent(incoming, "runId", provenance.runId());
        putIfPresent(incoming, "toolCallId", provenance.toolCallId());
        owner.upsertWithProvenance(provenance, incoming);
    }
    void onGetResult(JobStateService.ToolJobProvenance provenance, String text) {
        try {
            JsonNode job = objectMapper.readTree(text);
            if (job.isObject()) {
                owner.upsertWithProvenance(provenance, mapJobInfo(job, provenance.workspaceId()));
            }
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=job_state_get_parse_failed toolCallId={} error={}",
                    provenance.toolCallId(), e.getMessage());
        }
    }
    void onCancelResult(JobStateService.ToolJobProvenance provenance, String text) {
        String status = text == null ? "" : text.trim().replace("\"", "");
        if (!"cancelled".equals(status)) {
            return;
        }
        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("workspaceId", provenance.workspaceId());
        incoming.put("status", "cancelled");
        incoming.put("cancelReason", "user_cancel");
        owner.upsertWithProvenance(provenance, incoming);
    }
    static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
    Map<String, Object> mapJobInfo(JsonNode job, String workspaceId) {
        Map<String, Object> incoming = new LinkedHashMap<>();
        String runtimeStatus = job.path("status").asText("");
        String status = mapRuntimeStatus(runtimeStatus);
        if (job.hasNonNull("jobId")) {
            incoming.put("jobId", job.get("jobId").asText());
        }
        if (job.hasNonNull("scope")) {
            incoming.put("scope", JobStateStateWriter.normalizeScope(job.get("scope").asText()));
        }
        incoming.put("workspaceId", workspaceId);
        if (status != null) {
            incoming.put("status", status);
        }
        if (job.hasNonNull("exitCode")) {
            incoming.put("exitCode", job.get("exitCode").asInt());
        }
        if (job.hasNonNull("createdAt")) {
            incoming.put("startedAt", job.get("createdAt").asText());
        }
        if (job.hasNonNull("timeoutSecs")) {
            incoming.put("timeoutSecs", job.get("timeoutSecs").asLong());
        }
        if (status != null && JobStateService.isTerminal(status)) {
            incoming.put("endedAt", Instant.now().toString());
        }
        return incoming;
    }
    String mapRuntimeStatus(String runtimeStatus) {
        return switch (runtimeStatus) {
            case "running" -> "running";
            case "succeeded" -> "succeeded";
            case "cancelled" -> "cancelled";
            case "timeout" -> "timeout";
            case "failed" -> "orphaned";
            default -> null;
        };
    }
}