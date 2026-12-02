package com.cc01cc.p.xihe.cp.audit;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Safe policy snapshot parser owned by the audit read facility.
 *
 * <p>Two writers persisted this TEXT column: the MCP invocation path
 * ({@code SafePolicySummary}, with {@code allowedBy}/{@code reused}) and the
 * approval-creation path ({@code ApprovalPolicySummary}, with
 * {@code principalId}). The audit view accepts exactly those two frozen
 * whitelists and projects the same lower-case, nullable shape; any extra key
 * makes the snapshot unreadable and therefore omitted.</p>
 *
 * <p>The parser is deliberately local: importing either writer would put the
 * facility back on the chat/mcp/policy slices, which is the edge this card
 * removes. The accepted key sets are frozen here as data, not as a second
 * evaluator — both writers' own parsers remain the write-side authority.</p>
 */
final class AuditPolicySummary {

    private static final Set<String> MCP_KEYS = Set.of(
            "effect", "sourceLayer", "matchedRule", "reason", "mode", "allowedBy",
            "actionClass", "shape", "reused");
    private static final Set<String> MCP_LEGACY_KEYS = Set.of(
            "effect", "sourceLayer", "matchedRule", "reason", "mode", "allowedBy",
            "actionClass", "shape");
    private static final Set<String> APPROVAL_KEYS = Set.of(
            "effect", "sourceLayer", "matchedRule", "reason", "mode", "actionClass",
            "shape", "principalId");
    private static final Set<String> APPROVAL_LEGACY_KEYS = Set.of(
            "effect", "sourceLayer", "matchedRule", "reason", "mode", "actionClass", "shape");
    private static final Set<String> EFFECTS = Set.of("allow", "ask", "deny");
    private static final Set<String> SOURCE_LAYERS = Set.of(
            "builtin", "instance", "user", "workspace-default", "workspace", "session", "per_call");
    private static final Set<String> SHAPES = Set.of("structured", "interpreter", "opaque");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Optional<Map<String, Object>> parse(String serialized) {
        if (serialized == null || serialized.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(serialized);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            Set<String> keys = keysOf(root);
            boolean mcp = keys.equals(MCP_KEYS) || keys.equals(MCP_LEGACY_KEYS);
            boolean approval = keys.equals(APPROVAL_KEYS) || keys.equals(APPROVAL_LEGACY_KEYS);
            if (!mcp && !approval) {
                return Optional.empty();
            }

            String effect = requiredLowerCase(root, "effect", EFFECTS);
            String sourceLayer = requiredLowerCase(root, "sourceLayer", SOURCE_LAYERS);
            String reason = requiredText(root, "reason");
            String actionClass = requiredText(root, "actionClass");
            String shape = requiredLowerCase(root, "shape", SHAPES);
            if (effect == null || sourceLayer == null || reason == null
                    || actionClass == null || shape == null) {
                return Optional.empty();
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("effect", effect);
            summary.put("sourceLayer", sourceLayer);
            summary.put("matchedRule", optionalText(root, "matchedRule"));
            summary.put("reason", reason);
            summary.put("mode", optionalLowerCase(root, "mode"));
            summary.put("actionClass", actionClass);
            summary.put("shape", shape);
            if (mcp) {
                summary.put("allowedBy", optionalLowerCase(root, "allowedBy"));
                summary.put("reused", optionalBoolean(root, "reused"));
            } else {
                // The approval wire shape has always carried both keys explicitly, null when
                // the concept is not applicable to a creation-time snapshot.
                summary.put("allowedBy", null);
                summary.put("reused", null);
            }
            return Optional.of(summary);
        } catch (Exception unreadable) {
            return Optional.empty();
        }
    }

    private static Set<String> keysOf(JsonNode root) {
        Set<String> keys = new HashSet<>();
        root.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static String requiredText(JsonNode root, String key) {
        JsonNode value = root.get(key);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static String requiredLowerCase(JsonNode root, String key, Set<String> allowed) {
        String value = requiredText(root, key);
        if (value == null || !value.equals(value.toLowerCase(Locale.ROOT))
                || (allowed != null && !allowed.contains(value))) {
            return null;
        }
        return value;
    }

    private static String optionalText(JsonNode root, String key) {
        JsonNode value = root.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("invalid optional policy field");
        }
        return value.asText();
    }

    private static String optionalLowerCase(JsonNode root, String key) {
        String value = optionalText(root, key);
        if (value != null && !value.equals(value.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("policy field is not lower-case");
        }
        return value;
    }

    private static Boolean optionalBoolean(JsonNode root, String key) {
        JsonNode value = root.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException("policy field is not a boolean");
        }
        return value.asBoolean();
    }

    private AuditPolicySummary() {
    }
}
