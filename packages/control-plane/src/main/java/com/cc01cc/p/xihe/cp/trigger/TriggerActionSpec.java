package com.cc01cc.p.xihe.cp.trigger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Closed action payloads. The subscription action is a typed object, never a script, class name or
 * arbitrary HTTP target.
 */
public final class TriggerActionSpec {

    public static final Set<String> WORKSPACE_JOB_SCOPES =
            Set.of("run", "session", "workspace");

    private static final int MAX_PROMPT = 20_000;
    private static final int MAX_COMMAND = 4_096;
    private static final int MAX_CWD = 1_024;
    private static final int MAX_ARG = 4_096;
    private static final int MAX_ARGS = 128;
    private static final long MAX_TIMEOUT_SECS = 86_400L;

    private TriggerActionSpec() {
    }

    public record WakeAgent(UUID participantId) {
    }

    public record StartAgentRun(UUID sessionId, String prompt) {
    }

    public record StartWorkspaceJob(String command, List<String> args, String cwd,
                                    Long timeoutSecs, String scope) {
    }

    public static WakeAgent wakeAgent(ObjectNode spec) {
        requireOnly(spec, Set.of("participantId"), Set.of(), "wake_agent");
        return new WakeAgent(uuid(spec, "participantId"));
    }

    public static StartAgentRun startAgentRun(ObjectNode spec) {
        requireOnly(spec, Set.of("sessionId", "prompt"), Set.of(), "start_agent_run");
        return new StartAgentRun(uuid(spec, "sessionId"), text(spec, "prompt", MAX_PROMPT));
    }

    public static StartWorkspaceJob startWorkspaceJob(ObjectNode spec) {
        requireOnly(spec, Set.of("command"),
                Set.of("args", "cwd", "timeoutSecs", "scope"), "start_workspace_job");
        String command = text(spec, "command", MAX_COMMAND);
        String cwd = optionalText(spec, "cwd", MAX_CWD);
        Long timeoutSecs = optionalLong(spec, "timeoutSecs", 1L, MAX_TIMEOUT_SECS);
        String scope = optionalText(spec, "scope", 32);
        if (scope != null) {
            scope = scope.toLowerCase(Locale.ROOT);
            if (!WORKSPACE_JOB_SCOPES.contains(scope)) {
                throw invalid("actionSpec.scope must be one of " + WORKSPACE_JOB_SCOPES);
            }
        }
        return new StartWorkspaceJob(command, optionalArgs(spec), cwd, timeoutSecs, scope);
    }

    private static List<String> optionalArgs(ObjectNode spec) {
        JsonNode value = spec.get("args");
        if (value == null) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalid("actionSpec.args must be an array");
        }
        if (value.size() > MAX_ARGS) {
            throw invalid("actionSpec.args has too many items");
        }
        List<String> args = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().length() > MAX_ARG) {
                throw invalid("actionSpec.args items must be strings within " + MAX_ARG
                        + " characters");
            }
            args.add(item.asText());
        }
        return List.copyOf(args);
    }

    private static void requireOnly(ObjectNode spec, Set<String> required, Set<String> optional,
                                    String action) {
        if (spec == null || !spec.isObject()) {
            throw invalid(action + " actionSpec must be an object");
        }
        Set<String> keys = new LinkedHashSet<>();
        spec.fieldNames().forEachRemaining(keys::add);
        Set<String> allowed = new LinkedHashSet<>(required);
        allowed.addAll(optional);
        if (!allowed.containsAll(keys)) {
            Set<String> extra = new LinkedHashSet<>(keys);
            extra.removeAll(allowed);
            throw invalid(action + " actionSpec contains unsupported keys: " + extra);
        }
        if (!keys.containsAll(required)) {
            Set<String> missing = new LinkedHashSet<>(required);
            missing.removeAll(keys);
            throw invalid(action + " actionSpec is missing keys: " + missing);
        }
    }

    private static UUID uuid(ObjectNode spec, String key) {
        String value = text(spec, key, 64);
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalidUuid) {
            throw invalid("actionSpec." + key + " must be a UUID");
        }
    }

    private static String text(ObjectNode spec, String key, int maxLength) {
        JsonNode value = spec.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()
                || value.asText().length() > maxLength) {
            throw invalid("actionSpec." + key + " must be a non-blank string within "
                    + maxLength + " characters");
        }
        return value.asText();
    }

    private static String optionalText(ObjectNode spec, String key, int maxLength) {
        JsonNode value = spec.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().length() > maxLength) {
            throw invalid("actionSpec." + key + " must be a string within " + maxLength
                    + " characters");
        }
        return value.asText().isBlank() ? null : value.asText();
    }

    private static Long optionalLong(ObjectNode spec, String key, long min, long max) {
        JsonNode value = spec.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || value.asLong() < min || value.asLong() > max) {
            throw invalid("actionSpec." + key + " must be an integer between " + min + " and "
                    + max);
        }
        return value.asLong();
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("TRIGGER_INVALID: " + message);
    }
}
