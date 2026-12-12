package com.cc01cc.p.xihe.cp.context.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ContextProjectionToolMasker {
    private static final Logger logger = LoggerFactory.getLogger(ContextProjectionToolMasker.class);
    private final ObjectMapper objectMapper;
    ContextProjectionToolMasker(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }
    static final class ReplayState {
        final java.util.Map<String, java.util.List<JsonNode>> runMessages = new java.util.HashMap<>();
        final java.util.Map<JsonNode, java.util.List<JsonNode>> carrierOccurrences = new java.util.IdentityHashMap<>();
        final java.util.Map<JsonNode, String> runOfMessage = new java.util.IdentityHashMap<>();
        final java.util.Set<String> blockedRuns = new java.util.HashSet<>();
    }
    static final int ARG_LIMIT = 4096;
    static final int ARG_PREFIX_CHARS = 4000;
    static final int JSON_PREVIEW_LIMIT = 4096;
    static final String JSON_TRUNCATED_SUFFIX = "...[truncated]";
    static final String UNSAFE_TOOL_RESULT_PLACEHOLDER =
            "Tool result withheld from durable history because no checkpoint-safe output schema is registered.";
    static final String CREDENTIAL_RESULT_PLACEHOLDER =
            "<credential variable token; five minute TTL>";
    static String utf16SafeCut(String value, int limit) {
        if (value.length() <= limit) {
            return value;
        }
        int cut = limit;
        if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
            cut--;
        }
        return value.substring(0, cut);
    }
    static ObjectNode shrinkMarker(ObjectNode marker, String textKey) {
        for (int i = 0; i < 8 && marker.toString().length() > ARG_LIMIT; i++) {
            String text = marker.get(textKey).asText("");
            if (text.isEmpty()) {
                break;
            }
            int dumped = marker.toString().length();
            int keep = Math.max(16, (int) ((long) text.length() * ARG_LIMIT / dumped));
            if (keep >= text.length()) {
                keep = text.length() - 1;
            }
            if (keep > 0 && Character.isHighSurrogate(text.charAt(keep - 1))) {
                keep--;
            }
            if (keep < 1) {
                break;
            }
            marker.put(textKey, text.substring(0, keep));
        }
        return marker;
    }
    JsonNode boundArguments(JsonNode raw) {
        if (raw == null || raw.isNull()) {
            return objectMapper.createObjectNode();
        }
        JsonNode object = raw;
        if (!raw.isObject()) {
            ObjectNode wrapped = objectMapper.createObjectNode();
            wrapped.put("_raw", raw.isTextual() ? raw.asText() : raw.toString());
            object = wrapped;
        }
        String serialized = object.toString();
        if (serialized.length() <= ARG_LIMIT) {
            return object;
        }
        if (!raw.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            out.put("_raw", utf16SafeCut(raw.isTextual() ? raw.asText() : raw.toString(), ARG_PREFIX_CHARS));
            out.put("__xihe_truncated__", true);
            return shrinkMarker(out, "_raw");
        }
        ObjectNode marker = objectMapper.createObjectNode();
        marker.put("__xihe_truncated__", true);
        marker.put("__chars__", serialized.length());
        marker.put("__prefix__", utf16SafeCut(serialized, ARG_PREFIX_CHARS));
        return shrinkMarker(marker, "__prefix__");
    }
    ObjectNode toolCallEntry(String callId, String toolName, JsonNode arguments) {
        ObjectNode entry = objectMapper.createObjectNode();
        entry.put("call_id", callId);
        entry.put("tool_name", toolName);
        entry.set("arguments", arguments);
        return entry;
    }
    static boolean isToolResult(JsonNode message) {
        return message != null && message.isObject()
                && "tool".equals(message.path("role").asText(""));
    }
    static boolean hasDeclarationFor(ArrayNode messages, String callId, String runId, ReplayState replay) {
        for (JsonNode message : messages) {
            if (runId != null && !runId.equals(replay.runOfMessage.get(message))) {
                continue;
            }
            if (!"ai".equals(message.path("role").asText(""))) {
                continue;
            }
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls == null || !toolCalls.isArray()) {
                continue;
            }
            for (JsonNode toolCall : toolCalls) {
                if (callId.equals(toolCall.path("call_id").asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }
    static boolean hasResultFor(ArrayNode messages, String callId, String runId, ReplayState replay) {
        for (JsonNode message : messages) {
            if ((runId == null || runId.equals(replay.runOfMessage.get(message)))
                    && isToolResult(message) && callId.equals(message.path("tool_call_id").asText(""))) {
                return true;
            }
        }
        return false;
    }
    void addToolCalled(ObjectNode context, ObjectNode payload, String runId, ReplayState replay) {
        String callId = payload.path("toolCallId").asText(payload.path("call_id").asText(""));
        String toolName = payload.path("toolName").asText(payload.path("tool_name").asText(""));
        JsonNode rawArguments = payload.hasNonNull("arguments")
                ? payload.get("arguments") : payload.get("tool_input");
        JsonNode arguments = boundArguments(rawArguments);
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (callId.isBlank()) {
            String name = toolName.isBlank() ? "unknown" : toolName;
            ObjectNode fact = objectMapper.createObjectNode();
            fact.put("role", "ai");
            fact.put("content", "[unpaired tool call: " + name + "] " + arguments.toString());
            fact.put("degraded", true);
            messages.add(fact);
            return;
        }
        if (hasDeclarationFor(messages, callId, runId, replay)) {
            logger.info("[LIFECYCLE] service=cp event=duplicate_declaration_ignored toolCallId={}", callId);
            return;
        }
        if (!messages.isEmpty()) {
            JsonNode last = messages.get(messages.size() - 1);
            if ((runId == null || runId.equals(replay.runOfMessage.get(last)))
                    && last.isObject() && "ai".equals(last.path("role").asText())) {
                JsonNode existing = last.get("tool_calls");
                if (existing != null && existing.isArray() && !existing.isEmpty()) {
                    ((ArrayNode) existing).add(toolCallEntry(callId, toolName, arguments));
                    return;
                }
            }
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "ai");
        message.put("content", "");
        ArrayNode calls = objectMapper.createArrayNode();
        calls.add(toolCallEntry(callId, toolName, arguments));
        message.set("tool_calls", calls);
        messages.add(message);
    }
    void putResultWhitelist(ObjectNode message, ObjectNode result) {
        if (result.path("truncated").asBoolean(false)) {
            message.put("truncated", true);
        }
        JsonNode artifactRef = result.hasNonNull("artifactRef") ? result.get("artifactRef") : result.get("artifact_ref");
        if (artifactRef != null && !artifactRef.asText("").isBlank()) {
            message.put("artifact_ref", artifactRef.asText(""));
        }
        JsonNode sizeBytes = result.get("sizeBytes");
        if (sizeBytes != null && sizeBytes.isIntegralNumber()) {
            message.put("size_bytes", sizeBytes.asLong());
        }
        JsonNode errorCode = result.hasNonNull("errorCode") ? result.get("errorCode") : result.get("error_code");
        if (errorCode != null && !errorCode.asText("").isBlank()) {
            message.put("error_code", errorCode.asText(""));
        }
    }
    void putBoundedJsonPreview(ObjectNode message, JsonNode value) {
        String serialized = value.toString();
        if (serialized.length() <= JSON_PREVIEW_LIMIT) {
            message.put("content", serialized);
            return;
        }
        message.put("content", utf16SafeCut(serialized, JSON_PREVIEW_LIMIT - JSON_TRUNCATED_SUFFIX.length()) + JSON_TRUNCATED_SUFFIX);
        message.put("truncated", true);
    }
    void putResultContent(ObjectNode message, JsonNode result) {
        message.put("content", UNSAFE_TOOL_RESULT_PLACEHOLDER);
    }
    void addToolResult(ObjectNode context, ObjectNode payload, long sequence, String runId, ReplayState replay) {
        String callId = payload.path("toolCallId").asText(payload.path("call_id").asText(""));
        String toolName = payload.path("toolName").asText(payload.path("tool_name").asText(""));
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (!callId.isBlank() && hasResultFor(messages, callId, runId, replay)) {
            logger.info("[LIFECYCLE] service=cp event=duplicate_result_ignored toolCallId={}", callId);
            return;
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "tool");
        putResultContent(message, payload.get("result"));
        ContextProjectionPruneSupport.putSequence(message, sequence);
        if (callId.isBlank()) {
            message.put("degraded", true);
        } else {
            message.put("tool_call_id", callId);
        }
        if (!toolName.isBlank()) {
            message.put("tool_name", toolName);
        }
        String status = payload.path("status").asText("");
        message.put("status", status.isBlank() ? "completed" : status);
        messages.add(message);
    }
    ArrayNode maskNativeToolOutputs(String apiTypeId, JsonNode records) {
        ArrayNode safe = objectMapper.createArrayNode();
        if (records == null || !records.isArray()) {
            return safe;
        }
        if (!com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.isNativeChat(apiTypeId)) {
            return safe;
        }
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        java.util.Set<String> credentialCalls = nativeCredentialCallIds(apiTypeId, records);
        for (JsonNode raw : records) {
            if (!raw.isObject()) {
                continue;
            }
            ObjectNode record = ((ObjectNode) raw).deepCopy();
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                String role = record.path("role").asText("");
                if (role.equals("tool") || role.equals("function")) {
                    String callId = record.path("tool_call_id").asText(record.path("id").asText(""));
                    record.put("content", credentialCalls.contains(callId)
                            ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                JsonNode content = record.get("content");
                if (content != null && content.isArray()) {
                    ArrayNode blocks = (ArrayNode) content;
                    for (int i = 0; i < blocks.size(); i++) {
                        JsonNode block = blocks.get(i);
                        if (!block.isObject() || !block.path("type").asText("").equals("tool_result")) {
                            continue;
                        }
                        String callId = block.path("tool_use_id").asText("");
                        String placeholder = credentialCalls.contains(callId)
                                ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER;
                        ObjectNode masked = ((ObjectNode) block).deepCopy();
                        if (block.path("content").isArray()) {
                            ArrayNode text = objectMapper.createArrayNode();
                            text.add(objectMapper.createObjectNode().put("type", "text").put("text", placeholder));
                            masked.set("content", text);
                        } else {
                            masked.put("content", placeholder);
                        }
                        blocks.set(i, masked);
                    }
                }
            } else if (record.path("type").asText("").equals("function_call_output")) {
                String callId = record.path("call_id").asText("");
                record.put("output", credentialCalls.contains(callId)
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
            }
            safe.add(record);
        }
        return safe;
    }
    java.util.Set<String> nativeCredentialCallIds(String apiTypeId, JsonNode records) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        for (JsonNode record : records) {
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                for (JsonNode call : record.path("tool_calls")) {
                    if (call.path("function").path("name").asText("").equals("acquire_credential")) {
                        ids.add(call.path("id").asText(""));
                    }
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                for (JsonNode block : record.path("content")) {
                    if (block.path("type").asText("").equals("tool_use")
                            && block.path("name").asText("").equals("acquire_credential")) {
                        ids.add(block.path("id").asText(""));
                    }
                }
            } else if (record.path("type").asText("").equals("function_call")
                    && record.path("name").asText("").equals("acquire_credential")) {
                ids.add(record.path("call_id").asText(""));
            }
        }
        return ids;
    }
}
