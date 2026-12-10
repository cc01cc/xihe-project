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
        final java.util.Map<JsonNode, java.util.Set<String>> carrierHashes = new java.util.IdentityHashMap<>();
        final java.util.Map<JsonNode, java.util.List<JsonNode>> carrierOccurrences = new java.util.IdentityHashMap<>();
        final java.util.Map<JsonNode, String> runOfMessage = new java.util.IdentityHashMap<>();
        final java.util.Set<String> blockedRuns = new java.util.HashSet<>();
    }

    static final int ARG_LIMIT = 4096;
    static final int ARG_PREFIX_CHARS = 4000;
    static final int JSON_PREVIEW_LIMIT = 4096;
    static final String JSON_TRUNCATED_SUFFIX = "...[truncated]";
    /** Historical tool bodies are untrusted unless a reader can prove a current schema match. */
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

    /** Marker objects must themselves serialize ≤ ARG_LIMIT: the prefix is a
     * JSON string value, so escaping inflates it (\\ ×2, controls up to ×6)
     * past the frozen limit (review P1-1 — Python {@code _fit_marker_payload}
     * mirrors this). Shrink iteratively by the observed ratio. */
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
            // 收缩切点同样不得劈开代理对（contract §4，与 utf16SafeCut 同规则）。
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

    /** Contract §4: complete raw arguments bounded by the frozen 4096 limit —
     * truncation replaces the object with an explicit marker, never an
     * in-place value rewrite. */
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

    /**
     * PLAN-0381 T3.5 / m3-contract §3 idempotency: the projection is rebuilt
     * from the event log on every read (no cross-request state), so the
     * duplicate checks are linear scans over the current messages — the
     * accepted O(events×messages) cost of the contract.
     */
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

    /** m3-contract §3: first-wins — a replayed {@code tool.result} repeats one fact. */
    static boolean hasResultFor(ArrayNode messages, String callId, String runId, ReplayState replay) {
        for (JsonNode message : messages) {
            if ((runId == null || runId.equals(replay.runOfMessage.get(message)))
                    && isToolResult(message) && callId.equals(message.path("tool_call_id").asText(""))) {
                return true;
            }
        }
        return false;
    }

    /**
     * PLAN-0381 T1.3 / contract §6: assistant tool-call declarations join the
     * projected history; consecutive declarations merge into ONE ai message.
     * A payload without a resolvable call id must not fabricate a pair — it
     * degrades to an explicit ai text fact (the snapshot never emits
     * {@code system}: buildForkSeed only accepts human/ai/tool roles).
     */
    void addToolCalled(ObjectNode context, ObjectNode payload, String runId, ReplayState replay) {
        String callId = payload.path("toolCallId").asText("");
        String toolName = payload.path("toolName").asText("");
        JsonNode rawArguments = payload.get("arguments");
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
        // m3-contract §3: a declaration already present for this call id wins —
        // no second ref, no second message (degraded payloads carry no id and
        // are never deduplicated).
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

    /** Whitelist passthrough for object results (contract §3): only bounded
     * preview metadata fields move onto the projected message. */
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

    /** Contract §3 rule 5: content-less objects/arrays normalize to a bounded
     * JSON preview; the cut is explicit (truncated + legacy_normalized). */
    void putBoundedJsonPreview(ObjectNode message, JsonNode value) {
        String serialized = value.toString();
        if (serialized.length() <= JSON_PREVIEW_LIMIT) {
            message.put("content", serialized);
            return;
        }
        message.put("content", utf16SafeCut(serialized, JSON_PREVIEW_LIMIT - JSON_TRUNCATED_SUFFIX.length()) + JSON_TRUNCATED_SUFFIX);
        message.put("truncated", true);
    }

    /**
     * PLAN-0381 T1.3 / contract §3 result-shape table (B1 fix): string,
     * object-with-content, object-with-preview (M2 reader-first), else bounded
     * JSON + legacy marker. An empty string is a legitimate result and is
     * still projected (V12) — it is never dropped.
     */
    /**
     * PLAN-0628 M2b note: this is the second place a tool result could reach durable history
     * ({@code acquire_credential} is handled the same way on both sides). Unlike that tool, a
     * {@code skill_read} body needs <b>no branch here</b>: the projection withholds every result
     * unconditionally, so the body cannot appear in the projected context at all — a strictly
     * tighter ceiling than the hash/length/preview record
     * {@code ContextEventPayloadSafety} keeps for the event payload. Adding a preview branch here
     * would only widen it.
     */
    void putResultContent(ObjectNode message, JsonNode result) {
        message.put("content", UNSAFE_TOOL_RESULT_PLACEHOLDER);
    }

    void addToolResult(ObjectNode context, ObjectNode payload, long sequence, String runId, ReplayState replay) {
        String callId = payload.path("toolCallId").asText("");
        String toolName = payload.path("toolName").asText("");
        ArrayNode messages = (ArrayNode) context.get("messages");
        // m3-contract §3: first-wins on the call id — a replayed event is the
        // same fact, so the first result stays authoritative. A blank/absent
        // id keeps the legacy degraded path (no dedup key to compare).
        if (!callId.isBlank() && hasResultFor(messages, callId, runId, replay)) {
            logger.info("[LIFECYCLE] service=cp event=duplicate_result_ignored toolCallId={}", callId);
            return;
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "tool");
        putResultContent(message, payload.get("result"));
        replay.carrierHashes.put(message, resultContentHashes(payload.get("result")));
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

    /** Keep provider-required call/result shape while hiding every historical body. */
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

    /** Original-value hashes stay process-local so old prune tombstones still reconcile. */
    java.util.Set<String> nativeToolOutputHashes(String apiTypeId, JsonNode records) {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        if (records == null || !records.isArray()) {
            return hashes;
        }
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        for (JsonNode record : records) {
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)
                    && (record.path("role").asText("").equals("tool")
                    || record.path("role").asText("").equals("function"))) {
                addTextHash(hashes, record.get("content"));
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                for (JsonNode block : record.path("content")) {
                    if (block.path("type").asText("").equals("tool_result")) {
                        addTextHash(hashes, block.get("content"));
                    }
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.RESPONSES.equals(shape)
                    && record.path("type").asText("").equals("function_call_output")) {
                addTextHash(hashes, record.get("output"));
            }
        }
        return hashes;
    }

    void addTextHash(java.util.Set<String> hashes, JsonNode value) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isTextual()) {
            hashes.add(ContextProjectionPruneSupport.sha256Hex(value.asText()));
        } else if (value.isArray()) {
            for (JsonNode item : value) {
                JsonNode text = item.has("text") ? item.get("text") : item.get("content");
                if (text != null && text.isTextual()) {
                    hashes.add(ContextProjectionPruneSupport.sha256Hex(text.asText()));
                }
            }
        }
    }

    java.util.Set<String> resultContentHashes(JsonNode result) {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        String content;
        if (result == null || result.isNull()) {
            content = "";
        } else if (result.isTextual()) {
            content = result.asText();
        } else if (result.isObject() && result.path("content").isTextual()) {
            content = result.path("content").asText();
        } else if (result.isObject() && result.path("preview").isTextual()) {
            content = result.path("preview").asText();
        } else {
            ObjectNode bounded = objectMapper.createObjectNode();
            putBoundedJsonPreview(bounded, result);
            content = bounded.path("content").asText("");
        }
        hashes.add(ContextProjectionPruneSupport.sha256Hex(content));
        return hashes;
    }

}
