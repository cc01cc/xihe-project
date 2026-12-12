package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class SafePolicySummary {
    public static final Set<String> POLICY_KEYS = Set.of(
            "effect", "sourceLayer", "matchedRule", "reason", "mode", "allowedBy",
            "actionClass", "shape", "reused");
    private static final Set<String> EFFECTS = Set.of("allow", "ask", "deny");
    private static final Set<String> SOURCE_LAYERS = Set.of(
            "builtin", "instance", "user", "workspace-default", "workspace", "session", "per_call");
    private static final Set<String> SHAPES = Set.of("structured", "interpreter", "opaque");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private SafePolicySummary() {}
    public static Optional<String> buildSnapshot(PolicyVerdict verdict, ToolFaceRegistry.Face face,
                                                 PolicyContext context) {
        return buildSnapshot(verdict, face, context, null);
    }
    public static Optional<String> buildSnapshot(PolicyVerdict verdict, ToolFaceRegistry.Face face,
                                                 PolicyContext context, Boolean reused) {
        if (verdict == null || verdict.effect() == null || verdict.sourceLayer() == null
                || verdict.reason() == null || verdict.reason().isBlank()
                || face == null || face.actionClass() == null || face.actionClass().isBlank()
                || face.shape() == null) {
            return Optional.empty();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("effect", verdict.effect().name().toLowerCase(Locale.ROOT));
        summary.put("sourceLayer", verdict.sourceLayer().name().toLowerCase(Locale.ROOT));
        summary.put("matchedRule", verdict.matchedRule());
        summary.put("reason", verdict.reason());
        summary.put("mode", effectiveMode(context, verdict));
        summary.put("allowedBy", lowercaseOrNull(verdict.allowedBy()));
        summary.put("actionClass", face.actionClass());
        summary.put("shape", face.shape().name().toLowerCase(Locale.ROOT));
        summary.put("reused", reused);
        try {
            return Optional.of(MAPPER.writeValueAsString(summary));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
    public static Optional<Map<String, Object>> parse(String serialized) {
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
            if (!keys.equals(POLICY_KEYS)) {
                return Optional.empty();
            }
            String effect = requiredLowerCase(root, "effect", EFFECTS);
            String sourceLayer = requiredLowerCase(root, "sourceLayer", SOURCE_LAYERS);
            String reason = requiredText(root, "reason");
            String actionClass = requiredText(root, "actionClass");
            String shape = requiredLowerCase(root, "shape", SHAPES);
            String matchedRule = optionalText(root, "matchedRule");
            String mode = optionalLowerCase(root, "mode");
            String allowedBy = optionalLowerCase(root, "allowedBy");
            Boolean reused = optionalBoolean(root, "reused");
            if (effect == null || sourceLayer == null || reason == null || actionClass == null
                    || shape == null) {
                return Optional.empty();
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("effect", effect);
            summary.put("sourceLayer", sourceLayer);
            summary.put("matchedRule", matchedRule);
            summary.put("reason", reason);
            summary.put("mode", mode);
            summary.put("allowedBy", allowedBy);
            summary.put("actionClass", actionClass);
            summary.put("shape", shape);
            summary.put("reused", reused);
            return Optional.of(summary);
        } catch (Exception e) {
            return Optional.empty();
        }
    }
    private static String effectiveMode(PolicyContext context, PolicyVerdict verdict) {
        String mode = context == null ? null : context.mode();
        if (mode == null || mode.isBlank()) {
            mode = context == null ? null : context.sessionMode();
        }
        if (mode == null || mode.isBlank()) {
            mode = verdict.mode();
        }
        return mode == null || mode.isBlank()
                ? LayeredPolicyResolver.MODE_MANUAL : mode.toLowerCase(Locale.ROOT);
    }
    private static String lowercaseOrNull(String value) {
        return value == null || value.isBlank() ? null : value.toLowerCase(Locale.ROOT);
    }
    private static Set<String> keysOf(JsonNode root) {
        Set<String> keys = new HashSet<>();
        root.propertyNames().forEach(keys::add);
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
}
