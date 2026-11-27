package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;

import java.util.UUID;

/**
 * task-1232 split cut 4a: the stateless spawn helpers the two coordinators share.
 *
 * <p>Split out because one coordinator holding the whole cluster landed at 748 lines, over the 500
 * line threshold this card exists to enforce. Bodies are verbatim from the pre-split
 * ChatSubmissionService; the only changes are visibility (private -> package-private) and threading
 * ObjectMapper / Logger through the methods that used instance fields.</p>
 */
final class SpawnAgents {

    static final int MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH = PreviewLimits.ARGUMENTS_PREVIEW_CHARS;

    private SpawnAgents() {
    }

    static boolean spawnArgumentKeys(JsonNode args) {
        var fields = args.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!"prompt".equals(key) && !"agentPrincipalId".equals(key)) {
                return false;
            }
        }
        return true;
    }

    /** Normalizes the optional explicit target; a malformed value is rejected, never dropped. */
    static String spawnTargetPrincipalId(JsonNode target) {
        if (target == null) {
            return null;
        }
        if (!target.isTextual() || target.textValue().isBlank()) {
            throw invalidSpawnArguments();
        }
        try {
            return UUID.fromString(target.textValue().trim()).toString();
        } catch (IllegalArgumentException invalid) {
            throw invalidSpawnArguments();
        }
    }

    static String childAgentPrincipalIdFor(SpawnArguments arguments, ChatRun parentRun) {
        return arguments.targetAgentPrincipalId() != null
                ? arguments.targetAgentPrincipalId()
                : uuidStr(parentRun.getAgentPrincipalId());
    }

    static SpawnArguments deriveSpawnArguments(String argumentsPreview, ObjectMapper objectMapper,
                                                Logger logger) {
        if (argumentsPreview == null || argumentsPreview.isBlank()
                || argumentsPreview.length() >= MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH) {
            throw invalidSpawnArguments();
        }
        try {
            JsonNode args = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(argumentsPreview);
            if (args == null || !args.isObject()) {
                throw invalidSpawnArguments();
            }
            JsonNode prompt = args.get("prompt");
            JsonNode target = args.get("agentPrincipalId");
            boolean envelope = false;
            if (prompt == null && args.has("params")) {
                // BL-220 read-side tolerance: 旧行可能是整条 JSON-RPC 信封 —— CP MCP 代理侧
                // （McpProxyController 的 gate 写入）曾把 raw body 写进 preview，与 Agent 事件侧
                // 的纯参数双形状并存，导致本方法只认纯参数、预算闸永远到不了（0649 真栈实证）。
                // 写侧已统一为纯参数；这里再容忍一层，防第三方路径再写信封。信封必须真是
                // tools/call 且 params.arguments 是对象，method 不符即拒绝。
                JsonNode params = args.get("params");
                if (params != null && params.isObject()
                        && "tools/call".equals(args.path("method").asText(""))) {
                    JsonNode envelopeArguments = params.get("arguments");
                    if (envelopeArguments != null && envelopeArguments.isObject()) {
                        prompt = envelopeArguments.get("prompt");
                        target = envelopeArguments.get("agentPrincipalId");
                        envelope = prompt != null;
                    }
                }
            }
            // 纯参数形态只接受 prompt 与可选的 agentPrincipalId（显式目标）。
            if (prompt == null || !prompt.isTextual() || prompt.textValue().isBlank()
                    || (!envelope && !spawnArgumentKeys(args))) {
                throw invalidSpawnArguments();
            }
            return new SpawnArguments(prompt.textValue(), spawnTargetPrincipalId(target));
        } catch (JsonProcessingException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_arguments_rejected failureType={}",
                    e.getClass().getSimpleName());
            throw invalidSpawnArguments();
        }
    }

    static String authorizationBody(SpawnArguments arguments, ObjectMapper objectMapper) {
        com.fasterxml.jackson.databind.node.ObjectNode body = objectMapper.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("method", "tools/call");
        body.put("id", 1);
        com.fasterxml.jackson.databind.node.ObjectNode params = body.putObject("params");
        params.put("name", ChatSubmissionService.SPAWN_TOOL_NAME);
        com.fasterxml.jackson.databind.node.ObjectNode spawnArguments = params.putObject("arguments");
        spawnArguments.put("prompt", arguments.prompt());
        if (arguments.targetAgentPrincipalId() != null) {
            spawnArguments.put("agentPrincipalId", arguments.targetAgentPrincipalId());
        }
        return body.toString();
    }

    static String authorizationBody(String content, ObjectMapper objectMapper) {
        return authorizationBody(new SpawnArguments(content, null), objectMapper);
    }

    /** The two durable spawn arguments: the prompt plus the optional explicit target principal. */
    record SpawnArguments(String prompt, String targetAgentPrincipalId) {}

    record LockedSpawnParent(Session session, ChatRun run) {}

    static String uuidStr(UUID value) {
        return value == null ? null : value.toString();
    }

    static void requireUuid(String value, String field) {
        try {
            UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }

    static CpApiException spawnProvenanceConflict(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_PROVENANCE_CONFLICT", detail);
    }

    static CpApiException idempotencyConflict() {
        return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                "Spawn event id was already used for a different request");
    }

    static CpApiException invalidSpawnArguments() {
        return new CpApiException(HttpStatus.BAD_REQUEST, ToolRefusalCodes.SPAWN_ARGUMENTS_INVALID,
                "Durable spawn arguments must be a complete prompt-only object below the preview limit");
    }

    static CpApiException agentSpawnForbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
    }
}
