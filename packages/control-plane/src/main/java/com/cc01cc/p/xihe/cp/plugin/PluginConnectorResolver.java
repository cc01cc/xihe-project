package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

public class PluginConnectorResolver {
    public static final int DEFAULT_TIMEOUT_MS = 5000;
    public static final int MIN_TIMEOUT_MS = 1000;
    public static final int MAX_TIMEOUT_MS = 60000;
    public static final int DEFAULT_MAX_CONCURRENCY = 4;
    public static final int MIN_MAX_CONCURRENCY = 1;
    public static final int MAX_MAX_CONCURRENCY = 32;
    public static final String KIND_MCP_HTTP = "mcp-http";
    public static final String KIND_MCP_STDIO = "mcp-stdio";
    public static final int ENDPOINT_MAX_CHARS = 512;
    private static final Pattern ENDPOINT_PATTERN = Pattern.compile("^https?://\\S+$");
    public static final String STATE_PENDING = "pending";
    public static final String STATE_ENABLED = "enabled";
    public static final String STATE_DEGRADED = "degraded";
    public static final String STATE_SUSPENDED = "suspended";
    public static final String STATE_DISABLED = "disabled";
    public static final String ATOM_INVOKE = "plugin:invoke";
    public static final String NAMESPACE_PREFIX = "plugin_";
    public static final int NAMESPACE_ID_MAX_CHARS = 48;
    private static final Pattern NAMESPACE_UNSAFE = Pattern.compile("[^a-z0-9_-]");
    public static final String UNAVAILABLE_RUNNER_PENDING_M2 = "runner_pending_m2";
    private final boolean runnerAvailable;
    public PluginConnectorResolver() {
        this(false);
    }
    public PluginConnectorResolver(boolean runnerAvailable) {
        this.runnerAvailable = runnerAvailable;
    }
    public record BindingFacts(
            String bindingId,
            String pluginId,
            String digest,
            String state,
            String workspaceId,
            List<String> effectiveAtoms) {
        public BindingFacts {
            bindingId = requireText(bindingId, "bindingId");
            pluginId = requireText(pluginId, "pluginId");
            digest = requireText(digest, "digest");
            state = requireText(state, "state");
            workspaceId = workspaceId == null ? "" : workspaceId;
            effectiveAtoms = effectiveAtoms == null ? List.of() : List.copyOf(effectiveAtoms);
        }
        public boolean callableState() {
            return STATE_ENABLED.equals(state) || STATE_DEGRADED.equals(state);
        }
        public boolean grantsInvoke() {
            return effectiveAtoms.contains(ATOM_INVOKE);
        }
    }
    public enum Kind {
        REMOTE_MCP_HTTP,
        LOCAL_STDIO_RUNNER,
        UNAVAILABLE,
        DENIED
    }
    public record Decision(
            Kind kind,
            PluginProvenance provenance,
            String endpoint,
            String command,
            String namespace,
            int timeoutMs,
            int maxConcurrency,
            PluginProvenance.Denial denial,
            String unavailableReason) {
        public Decision {
            Objects.requireNonNull(kind, "kind");
        }
        static Decision remote(PluginProvenance provenance, String endpoint, String namespace,
                int timeoutMs, int maxConcurrency) {
            return new Decision(Kind.REMOTE_MCP_HTTP, provenance, endpoint, null, namespace,
                    timeoutMs, maxConcurrency, null, null);
        }
        static Decision localRunner(PluginProvenance provenance, String command, String namespace,
                int timeoutMs, int maxConcurrency) {
            return new Decision(Kind.LOCAL_STDIO_RUNNER, provenance, null, command, namespace,
                    timeoutMs, maxConcurrency, null, null);
        }
        static Decision unavailable(PluginProvenance provenance, String namespace, String reason,
                int timeoutMs, int maxConcurrency) {
            return new Decision(Kind.UNAVAILABLE, provenance, null, null, namespace,
                    timeoutMs, maxConcurrency, null, reason);
        }
        static Decision denied(PluginProvenance provenance, PluginProvenance.Denial denial) {
            return new Decision(Kind.DENIED, provenance, null, null, null, 0, 0, denial, null);
        }
        public boolean allowed() {
            return kind == Kind.REMOTE_MCP_HTTP || kind == Kind.LOCAL_STDIO_RUNNER;
        }
        public Decision requireAllowed() {
            if (denial != null) {
                throw denial.toException();
            }
            return this;
        }
    }
    public Decision resolve(Plugin plugin, BindingFacts binding, String actor, String requestId) {
        Objects.requireNonNull(binding, "binding");
        if (plugin == null) {
            return Decision.denied(null, pluginMissing(binding));
        }
        PluginProvenance provenance =
                PluginProvenance.of(plugin, binding.bindingId(), actor, requestId);
        if (!binding.digest().equals(plugin.getDigest())) {
            return Decision.denied(provenance, pluginMissing(binding));
        }
        if (!Plugin.STATE_ENABLED.equals(plugin.getState())) {
            return Decision.denied(provenance, provenance.deny(
                    PluginProvenance.DenialCode.PLUGIN_BINDING_INACTIVE,
                    "plugin " + plugin.getId() + " is " + plugin.getState()));
        }
        if (!binding.callableState()) {
            return Decision.denied(provenance, provenance.deny(
                    PluginProvenance.DenialCode.PLUGIN_BINDING_INACTIVE,
                    "binding is " + binding.state()));
        }
        if (!binding.grantsInvoke()) {
            return Decision.denied(provenance, provenance.deny(
                    PluginProvenance.DenialCode.PLUGIN_GRANT_DENIED,
                    ATOM_INVOKE + " is not granted to this binding"));
        }
        JsonNode manifest = plugin.getManifest();
        Limits limits = limits(manifest);
        String namespace = namespace(plugin.getId());
        JsonNode runtime = manifest == null ? null : manifest.path("runtime");
        String kind = runtime != null && runtime.isObject() ? runtime.path("kind").asText("") : "";
        if (KIND_MCP_HTTP.equals(kind)) {
            String endpoint = runtime.path("endpoint").asText("");
            if (!validEndpoint(endpoint)) {
                return Decision.denied(provenance, provenance.deny(
                        PluginProvenance.DenialCode.PLUGIN_MANIFEST_INVALID,
                        "runtime.endpoint must be an http(s) URL of at most "
                                + ENDPOINT_MAX_CHARS + " characters"));
            }
            return Decision.remote(provenance, endpoint, namespace,
                    limits.timeoutMs(), limits.maxConcurrency());
        }
        if (KIND_MCP_STDIO.equals(kind)) {
            String command = runtime.path("command").asText("");
            if (command.isBlank()) {
                return Decision.denied(provenance, provenance.deny(
                        PluginProvenance.DenialCode.PLUGIN_MANIFEST_INVALID,
                        "runtime.command is required for " + KIND_MCP_STDIO));
            }
            if (!runnerAvailable) {
                return Decision.unavailable(provenance, namespace, UNAVAILABLE_RUNNER_PENDING_M2,
                        limits.timeoutMs(), limits.maxConcurrency());
            }
            return Decision.localRunner(provenance, command, namespace,
                    limits.timeoutMs(), limits.maxConcurrency());
        }
        return Decision.denied(provenance, provenance.deny(
                PluginProvenance.DenialCode.PLUGIN_MANIFEST_INVALID,
                "runtime.kind must be " + KIND_MCP_HTTP + " or " + KIND_MCP_STDIO));
    }
    public static Limits limits(JsonNode manifest) {
        JsonNode node = manifest == null ? null : manifest.path("limits");
        int timeoutMs = clamp(
                node != null && node.isObject() ? node.path("timeoutMs").asInt(DEFAULT_TIMEOUT_MS)
                        : DEFAULT_TIMEOUT_MS,
                MIN_TIMEOUT_MS, MAX_TIMEOUT_MS);
        int maxConcurrency = clamp(
                node != null && node.isObject()
                        ? node.path("maxConcurrency").asInt(DEFAULT_MAX_CONCURRENCY)
                        : DEFAULT_MAX_CONCURRENCY,
                MIN_MAX_CONCURRENCY, MAX_MAX_CONCURRENCY);
        return new Limits(timeoutMs, maxConcurrency);
    }
    public record Limits(int timeoutMs, int maxConcurrency) {
    }
    public static String namespace(String pluginId) {
        String raw = pluginId == null ? "" : pluginId.toLowerCase(Locale.ROOT);
        String normalized = NAMESPACE_UNSAFE.matcher(raw).replaceAll("_");
        if (normalized.length() > NAMESPACE_ID_MAX_CHARS) {
            normalized = normalized.substring(0, NAMESPACE_ID_MAX_CHARS);
        }
        return NAMESPACE_PREFIX + normalized;
    }
    public static boolean validEndpoint(String endpoint) {
        return endpoint != null
                && !endpoint.isEmpty()
                && endpoint.length() <= ENDPOINT_MAX_CHARS
                && ENDPOINT_PATTERN.matcher(endpoint).matches();
    }
    private static PluginProvenance.Denial pluginMissing(BindingFacts binding) {
        return new PluginProvenance.Denial(
                PluginProvenance.DenialCode.PLUGIN_NOT_FOUND.status(),
                PluginProvenance.DenialCode.PLUGIN_NOT_FOUND.name(),
                "plugin " + binding.pluginId() + " is not installed at digest " + binding.digest(),
                Map.of(
                        "pluginId", binding.pluginId(),
                        "bindingId", binding.bindingId(),
                        "digest", binding.digest()));
    }
    private static int clamp(int value, int min, int max) {
        return Math.min(max, Math.max(min, value));
    }
    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
