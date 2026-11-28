package com.cc01cc.p.xihe.cp.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunDiagnostics {
    private final ChatController c;

    ChatRunDiagnostics(ChatController c) {
        this.c = c;
    }

    static String metricOutcome(String status) {
        return "succeeded".equals(status)
                ? com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics.OUTCOME_SUCCEEDED
                : com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics.OUTCOME_FAILED;
    }

    String safeErrorCode(String code) {
        if (code == null) {
            return "AGENT_UNAVAILABLE";
        }
        return switch (code) {
            case "LLM_NOT_CONFIGURED", "LLM_CREDENTIALS_INVALID", "LLM_PROVIDER_UNREACHABLE",
                    "LLM_MODEL_UNAVAILABLE", "LLM_REQUEST_REJECTED", "LLM_TOOL_ROUTE_UNSUPPORTED",
                    "AGENT_UNAVAILABLE", "AGENT_TIMEOUT",
                    "AGENT_CIRCUIT_OPEN", "AGENT_STREAM_FAILED", "SSE_SUBSCRIPTION_REQUIRED", "CHAT_IN_PROGRESS",
                    "IDEMPOTENCY_KEY_CONFLICT", "APPROVAL_REJECTED", "APPROVAL_EXPIRED",
                    "APPROVAL_EXECUTOR_UNSUPPORTED", "APPROVAL_DECISION_CONFLICT", "AGENT_EVENT_ID_MISMATCH",
                    "CONTEXT_OVERFLOW", "RUN_BUDGET_EXHAUSTED", "RUN_NO_PROGRESS",
                    // task-30 / D-1890③: 200 + finish_reason=length with an empty body is a
                    // terminal, informational outcome (never a compaction retry); it still has
                    // to survive to the run terminal instead of collapsing to AGENT_UNAVAILABLE.
                    "LLM_OUTPUT_TRUNCATED", "LLM_TOOL_ARGUMENTS_TRUNCATED" -> code;
            // PLAN-0416 V12/V6: these are Agent-side fail-closed rejections raised
            // BEFORE any provider dispatch. Their whole point is a stable,
            // actionable code on the wire; collapsing them to AGENT_UNAVAILABLE
            // hides the real cause from the run terminal and the UI.
            case "RAG_PROFILE_UNAVAILABLE", "RAG_LEASE_INVALID", "RAG_LEASE_UNAVAILABLE",
                    "RAG_LEASE_MISMATCH", "RAG_QUERY_FAILED", "BASELINE_UNAUTHORIZED" -> code;
            default -> "AGENT_UNAVAILABLE";
        };
    }

    boolean isRetryableError(String code) {
        return switch (code) {
            case "SSE_SUBSCRIPTION_REQUIRED", "CHAT_IN_PROGRESS", "IDEMPOTENCY_KEY_CONFLICT",
                    "APPROVAL_REJECTED", "APPROVAL_EXPIRED", "APPROVAL_EXECUTOR_UNSUPPORTED",
                    "APPROVAL_DECISION_CONFLICT", "AGENT_EVENT_ID_MISMATCH",
                    // PLAN-0416 V12/V6: the Agent marks these retryable=false; a
                    // client must not be invited to retry a fail-closed baseline.
                    "RAG_PROFILE_UNAVAILABLE", "RAG_LEASE_INVALID", "RAG_LEASE_MISMATCH",
                    "RAG_QUERY_FAILED", "BASELINE_UNAUTHORIZED" -> false;
            default -> true;
        };
    }

    ResponseEntity<Map<String, Object>> llmNotReadyResponse(
            String requestId, String runId, String readiness, String userId, String workspaceId) {
        String code = switch (readiness) {
            case "missing_credentials" -> "LLM_NOT_CONFIGURED";
            case "invalid_credentials" -> "LLM_CREDENTIALS_INVALID";
            case "unreachable" -> "LLM_PROVIDER_UNREACHABLE";
            case "model_unavailable" -> "LLM_MODEL_UNAVAILABLE";
            default -> "AGENT_UNAVAILABLE";
        };
        String detail = "unknown".equals(readiness)
                ? "Agent LLM readiness is unknown"
                : "Agent LLM is not ready: " + readiness;
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("type", "https://xihe.dev/problems/llm-not-ready");
        body.put("title", "LLM is not ready");
        body.put("status", 503);
        body.put("code", code);
        if ("LLM_NOT_CONFIGURED".equals(code)) {
            // BL-350 (B): say WHICH layer is missing. The Agent gate is instance-layer-only, so this
            // classification needs CP's view of both layers; the wire code stays LLM_NOT_CONFIGURED.
            LlmReadinessReason.Diagnosis diagnosis = llmConfigurationDiagnosis(userId, workspaceId);
            body.put("detail", diagnosis.detail());
            body.put("reason", diagnosis.reason());
        } else {
            body.put("detail", detail);
        }
        body.put("retryable", true);
        body.put("requestId", requestId);
        body.put("runId", runId);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "5")
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .header("X-Request-Id", requestId)
                .body(body);
    }

    LlmReadinessReason.Diagnosis llmConfigurationDiagnosis(String userId, String workspaceId) {
        boolean instanceProfiled = false;
        boolean userProfiled = false;
        try {
            Map<String, String> instanceEntries = c.configService
                    .effective("model-config", null, null).entries();
            instanceProfiled = instanceEntries != null
                    && !instanceEntries.getOrDefault("provider", "").isBlank();
            UUID actor = parseUuidOrNull(userId);
            UUID workspace = parseUuidOrNull(workspaceId);
            if (actor != null) {
                Map<String, String> userEntries = c.configService
                        .effective("model-config", actor, workspace).entries();
                userProfiled = userEntries != null
                        && !userEntries.getOrDefault("provider", "").isBlank();
            }
        } catch (RuntimeException e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=run_llm_diagnosis_unavailable failureType={}",
                    e.getClass().getSimpleName());
        }
        return LlmReadinessReason.diagnose(instanceProfiled, userProfiled);
    }

    static UUID parseUuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=config_override_context_invalid value={}", value);
            return null;
        }
    }

    String currentRequestId() {
        return nonBlankOrGenerated(MDC.get("requestId"));
    }

    String nonBlankOrGenerated(String value) {
        return value == null || value.isBlank() ? UUID.randomUUID().toString() : value;
    }

    static int intValue(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    static String requiredString(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new IllegalArgumentException("Missing transport telemetry field " + key);
        }
        return string;
    }

    static long requiredLong(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Missing transport telemetry field " + key);
        }
        return number.longValue();
    }

    static Long nullableLong(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Number number ? number.longValue() : null;
    }

    Map<?, ?> asMap(Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    String stringValue(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String string && !string.isBlank() ? string : null;
    }

    String budgetDimension(Map<?, ?> payload) {
        if (!"RUN_BUDGET_EXHAUSTED".equals(stringValue(payload, "code"))) {
            return null;
        }
        return stringValue(payload, "dimension");
    }

    String budgetDimensionPreserving(Map<?, ?> payload, String current) {
        String captured = budgetDimension(payload);
        return captured == null ? current : captured;
    }

    static Instant optionalInstant(Object raw) {
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Instant.parse(text.trim());
            } catch (RuntimeException malformed) {
                return null;
            }
        }
        return null;
    }

    static UUID optionalUuid(Object raw) {
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return UUID.fromString(text.trim());
            } catch (RuntimeException malformed) {
                return null;
            }
        }
        return null;
    }

    Object parsePayload(String eventName, String payload) {
        try {
            return c.objectMapper.readValue(payload, Object.class);
        } catch (Exception e) {
            ChatController.logger.debug("Failed to parse SSE payload as JSON, falling back to raw text: {}", e.getMessage());
            return Map.of("content", payload, "type", eventName);
        }
    }

    JsonNode contextTruncationOf(Map<?, ?> donePayload, JsonNode fallback) {
        Object raw = donePayload.get("agentContextTruncation");
        return raw instanceof Map<?, ?> ? c.objectMapper.valueToTree(raw) : fallback;
    }

    Object stampRunIdIfAbsent(Object payload, String runId) {
        if (runId == null || payload == null) {
            return payload;
        }
        if (payload instanceof Map<?, ?> map) {
            java.util.LinkedHashMap<Object, Object> copy = new java.util.LinkedHashMap<>(map);
            copy.putIfAbsent("runId", runId);
            return copy;
        }
        return payload;
    }

    static void putParentRunId(Map<String, Object> agentRequest, String parentRunId) {
        if (parentRunId != null && !parentRunId.isBlank()) {
            agentRequest.put("parentRunId", parentRunId);
        }
    }

    boolean shouldRefreshRootAgentsMd(
            com.cc01cc.p.xihe.cp.service.ContextTemplateSourceService.RunContext run) {
        com.fasterxml.jackson.databind.JsonNode snapshot = run.contextTemplateSnapshot();
        com.fasterxml.jackson.databind.JsonNode components = snapshot == null
                ? null : snapshot.path("template").path("components");
        // Pre-template/legacy ChatRuns retain the existing per-run refresh.
        if (components == null || !components.isArray()) {
            return true;
        }
        boolean hasRootComponent = false;
        boolean hasPerSession = false;
        for (com.fasterxml.jackson.databind.JsonNode component : components) {
            if (!component.path("enabled").asBoolean(false)
                    || !"root_agents_md".equals(component.path("type").asText())) {
                continue;
            }
            hasRootComponent = true;
            String policy = component.path("config").path("refreshPolicy").asText("");
            if ("per_chat_run".equals(policy)) {
                return true;
            }
            if ("per_session".equals(policy)) {
                hasPerSession = true;
            } else {
                // Unknown persisted value fails safe toward the established
                // fresh-per-run source rather than pinning stale rules.
                return true;
            }
        }
        if (!hasRootComponent) {
            return false;
        }
        return hasPerSession && !c.contextSourceRefreshService.hasSuccessfulSessionL1Snapshot(run.sessionId());
    }
}
