package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.provider.ApiTypeShapes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Fail-closed durable and response projection for tool result bodies. */
public final class ContextEventPayloadSafety {
    public static final String UNSAFE_TOOL_RESULT_PLACEHOLDER =
            "Tool result withheld from durable history because no checkpoint-safe output schema is registered.";
    public static final String CREDENTIAL_RESULT_PLACEHOLDER =
            "<credential variable token; five minute TTL>";

    /**
     * task-988: the Agent marks an intentional, redacted, bounded presentation projection with this
     * field. Only a marked object may replace the legacy placeholder — arbitrary legacy strings and
     * unmarked objects stay withheld, so old records never suddenly surface a body and no tool can
     * smuggle raw output past the durable sanitizer.
     */
    public static final String TOOL_RESULT_PRESENTATION_MARKER = "xiheToolResultPresentation";
    public static final int TOOL_RESULT_PRESENTATION_VERSION = 1;
    public static final int TOOL_RESULT_PREVIEW_CHARS = 4096;
    private static final String TOOL_RESULT_TRUNCATION_TEMPLATE =
            "\n[truncated: first %d of %d chars]";

    /** PLAN-0628 M2b: the CP-owned tool whose result carries a skill body. */
    public static final String SKILL_READ_TOOL = "skill_read";
    public static final String SCRATCHPAD_RESULT_PLACEHOLDER =
            "Scratchpad note content withheld from durable history.";
    public static final String SCRATCHPAD_ARGUMENTS_PLACEHOLDER =
            "Scratchpad note arguments withheld from durable history.";
    public static final Set<String> SCRATCHPAD_TOOLS = Set.of(
            "scratchpad_write", "scratchpad_read", "scratchpad_search");

    /** task-1798: the whole Scratchpad family fails closed, including tools added later. */
    static boolean isScratchpadTool(String name) {
        return SCRATCHPAD_TOOLS.contains(name) || name.startsWith("scratchpad_");
    }

    /**
     * PLAN-0628 M2b: how much of a withheld skill body may appear as a durable preview.
     *
     * <p><b>This is a new convention introduced here — it is not inherited.</b> This layer holds no
     * preview constant to follow: the {@code head}/{@code tail} previews and the
     * {@code artifact_ref}/{@code size_bytes}/{@code truncated} metadata are produced on the artifact
     * side, and this class only decides what survives. 256 characters is therefore this tool's own
     * bound, sized so the durable record still answers "what was read, how big, and did it look
     * sane" while staying a record rather than a second copy of workspace-private content.</p>
     */
    public static final int SKILL_BODY_PREVIEW_CHARS = 256;

    private static final Set<String> TOOL_STATUSES = Set.of(
            "completed", "failed", "interrupted", "expired", "denied", "timeout", "cancelled", "unknown", "pending");

    /**
     * PLAN-0649 M2 (spec §1/§3 I2/I3): the only refusal-code shape durable history and the read
     * projection may keep. Shape-only — the value vocabulary belongs to CP (`DelegationRefused*`,
     * `McpProxyController` error codes), so adding a code never needs a change here. A value that
     * does not match is dropped, which is byte-identical to the pre-0649 payload.
     */
    public static final java.util.regex.Pattern REFUSAL_CODE_PATTERN =
            java.util.regex.Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");

    private ContextEventPayloadSafety() {
    }

    public static JsonNode sanitize(String eventType, Object payload, ObjectMapper mapper) {
        JsonNode source = payload instanceof JsonNode node ? node.deepCopy() : mapper.valueToTree(payload);
        if (!(source instanceof ObjectNode object)) {
            return switch (eventType) {
                case "tool.result" -> mapper.createObjectNode()
                        .put("result", UNSAFE_TOOL_RESULT_PLACEHOLDER);
                case "assistant.responded", "session.forked" -> mapper.createObjectNode();
                case "context.prune" -> mapper.createObjectNode()
                        .set("tombstones", mapper.createArrayNode());
                default -> source;
            };
        }
        return switch (eventType) {
            case "tool.called" -> sanitizeToolCalled(object, mapper);
            case "tool.result" -> sanitizeToolResult(object, mapper);
            case "assistant.responded" -> sanitizeAssistantResponse(object, mapper);
            case "context.prune" -> sanitizePrune(object, mapper);
            case "session.forked" -> sanitizeFork(object, mapper);
            default -> source.deepCopy();
        };
    }

    /**
     * task-1798: a tool declaration is durable history, but its arguments are model input and
     * may carry Scratchpad bodies. Keep the pairing fields and replace only the argument object;
     * every other tool keeps its bounded arguments unchanged.
     */
    private static ObjectNode sanitizeToolCalled(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = mapper.createObjectNode();
        copy(source, safe, "schemaVersion", "toolCallId", "toolName", "runId", "call_id", "tool_name");
        String toolName = source.path("toolName").asText(source.path("tool_name").asText(""));
        String argumentsField = source.hasNonNull("arguments") ? "arguments" : "tool_input";
        if (source.has(argumentsField)) {
            safe.set(argumentsField, isScratchpadTool(toolName)
                    ? mapper.getNodeFactory().textNode(SCRATCHPAD_ARGUMENTS_PLACEHOLDER)
                    : source.get(argumentsField).deepCopy());
        }
        return safe;
    }

    private static ObjectNode sanitizeToolResult(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = mapper.createObjectNode();
        copy(source, safe, "schemaVersion", "toolCallId", "toolName", "runId", "call_id", "tool_name");
        String status = source.path("status").asText("");
        if (TOOL_STATUSES.contains(status)) {
            safe.put("status", status);
        }
        // PLAN-0649 M2 (T2.2): refusal metadata is shape-checked and kept — it is an enum-shaped
        // code, not body content, so it does not open a result path (spec I1/I2). Placed before the
        // skill_read branch on purpose: a refused skill_read must keep its code too.
        String refusalCode = source.path("refusalCode").asText("");
        if (REFUSAL_CODE_PATTERN.matcher(refusalCode).matches()) {
            safe.put("refusalCode", refusalCode);
        }
        String name = source.path("toolName").asText(source.path("tool_name").asText(""));
        if (SKILL_READ_TOOL.equals(name)) {
            // PLAN-0628 M2b (design §2, "payload 安全"): a skill body is workspace-private content
            // and can be hundreds of kilobytes, and the event table is a long-lived asset. Keep
            // hash + length + bounded preview; the body itself never enters durable history.
            safe.set("result", skillBodyMetadata(skillBodyDigest(source.get("result")), mapper));
            return safe;
        }
        if (isScratchpadTool(name)) {
            safe.put("result", SCRATCHPAD_RESULT_PLACEHOLDER);
            return safe;
        }
        if ("acquire_credential".equals(name)) {
            safe.put("result", CREDENTIAL_RESULT_PLACEHOLDER);
            return safe;
        }
        safe.set("result", presentation(source.get("result"), mapper));
        return safe;
    }

    /**
     * task-988: keep an Agent-marked presentation projection, bound it again on this side, and
     * leave every other shape at the legacy placeholder.
     */
    private static JsonNode presentation(JsonNode raw, ObjectMapper mapper) {
        if (raw == null
                || !raw.isObject()
                || raw.path(TOOL_RESULT_PRESENTATION_MARKER).asInt(-1) != TOOL_RESULT_PRESENTATION_VERSION) {
            return mapper.getNodeFactory().textNode(UNSAFE_TOOL_RESULT_PLACEHOLDER);
        }
        JsonNode previewNode = raw.get("preview");
        if (previewNode == null || !previewNode.isTextual()) {
            return mapper.getNodeFactory().textNode(UNSAFE_TOOL_RESULT_PLACEHOLDER);
        }
        String preview = previewNode.asText();
        boolean truncated = raw.path("truncated").asBoolean(false)
                || preview.length() > TOOL_RESULT_PREVIEW_CHARS;
        if (preview.length() > TOOL_RESULT_PREVIEW_CHARS) {
            preview = boundPreview(preview);
            truncated = true;
        }
        ObjectNode projected = mapper.createObjectNode();
        projected.put(TOOL_RESULT_PRESENTATION_MARKER, TOOL_RESULT_PRESENTATION_VERSION);
        projected.put("preview", preview);
        projected.put("truncated", truncated);
        JsonNode size = raw.get("sizeBytes");
        if (size != null && size.canConvertToLong() && size.asLong() >= 0) {
            projected.put("sizeBytes", size.asLong());
        }
        return projected;
    }

    private static String boundPreview(String text) {
        int total = text.length();
        int shown = total;
        for (int attempt = 0; attempt < 8; attempt++) {
            String marker = String.format(TOOL_RESULT_TRUNCATION_TEMPLATE, shown, total);
            int next = Math.max(0, TOOL_RESULT_PREVIEW_CHARS - marker.length());
            if (next == shown) {
                break;
            }
            shown = next;
        }
        String marker = String.format(TOOL_RESULT_TRUNCATION_TEMPLATE, shown, total);
        int cut = Math.min(Math.max(0, TOOL_RESULT_PREVIEW_CHARS - marker.length()), text.length());
        // Never cut a surrogate pair in half: the half pair is not a preview of anything.
        if (cut > 0 && cut < text.length() && Character.isLowSurrogate(text.charAt(cut)) && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + marker;
    }

    /**
     * PLAN-0628 M2b: the same ceiling for tool-role messages, where {@code content} is a string.
     *
     * <p>Both the assistant-response and the fork-seed paths route tool-role messages through
     * {@link #sanitizeMessage}; one helper keeps the three call sites from drifting into three
     * different notions of "how much of a body may survive".</p>
     */
    private static String skillBodyContent(JsonNode rawContent) {
        SkillBodyDigest digest = skillBodyDigest(rawContent);
        return "[skill_read] body withheld from durable history; contentHash=" + digest.contentHash()
                + " sizeBytes=" + digest.sizeBytes()
                + " preview=" + digest.preview();
    }

    private static ObjectNode skillBodyMetadata(SkillBodyDigest digest, ObjectMapper mapper) {
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("contentHash", digest.contentHash());
        metadata.put("sizeBytes", digest.sizeBytes());
        metadata.put("preview", digest.preview());
        metadata.put("truncated", digest.truncated());
        return metadata;
    }

    /**
     * The body text a raw result carries, whatever shape it arrives in: the CP-owned tool's
     * {@code structuredContent} object, a plain string, or the current Agent presentation form
     * (which already withholds the body — hashing the placeholder is the honest answer there).
     */
    private static String rawSkillBody(JsonNode result) {
        if (result == null || result.isNull()) {
            return "";
        }
        if (result.isTextual()) {
            return result.asText();
        }
        if (result.isObject()) {
            for (String field : List.of("body", "content", "preview", "text")) {
                JsonNode value = result.get(field);
                if (value != null && value.isTextual()) {
                    return value.asText();
                }
            }
        }
        return result.toString();
    }

    private static SkillBodyDigest skillBodyDigest(JsonNode result) {
        String text = rawSkillBody(result);
        boolean wireTruncated = result != null && result.isObject()
                && result.path("truncated").asBoolean(false);
        int codePoints = text.codePointCount(0, text.length());
        boolean truncated = wireTruncated || codePoints > SKILL_BODY_PREVIEW_CHARS;
        String preview = codePoints <= SKILL_BODY_PREVIEW_CHARS
                ? text
                // Cut on a code-point boundary: half an emoji is not a preview of anything.
                : text.substring(0, text.offsetByCodePoints(0, SKILL_BODY_PREVIEW_CHARS));
        return new SkillBodyDigest(sha256Hex(text),
                text.getBytes(StandardCharsets.UTF_8).length, preview, truncated);
    }

    private static String sha256Hex(String data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            // SHA-256 is mandatory for every JRE; a missing one is a broken runtime, not a data case.
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** A body reduced to the four facts durable history is allowed to keep. */
    private record SkillBodyDigest(String contentHash, int sizeBytes, String preview, boolean truncated) {
    }

    private static ObjectNode sanitizePrune(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = mapper.createObjectNode();
        if (source.path("pruned_count").canConvertToInt() && source.path("pruned_count").asInt() >= 0) {
            safe.set("pruned_count", source.get("pruned_count").deepCopy());
        }
        if (source.path("runId").isTextual() && source.path("runId").asText().length() <= 128) {
            safe.set("runId", source.get("runId").deepCopy());
        }
        ArrayNode tombstones = mapper.createArrayNode();
        JsonNode rawTombstones = source.get("tombstones");
        if (rawTombstones instanceof ArrayNode values) {
            for (JsonNode raw : values) {
                if (!(raw instanceof ObjectNode tombstone)) {
                    continue;
                }
                ObjectNode clean = mapper.createObjectNode();
                if (tombstone.path("tool_call_id").isTextual()
                        && tombstone.path("tool_call_id").asText().length() <= 128) {
                    clean.set("tool_call_id", tombstone.get("tool_call_id").deepCopy());
                }
                if (tombstone.path("sequence").canConvertToLong()
                        && tombstone.path("sequence").asLong() >= 0) {
                    clean.set("sequence", tombstone.get("sequence").deepCopy());
                }
                String hash = tombstone.path("content_hash").asText("");
                if (hash.matches("(?i)[0-9a-f]{64}")) {
                    clean.put("content_hash", hash);
                }
                if (tombstone.path("size").canConvertToLong() && tombstone.path("size").asLong() >= 0) {
                    clean.set("size", tombstone.get("size").deepCopy());
                }
                if (tombstone.path("pruned").isBoolean()) {
                    clean.set("pruned", tombstone.get("pruned").deepCopy());
                }
                String reason = tombstone.path("reason").asText("");
                if (Set.of("duplicate", "oversized", "window").contains(reason)) {
                    clean.put("reason", reason);
                }
                // Durable tombstones retain only occurrence/hash metadata. Their
                // head/tail fields are previews of the withheld tool output.
                tombstones.add(clean);
            }
        }
        safe.set("tombstones", tombstones);
        return safe;
    }

    private static ObjectNode sanitizeFork(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = mapper.createObjectNode();
        copy(source, safe, "source_session_id", "anchor_message_id", "at_sequence");
        JsonNode rawSeed = source.get("summary_seed");
        if (!(rawSeed instanceof ObjectNode seed)) {
            return safe;
        }
        ObjectNode cleanSeed = mapper.createObjectNode();
        copy(seed, cleanSeed, "contextEpoch", "summary", "summaryHash");
        JsonNode rawMessages = seed.get("messages");
        if (rawMessages instanceof ArrayNode messages) {
            ArrayNode cleanMessages = mapper.createArrayNode();
            for (JsonNode rawMessage : messages) {
                if (rawMessage instanceof ObjectNode message) {
                    cleanMessages.add(sanitizeMessage(message, mapper));
                }
            }
            cleanSeed.set("messages", cleanMessages);
        }
        safe.set("summary_seed", cleanSeed);
        return safe;
    }

    private static ObjectNode sanitizeAssistantResponse(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = source.deepCopy();
        JsonNode rawMessage = source.get("message");
        if (rawMessage instanceof ObjectNode message) {
            safe.set("message", sanitizeMessage(message, mapper));
        } else if (source.has("nativeRecords")) {
            safe.set("nativeRecords", sanitizeNativeRecords(
                    source.path("apiTypeId").asText(""), source.get("nativeRecords"), mapper));
        } else if ("tool".equals(source.path("role").asText(""))) {
            String name = source.path("tool_name").asText("");
            // PLAN-0628 M2b: the durable copy of a skill body keeps the same bounded metadata as
            // the tool.result path — never the body itself.
            if (SKILL_READ_TOOL.equals(name)) {
                safe.put("content", skillBodyContent(source.get("content")));
            } else if (isScratchpadTool(name)) {
                safe.put("content", SCRATCHPAD_RESULT_PLACEHOLDER);
            } else {
                safe.put("content", "acquire_credential".equals(name)
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
            }
            removeToolPreviewMetadata(safe);
        }
        return safe;
    }

    private static ObjectNode sanitizeMessage(ObjectNode source, ObjectMapper mapper) {
        ObjectNode safe = source.deepCopy();
        if ("tool".equals(source.path("role").asText(""))) {
            String name = source.path("tool_name").asText("");
            // PLAN-0628 M2b: the durable copy of a skill body keeps the same bounded metadata as
            // the tool.result path — never the body itself.
            if (SKILL_READ_TOOL.equals(name)) {
                safe.put("content", skillBodyContent(source.get("content")));
            } else if (isScratchpadTool(name)) {
                safe.put("content", SCRATCHPAD_RESULT_PLACEHOLDER);
            } else {
                safe.put("content", "acquire_credential".equals(name)
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
            }
            removeToolPreviewMetadata(safe);
        }
        if (source.has("nativeRecords")) {
            String apiTypeId = source.path("apiTypeId").asText("");
            safe.set("nativeRecords", sanitizeNativeRecords(apiTypeId, source.get("nativeRecords"), mapper));
        }
        return safe;
    }

    private static ArrayNode sanitizeNativeRecords(String apiTypeId, JsonNode source, ObjectMapper mapper) {
        ArrayNode safe = mapper.createArrayNode();
        if (!ApiTypeShapes.isNativeChat(apiTypeId) || source == null || !source.isArray()) {
            return safe;
        }
        String shape = ApiTypeShapes.of(apiTypeId);
        Set<String> credentialCallIds = credentialCallIds(apiTypeId, source);
        for (JsonNode raw : source) {
            if (!(raw instanceof ObjectNode record)) {
                continue;
            }
            ObjectNode clean = record.deepCopy();
            if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                String role = record.path("role").asText("");
                if (role.equals("tool") || role.equals("function")) {
                    clean = mapper.createObjectNode();
                    copy(record, clean, "role", "name", "tool_call_id");
                    String callId = record.path("tool_call_id").asText(record.path("id").asText(""));
                    clean.put("content", credentialCallIds.contains(callId)
                            ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
                }
            } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                JsonNode content = record.get("content");
                if (content instanceof ArrayNode blocks) {
                    ArrayNode cleanBlocks = mapper.createArrayNode();
                    for (JsonNode block : blocks) {
                        if (!(block instanceof ObjectNode object)
                                || !object.path("type").asText("").equals("tool_result")) {
                            cleanBlocks.add(block.deepCopy());
                            continue;
                        }
                        String callId = object.path("tool_use_id").asText("");
                        ObjectNode result = mapper.createObjectNode();
                        copy(object, result, "type", "tool_use_id", "is_error");
                        String placeholder = credentialCallIds.contains(callId)
                                ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER;
                        if (object.path("content").isArray()) {
                            result.set("content", mapper.createArrayNode().add(
                                    mapper.createObjectNode().put("type", "text").put("text", placeholder)));
                        } else {
                            result.put("content", placeholder);
                        }
                        cleanBlocks.add(result);
                    }
                    clean.set("content", cleanBlocks);
                }
            } else if (record.path("type").asText("").equals("function_call_output")) {
                clean = mapper.createObjectNode();
                copy(record, clean, "type", "call_id");
                String callId = record.path("call_id").asText("");
                clean.put("output", credentialCallIds.contains(callId)
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
            }
            safe.add(clean);
        }
        return safe;
    }

    private static Set<String> credentialCallIds(String apiTypeId, JsonNode records) {
        Set<String> ids = new HashSet<>();
        String shape = ApiTypeShapes.of(apiTypeId);
        for (JsonNode record : records) {
            if (!record.isObject()) {
                continue;
            }
            if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                JsonNode calls = record.path("tool_calls");
                if (calls.isArray()) {
                    for (JsonNode call : calls) {
                        if (call.path("function").path("name").asText("").equals("acquire_credential")) {
                            ids.add(call.path("id").asText(""));
                        }
                    }
                }
            } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                JsonNode blocks = record.path("content");
                if (blocks.isArray()) {
                    for (JsonNode block : blocks) {
                        if (block.path("type").asText("").equals("tool_use")
                                && block.path("name").asText("").equals("acquire_credential")) {
                            ids.add(block.path("id").asText(""));
                        }
                    }
                }
            } else if (record.path("type").asText("").equals("function_call")
                    && record.path("name").asText("").equals("acquire_credential")) {
                ids.add(record.path("call_id").asText(""));
            }
        }
        return ids;
    }

    private static void copy(ObjectNode source, ObjectNode target, String... names) {
        for (String name : names) {
            if (source.has(name)) {
                target.set(name, source.get(name).deepCopy());
            }
        }
    }

    private static void removeToolPreviewMetadata(ObjectNode message) {
        for (String field : List.of("artifact_ref", "artifact_status", "size_bytes", "error_code", "truncated")) {
            message.remove(field);
        }
    }
}
