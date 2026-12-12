package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public final class ContextPolicyValidator {
    public static final Set<String> MEMORY_TYPES = Set.of("profile", "fact");
    public static final String WRITE_MODE_OFF = "off";
    public static final String WRITE_MODE_TOOL = "tool";
    public static final String WRITE_MODE_JUDGE_RESERVED = "judge";
    public static final String PASSIVE_OFF = "off";
    public static final String PASSIVE_SUMMARY = "summary";
    public static final String PASSIVE_JUDGE = "judge";
    public static final String DERIVED_RUN_TOOL_MODE_KEY = "derivedRunToolMode";
    public static final String DERIVED_RUN_TOOL_MODE_NONE = "none";
    public static final String DERIVED_RUN_TOOL_MODE_WORKSPACE = "workspace";
    public static final Set<String> DERIVED_RUN_TOOL_MODES =
            Set.of(DERIVED_RUN_TOOL_MODE_NONE, DERIVED_RUN_TOOL_MODE_WORKSPACE);
    private static final Set<String> ALLOWED_TOP_LEVEL_KEYS =
            Set.of("memory", DERIVED_RUN_TOOL_MODE_KEY);
    private static final Set<String> ALLOWED_MEMORY_KEYS =
            Set.of("enabled", "writeMode", "types", "passive");
    private static final Set<String> ALLOWED_WRITE_MODES = Set.of(WRITE_MODE_OFF, WRITE_MODE_TOOL);
    private static final Set<String> ALLOWED_PASSIVE_MODES =
            Set.of(PASSIVE_OFF, PASSIVE_SUMMARY, PASSIVE_JUDGE);
    private ContextPolicyValidator() {}
    public static JsonNode validate(JsonNode policy) {
        if (policy == null || policy.isNull()) {
            return null;
        }
        if (!policy.isObject()) {
            throw invalid("contextPolicy must be an object with a memory section, or null");
        }
        rejectUnknownKeys(policy, ALLOWED_TOP_LEVEL_KEYS,
                "contextPolicy accepts only the memory section and " + DERIVED_RUN_TOOL_MODE_KEY);
        JsonNode derivedToolMode = policy.get(DERIVED_RUN_TOOL_MODE_KEY);
        if (derivedToolMode != null) {
            if (!derivedToolMode.isTextual()) {
                throw invalid("contextPolicy." + DERIVED_RUN_TOOL_MODE_KEY
                        + " must be \"" + DERIVED_RUN_TOOL_MODE_NONE + "\" or \""
                        + DERIVED_RUN_TOOL_MODE_WORKSPACE + "\"");
            }
            String mode = derivedToolMode.asText().trim();
            if (!DERIVED_RUN_TOOL_MODES.contains(mode)) {
                throw invalid("contextPolicy." + DERIVED_RUN_TOOL_MODE_KEY + " must be \""
                        + DERIVED_RUN_TOOL_MODE_NONE + "\" or \"" + DERIVED_RUN_TOOL_MODE_WORKSPACE
                        + "\"; got \"" + derivedToolMode.asText() + "\" (the value decides the tool"
                        + " surface of a delegation-derived run and is handed over verbatim)");
            }
        }
        JsonNode memory = policy.get("memory");
        if (memory == null) {
            return policy.deepCopy();
        }
        if (!memory.isObject()) {
            throw invalid("contextPolicy.memory must be an object with enabled/writeMode/types/passive");
        }
        rejectUnknownKeys(memory, ALLOWED_MEMORY_KEYS,
                "contextPolicy.memory accepts only enabled, writeMode, types and passive");
        JsonNode enabled = memory.get("enabled");
        if (enabled != null && !enabled.isBoolean()) {
            throw invalid("contextPolicy.memory.enabled must be a boolean (default false)");
        }
        JsonNode writeMode = memory.get("writeMode");
        if (writeMode != null) {
            if (!writeMode.isTextual()) {
                throw invalid("contextPolicy.memory.writeMode must be \"off\" or \"tool\"");
            }
            String mode = writeMode.asText();
            if (WRITE_MODE_JUDGE_RESERVED.equals(mode)) {
                throw invalid("writeMode judge is not implemented in v1 (planned for M2)");
            }
            if (!ALLOWED_WRITE_MODES.contains(mode)) {
                throw invalid("contextPolicy.memory.writeMode must be \"off\" or \"tool\"; "
                        + "\"judge\" is reserved for M2");
            }
        }
        JsonNode types = memory.get("types");
        if (types != null) {
            if (!types.isArray()) {
                throw invalid("contextPolicy.memory.types must be an array of \"profile\"|\"fact\"");
            }
            List<String> rejected = new ArrayList<>();
            for (JsonNode entry : types) {
                if (!entry.isTextual() || !MEMORY_TYPES.contains(entry.asText())) {
                    rejected.add(entry.isTextual() ? "\"" + entry.asText() + "\"" : entry.toString());
                }
            }
            if (!rejected.isEmpty()) {
                throw invalid("contextPolicy.memory.types may only contain \"profile\" and \"fact\"; "
                        + "rejected: " + String.join(", ", rejected));
            }
        }
        JsonNode passive = memory.get("passive");
        if (passive != null) {
            if (!passive.isTextual() || !ALLOWED_PASSIVE_MODES.contains(passive.asText())) {
                throw invalid("contextPolicy.memory.passive must be \"off\", \"summary\" or \"judge\"");
            }
        }
        return policy.deepCopy();
    }
    private static void rejectUnknownKeys(JsonNode node, Set<String> allowed, String detail) {
        List<String> unknown = new ArrayList<>();
        Iterator<String> names = node.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                unknown.add(name);
            }
        }
        if (!unknown.isEmpty()) {
            throw invalid(detail + "; unknown key(s): " + String.join(", ", unknown)
                    + "; allowed: " + String.join(", ", allowed.stream().sorted().toList()));
        }
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
