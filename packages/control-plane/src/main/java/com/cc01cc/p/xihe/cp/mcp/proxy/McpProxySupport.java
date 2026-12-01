package com.cc01cc.p.xihe.cp.mcp.proxy;

import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.ForwardWait;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.JobTimeoutConfig;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;

/**
 * task-1264（刀 3a）：Problem Details 响应、转发等待与 job 时限解析、调用 id 归一、
 * 参数预览与依赖失败词汇。
 *
 * <p>这些方法被 discover / invoke / dispatch / transport 各段共同调用，因此单独成类，
 * 避免每段各抄一份。Controller 侧只留同名薄委托，反射钉子（getDeclaredMethod / invokeMethod）
 * 仍落 {@code McpProxyController} 上。</p>
 *
 * <p>logger 用 {@code McpProxyController.class} 取名：{@code JobTimeoutClampTest} 把 logback
 * appender 挂在那个 logger 上取 job_timeout_clamp 事件。</p>
 */
public class McpProxySupport {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);

    /** PLAN-0557 / PLAN-0654：依赖失败词汇（未知值透传，见 reasonFromRuntimeCode）。 */
    private static final Set<String> DEPENDENCY_REASONS = Set.of(
            "unreachable", "timeout", "auth_failed", "upstream_error",
            "protocol_not_acceptable", "not_found", "dns_failed", "connect_refused",
            "tls_failed", "invalid_response", "transport_failed");

    private static final String JOB_POLICY_DOMAIN = "job-policy";
    private static final String JOB_DEFAULT_TIMEOUT_KEY = "defaultTimeoutSecs";
    private static final String JOB_MAX_TIMEOUT_KEY = "maxTimeoutSecs";
    private static final long JOB_CODE_DEFAULT_TIMEOUT_SECS = 3600L;
    private static final long JOB_CODE_MAX_TIMEOUT_SECS = 0L;

    private final ObjectMapper objectMapper;
    private final ConfigService configService;
    private final ToolTimeoutPolicy toolTimeoutPolicy;
    private final Environment environment;

    public McpProxySupport(ObjectMapper objectMapper, ConfigService configService,
            ToolTimeoutPolicy toolTimeoutPolicy, Environment environment) {
        this.objectMapper = objectMapper;
        this.configService = configService;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
        this.environment = environment;
    }

    public DependencyFailure dependencyFailureFromResponse(ResponseEntity<String> response) {
        if (response.getStatusCode() == HttpStatus.SERVICE_UNAVAILABLE && response.getBody() != null) {
            try {
                JsonNode body = objectMapper.readTree(response.getBody());
                String reason = body.path("reason").asText("");
                if ("RUNTIME_UNAVAILABLE".equals(body.path("code").asText())
                        && DEPENDENCY_REASONS.contains(reason)) {
                    return dependencyFailure("runtime", reason, body.path("retryable").asBoolean(true));
                }
            } catch (JsonProcessingException e) {
                logger.debug("Unable to inspect dependency problem body: {}", e.getMessage());
            }
        }
        return classifyUpstreamStatus("runtime", response.getStatusCode().value());
    }

    public static DependencyFailure classifyUpstreamStatus(String dependency, int status) {
        if (status == 401 || status == 403) {
            return dependencyFailure(dependency, "auth_failed", false, status);
        }
        if (status == 408 || status == 504) {
            return dependencyFailure(dependency, "timeout", true, status);
        }
        return dependencyFailure(dependency, "upstream_error", status >= 500, status);
    }

    public static DependencyFailure classifyTransportFailure(String dependency, Exception error) {
        boolean timeout = error instanceof HttpTimeoutException;
        return dependencyFailure(dependency, timeout ? "timeout" : "unreachable", true);
    }

    public static DependencyFailure dependencyFailure(String dependency, String reason, boolean retryable) {
        return dependencyFailure(dependency, reason, retryable, null);
    }

    public static DependencyFailure dependencyFailure(
            String dependency, String reason, boolean retryable, Integer upstreamStatus) {
        boolean runtime = "runtime".equals(dependency);
        return new DependencyFailure(
                HttpStatus.SERVICE_UNAVAILABLE,
                runtime ? "RUNTIME_UNAVAILABLE" : "AGENT_UNAVAILABLE",
                dependency,
                reason,
                retryable,
                null,
                upstreamStatus);
    }

    public static String reasonFromRuntimeCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim();
        if (normalized.regionMatches(true, 0, "REMOTE_MCP_", 0, "REMOTE_MCP_".length())) {
            normalized = normalized.substring("REMOTE_MCP_".length());
        }
        return normalized.toLowerCase(java.util.Locale.ROOT);
    }

    public String runtimeProblemCode(String body) {
        try {
            JsonNode node = objectMapper.readTree(body);
            String code = node.path("code").asText(null);
            return code == null || code.isBlank() ? null : code;
        } catch (Exception e) {
            return null;
        }
    }

    public Integer runtimeProblemUpstreamStatus(String body, int fallbackStatus) {
        try {
            JsonNode node = objectMapper.readTree(body);
            if (node.has("upstreamStatus") && node.get("upstreamStatus").isNumber()) {
                return node.get("upstreamStatus").asInt();
            }
        } catch (Exception e) {
            // unparseable body: keep the status-based fallback
        }
        return fallbackStatus;
    }

    public static boolean retryableForReason(String reason, Integer upstreamStatus) {
        return switch (reason) {
            case "timeout", "unreachable", "dns_failed", "connect_refused", "tls_failed",
                    "transport_failed" -> true;
            case "upstream_error" -> upstreamStatus == null || upstreamStatus >= 500;
            default -> false;
        };
    }

    public static String idOrDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    public boolean forwardEnvExplicit() {
        return environment != null
                && environment.containsProperty("xihe.mcp.forward-timeout-s");
    }

    public ForwardWait forwardWaitFor(ToolTimeoutPolicy.ToolWaits waits, Long perCallSeconds,
            long forwardTimeoutS) {
        boolean perCall = perCallSeconds != null && perCallSeconds > 0;
        boolean envExplicit = forwardEnvExplicit() && forwardTimeoutS > 0;
        if (perCall) {
            return new ForwardWait(waits.cpSeconds(), "cp", waits.origin(),
                    envExplicit ? forwardTimeoutS : null, null, null, null);
        }
        if (envExplicit) {
            return new ForwardWait(forwardTimeoutS, "env", waits.origin(), waits.cpSeconds(),
                    null, null, null);
        }
        return new ForwardWait(waits.cpSeconds(), "cp", waits.origin(), null, null, null, null);
    }

    public Long resolveConfigOutputLimit(String wsId, String userId) {
        try {
            String raw = configService.resolve(
                    ToolTimeoutPolicy.SYSTEM_TOOL_DOMAIN,
                    ToolTimeoutPolicy.OUTPUT_LIMIT_KEY,
                    uuidOrNull(userId),
                    uuidOrNull(wsId));
            return toolTimeoutPolicy.parsePositiveLong(raw);
        } catch (Exception e) {
            logger.warn("tool output limit config unavailable: {}", e.getMessage());
            return null;
        }
    }

    public JobTimeoutConfig resolveJobTimeoutConfig(String wsId, String userId) {
        UUID user = uuidOrNull(userId);
        UUID ws = uuidOrNull(wsId);
        String defaultRaw;
        String maxRaw;
        try {
            defaultRaw = configService.resolve(JOB_POLICY_DOMAIN, JOB_DEFAULT_TIMEOUT_KEY, user, ws);
            maxRaw = configService.resolve(JOB_POLICY_DOMAIN, JOB_MAX_TIMEOUT_KEY, user, ws);
        } catch (Exception e) {
            logger.warn("job timeout config unavailable, falling back to code defaults: {}",
                    e.getMessage());
            return new JobTimeoutConfig(JOB_CODE_DEFAULT_TIMEOUT_SECS,
                    JOB_CODE_MAX_TIMEOUT_SECS, "default", "default");
        }
        long defaultSecs = parseJobTimeoutSeconds(
                defaultRaw, JOB_CODE_DEFAULT_TIMEOUT_SECS, JOB_DEFAULT_TIMEOUT_KEY);
        long maxSecs = parseJobTimeoutSeconds(
                maxRaw, JOB_CODE_MAX_TIMEOUT_SECS, JOB_MAX_TIMEOUT_KEY);
        return new JobTimeoutConfig(defaultSecs, maxSecs,
                jobTimeoutOrigin(JOB_DEFAULT_TIMEOUT_KEY, user, ws),
                jobTimeoutOrigin(JOB_MAX_TIMEOUT_KEY, user, ws));
    }

    public long parseJobTimeoutSeconds(String raw, long fallback, String key) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value < 0) {
                logger.warn("job timeout config {}={} is negative; falling back to {}",
                        key, value, fallback);
                return fallback;
            }
            return value;
        } catch (NumberFormatException e) {
            logger.warn("job timeout config {}={} is not a number; falling back to {}",
                    key, raw, fallback);
            return fallback;
        }
    }

    public String jobTimeoutOrigin(String key, UUID userId, UUID ws) {
        try {
            if (configService.envOverriddenKeys(JOB_POLICY_DOMAIN).contains(key)) {
                return "env";
            }
            if (ws != null
                    && configService.layerEntries("workspace", JOB_POLICY_DOMAIN, null, ws)
                            .containsKey(key)) {
                return "workspace";
            }
            if (userId != null
                    && configService.layerEntries("user", JOB_POLICY_DOMAIN, userId, null)
                            .containsKey(key)) {
                return "user";
            }
            if (configService.layerEntries("instance", JOB_POLICY_DOMAIN, null, null)
                    .containsKey(key)) {
                return "instance";
            }
        } catch (Exception e) {
            logger.warn("job timeout origin unavailable for {}: {}", key, e.getMessage());
        }
        return "default";
    }

    public static long computeJobTimeoutValue(Long paramSecs, long defaultSecs, long maxSecs) {
        if (paramSecs == null || paramSecs < 0) {
            return maxSecs > 0 ? Math.min(defaultSecs, maxSecs) : defaultSecs;
        }
        if (paramSecs == 0L) {
            return maxSecs;
        }
        return maxSecs > 0 ? Math.min(paramSecs, maxSecs) : paramSecs;
    }

    public Long extractJobTimeoutParam(String body) {
        try {
            JsonNode args = objectMapper.readTree(body).path("params").path("arguments");
            if (!args.isObject()) {
                return null;
            }
            JsonNode node = args.path("timeout");
            if (node.isNumber()) {
                return node.asLong();
            }
            if (node.isTextual()) {
                try {
                    return Long.parseLong(node.asText().trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract job timeout param: {}", e.getMessage());
            return null;
        }
    }

    public String writeJobTimeoutArgument(String payload, long value) {
        try {
            JsonNode parsed = objectMapper.readTree(payload);
            JsonNode paramsNode = parsed.get("params");
            if (!(paramsNode instanceof ObjectNode params)) {
                return payload;
            }
            JsonNode argsNode = params.get("arguments");
            ObjectNode args;
            if (argsNode instanceof ObjectNode existing) {
                args = existing;
            } else if (argsNode == null || argsNode.isNull() || argsNode.isMissingNode()) {
                args = objectMapper.createObjectNode();
                params.set("arguments", args);
            } else {
                logger.warn("tools/call arguments is not an object; skipping job timeout override");
                return payload;
            }
            args.put("timeout", value);
            return parsed.toString();
        } catch (Exception e) {
            logger.warn("Job timeout override failed, forwarding unchanged: {}", e.getMessage());
            return payload;
        }
    }

    public static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public String safePreview(String body) {
        String preview = CredentialTokenFormat.redact(body == null ? "" : body);
        return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? preview
                : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }

    public static String toolArgumentsPreview(String body, ObjectMapper mapper) {
        JsonNode arguments = readToolArguments(body, mapper);
        if (arguments != null && arguments.isObject()) {
            String preview = CredentialTokenFormat.redact(arguments.toString());
            return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                    ? preview
                    : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
        }
        String preview = CredentialTokenFormat.redact(body == null ? "" : body);
        return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? preview
                : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }

    public static JsonNode readToolArguments(String body, ObjectMapper mapper) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(body);
            JsonNode params = node == null ? null : node.get("params");
            return params == null || !params.isObject() ? null : params.get("arguments");
        } catch (Exception e) {
            return null;
        }
    }

    public String canonicalToolCallId(String raw, String body) {
        if (raw == null || raw.isBlank()) {
            return UUID.nameUUIDFromBytes(body.getBytes(StandardCharsets.UTF_8)).toString();
        }
        try {
            return UUID.fromString(raw).toString();
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
        }
    }

    public String canonicalToolCallIdFromHeader(HttpHeaders headers) {
        String raw = headers.getFirst("X-Tool-Call-Id");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return canonicalToolCallId(raw.trim(), (String) null);
    }

    public String canonicalToolCallId(HttpHeaders headers, String body) {
        String fromHeader = canonicalToolCallIdFromHeader(headers);
        return fromHeader != null ? fromHeader
                : UUID.nameUUIDFromBytes(body.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public ResponseEntity<String> problem(HttpStatus status, String code, String detail) {
        return problem(status, code, detail, Map.of());
    }

    public ResponseEntity<String> dependencyProblem(DependencyFailure failure) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("dependency", failure.dependency());
        extra.put("reason", failure.reason());
        extra.put("retryable", failure.retryable());
        return problem(failure.status(), failure.code(), failure.detail(), extra);
    }

    public ResponseEntity<String> problem(
            HttpStatus status, String code, String detail, Map<String, Object> extra) {
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        ObjectNode problem = objectMapper.createObjectNode();
        problem.put("type", "https://xihe.dev/problems/" + code.toLowerCase(Locale.ROOT));
        problem.put("title", "Request failed");
        problem.put("status", status.value());
        problem.put("code", code);
        problem.put("detail", detail == null ? "Request failed" : detail);
        for (Map.Entry<String, Object> entry : extra.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Boolean bool) {
                problem.put(entry.getKey(), bool);
            } else if (value instanceof Integer number) {
                problem.put(entry.getKey(), number);
            } else {
                problem.put(entry.getKey(), String.valueOf(value));
            }
        }
        problem.put("requestId", requestId);
        String body;
        try {
            body = objectMapper.writeValueAsString(problem);
        } catch (JsonProcessingException e) {
            logger.error("MCP Problem Details serialization failed code={} requestId={}", code, requestId, e);
            throw new IllegalStateException("Failed to serialize MCP Problem Details", e);
        }
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .header(RequestIdFilter.HEADER, requestId)
                .body(body);
    }
}
