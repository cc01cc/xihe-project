package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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

    /** task-1880: the closed context-mode vocabulary. */
    static final String CONTEXT_MODE_CONTINUE = "continue";
    static final String CONTEXT_MODE_FRESH = "fresh";
    static final String CONTEXT_MODE_FORK = "fork";
    static final String CONTEXT_MODE_REFS = "refs";
    static final String CONTEXT_MODE_SNAPSHOT = "snapshot";
    static final Set<String> CONTEXT_MODES = Set.of(CONTEXT_MODE_CONTINUE, CONTEXT_MODE_FRESH,
            CONTEXT_MODE_FORK, CONTEXT_MODE_REFS, CONTEXT_MODE_SNAPSHOT);
    /** Anti-footgun rail: one durable context reference list cannot be unbounded. */
    static final int MAX_CONTEXT_REFS = 32;

    private SpawnAgents() {
    }

    static boolean spawnArgumentKeys(JsonNode args) {
        for (String key : args.propertyNames()) {
            if (!"prompt".equals(key) && !"agentPrincipalId".equals(key)
                    && !"targetSessionId".equals(key) && !"contextMode".equals(key)
                    && !"contextRefs".equals(key) && !"snapshotId".equals(key)) {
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

    /** task-1880: the optional target Session being reused instead of creating a new child. */
    static String spawnTargetSessionId(JsonNode target) {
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

    /**
     * task-1880: context-mode parsing with the card's defaults — a legacy prompt-only call (no
     * {@code targetSessionId}) keeps the historical "new child, no inherited context" behaviour, and
     * an explicit reuse defaults to {@code continue}.
     */
    static String spawnContextMode(JsonNode mode, String targetSessionId) {
        String fallback = targetSessionId == null ? CONTEXT_MODE_FRESH : CONTEXT_MODE_CONTINUE;
        if (mode == null) {
            return fallback;
        }
        if (!mode.isTextual() || mode.textValue().isBlank()) {
            throw invalidSpawnArguments();
        }
        String value = mode.textValue().trim();
        if (!CONTEXT_MODES.contains(value)) {
            throw invalidSpawnArguments();
        }
        if (CONTEXT_MODE_CONTINUE.equals(value) && targetSessionId == null) {
            // "continue" without a target would silently degrade to fresh; refuse instead.
            throw invalidSpawnArguments();
        }
        if (targetSessionId != null && (CONTEXT_MODE_FRESH.equals(value)
                || CONTEXT_MODE_REFS.equals(value) || CONTEXT_MODE_SNAPSHOT.equals(value))) {
            // These modes always create a new child. Accepting a target would silently ignore it
            // (fresh) or pretend the refs/snapshot came from that session; refuse instead.
            throw invalidSpawnArguments();
        }
        return value;
    }

    /** {@code contextRefs} is only meaningful for {@code contextMode=refs}; strict on purpose. */
    static List<String> spawnContextRefs(JsonNode refs, String contextMode) {
        if (refs == null || refs.isNull()) {
            if (CONTEXT_MODE_REFS.equals(contextMode)) {
                throw invalidSpawnArguments();
            }
            return List.of();
        }
        if (!CONTEXT_MODE_REFS.equals(contextMode) || !refs.isArray()) {
            throw invalidSpawnArguments();
        }
        if (refs.isEmpty()) {
            throw invalidSpawnArguments();
        }
        if (refs.size() > MAX_CONTEXT_REFS) {
            throw invalidSpawnArguments();
        }
        List<String> values = new ArrayList<>(refs.size());
        for (JsonNode ref : refs) {
            if (!ref.isTextual() || ref.textValue().isBlank() || ref.textValue().length() > 512) {
                throw invalidSpawnArguments();
            }
            values.add(ref.textValue().trim());
        }
        return List.copyOf(values);
    }

    /** {@code snapshotId} is only meaningful for {@code contextMode=snapshot}. */
    static String spawnSnapshotId(JsonNode snapshot, String contextMode) {
        if (snapshot == null || snapshot.isNull()) {
            if (CONTEXT_MODE_SNAPSHOT.equals(contextMode)) {
                throw invalidSpawnArguments();
            }
            return null;
        }
        if (!CONTEXT_MODE_SNAPSHOT.equals(contextMode) || !snapshot.isTextual()
                || snapshot.textValue().isBlank() || snapshot.textValue().trim().length() > 200) {
            throw invalidSpawnArguments();
        }
        return snapshot.textValue().trim();
    }

    /**
     * {@code fork} and {@code refs} materialise in this cut. {@code snapshot} is part of the frozen
     * vocabulary but still depends on the persistent snapshot contract, so it must fail closed
     * rather than degrade to fresh.
     */
    static boolean isExecutableContextMode(String contextMode) {
        return CONTEXT_MODE_FRESH.equals(contextMode)
                || CONTEXT_MODE_CONTINUE.equals(contextMode)
                || CONTEXT_MODE_FORK.equals(contextMode)
                || CONTEXT_MODE_REFS.equals(contextMode);
    }

    static String childAgentPrincipalIdFor(SpawnArguments arguments, ChatRun parentRun) {
        return arguments.targetAgentPrincipalId() != null
                ? arguments.targetAgentPrincipalId()
                : uuidStr(parentRun.getAgentPrincipalId());
    }

    /**
     * task-1889: target-side consent applies only to a different explicit target. No target or an
     * explicit self-target is a clone of the caller, whose own opt-out must not veto its clone.
     */
    static void requireExplicitTargetAccepts(
                                             com.cc01cc.p.xihe.cp.chat.spawn.AgentTargetDelegationGate gate,
                                             SpawnArguments arguments,
                                             ChatRun parentRun, Session parentSession, String toolCallId) {
        String caller = uuidStr(parentRun.getAgentPrincipalId());
        String target = childAgentPrincipalIdFor(arguments, parentRun);
        if (gate == null || arguments.targetAgentPrincipalId() == null
                || (caller != null && caller.equalsIgnoreCase(target))) {
            return;
        }
        gate.requireTargetAcceptsWithoutAudit(target, parentRun.getUserId(),
                parentRun.getWorkspaceId(), parentSession.getId().toString(),
                parentRun.getId().toString(), toolCallId, caller);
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
            JsonNode targetSession = args.get("targetSessionId");
            JsonNode contextMode = args.get("contextMode");
            JsonNode contextRefs = args.get("contextRefs");
            JsonNode snapshotId = args.get("snapshotId");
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
                        targetSession = envelopeArguments.get("targetSessionId");
                        contextMode = envelopeArguments.get("contextMode");
                        contextRefs = envelopeArguments.get("contextRefs");
                        snapshotId = envelopeArguments.get("snapshotId");
                        envelope = prompt != null;
                    }
                }
            }
            // 纯参数形态只接受闭集参数：prompt / agentPrincipalId / targetSessionId / contextMode
            // / contextRefs / snapshotId（task-1880）。
            if (prompt == null || !prompt.isTextual() || prompt.textValue().isBlank()
                    || (!envelope && !spawnArgumentKeys(args))) {
                throw invalidSpawnArguments();
            }
            String normalizedTargetSession = spawnTargetSessionId(targetSession);
            String normalizedContextMode = spawnContextMode(contextMode, normalizedTargetSession);
            return new SpawnArguments(prompt.textValue(), spawnTargetPrincipalId(target),
                    normalizedTargetSession, normalizedContextMode,
                    spawnContextRefs(contextRefs, normalizedContextMode),
                    spawnSnapshotId(snapshotId, normalizedContextMode));
        } catch (JacksonException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_arguments_rejected failureType={}",
                    e.getClass().getSimpleName());
            throw invalidSpawnArguments();
        }
    }

    static String authorizationBody(SpawnArguments arguments, ObjectMapper objectMapper) {
        tools.jackson.databind.node.ObjectNode body = objectMapper.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("method", "tools/call");
        body.put("id", 1);
        tools.jackson.databind.node.ObjectNode params = body.putObject("params");
        params.put("name", ChatSubmissionService.SPAWN_TOOL_NAME);
        tools.jackson.databind.node.ObjectNode spawnArguments = params.putObject("arguments");
        spawnArguments.put("prompt", arguments.prompt());
        if (arguments.targetAgentPrincipalId() != null) {
            spawnArguments.put("agentPrincipalId", arguments.targetAgentPrincipalId());
        }
        if (arguments.targetSessionId() != null) {
            spawnArguments.put("targetSessionId", arguments.targetSessionId());
        }
        spawnArguments.put("contextMode", arguments.contextMode());
        if (!arguments.contextRefs().isEmpty()) {
            tools.jackson.databind.node.ArrayNode refs = spawnArguments.putArray("contextRefs");
            arguments.contextRefs().forEach(refs::add);
        }
        if (arguments.snapshotId() != null) {
            spawnArguments.put("snapshotId", arguments.snapshotId());
        }
        return body.toString();
    }

    static String authorizationBody(String content, ObjectMapper objectMapper) {
        return authorizationBody(new SpawnArguments(content, null), objectMapper);
    }

    /**
     * Canonical approval body for a spawn MCP request. The gate and the durable spawn path must
     * freeze and consume the same arguments, including defaults a prompt-only body omitted.
     */
    static String canonicalApprovalBody(String mcpBody, ObjectMapper objectMapper, Logger logger)
            throws JacksonException {
        JsonNode arguments = objectMapper.readTree(mcpBody).path("params").path("arguments");
        if (!arguments.isObject()) {
            return mcpBody;
        }
        SpawnArguments spawn = deriveSpawnArguments(arguments.toString(), objectMapper, logger);
        return authorizationBody(spawn, objectMapper);
    }

    /** The durable spawn arguments: prompt plus the optional target principal/session and context mode. */
    record SpawnArguments(String prompt, String targetAgentPrincipalId, String targetSessionId,
                          String contextMode, List<String> contextRefs, String snapshotId) {

        SpawnArguments(String prompt, String targetAgentPrincipalId) {
            this(prompt, targetAgentPrincipalId, null, CONTEXT_MODE_FRESH, List.of(), null);
        }
    }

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

    /** task-1880: a context mode the frozen vocabulary names but this cut cannot materialise. */
    static CpApiException contextModeUnsupported(String contextMode) {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_CONTEXT_MODE_UNSUPPORTED",
                "contextMode=" + contextMode
                        + " is not executable yet; this cut supports fresh, continue, fork and refs");
    }
}
