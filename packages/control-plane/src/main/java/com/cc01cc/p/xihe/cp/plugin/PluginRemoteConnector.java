package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.ToolNameRewriter;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.io.UncheckedIOException;
import java.net.http.HttpTimeoutException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

public class PluginRemoteConnector {
    public static final int CREDENTIAL_TTL_SECONDS = 300;
    public static final String CREDENTIAL_HEADER = "Authorization";
    public static final String CREDENTIAL_SCHEME = "Bearer";
    public static final String CREDENTIAL_AUDIENCE = "plugin-connector";
    public static final String CLAIM_BINDING_ID = "binding_id";
    public static final String CLAIM_PLUGIN_ID = "plugin_id";
    public static final String CLAIM_DIGEST = "digest";
    public static final String CLAIM_SCOPE = "scope";
    public static final String CLAIM_EXP = "exp";
    public static final String CODE_TOOLS_UNAVAILABLE = "MCP_TOOLS_UNAVAILABLE";
    private final PluginConnectorResolver resolver;
    private final ToolNameRewriter names;
    public PluginRemoteConnector() {
        this(new PluginConnectorResolver(), new ToolNameRewriter());
    }
    public PluginRemoteConnector(PluginConnectorResolver resolver) {
        this(resolver, new ToolNameRewriter());
    }
    public PluginRemoteConnector(PluginConnectorResolver resolver, ToolNameRewriter names) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.names = Objects.requireNonNull(names, "names");
    }
    public CallIntent plan(Plugin plugin, PluginConnectorResolver.BindingFacts binding,
            String actor, String requestId) {
        PluginConnectorResolver.Decision decision =
                resolver.resolve(plugin, binding, actor, requestId);
        decision.requireAllowed();
        if (decision.kind() != PluginConnectorResolver.Kind.REMOTE_MCP_HTTP) {
            throw unavailable(decision);
        }
        PluginProvenance provenance = decision.provenance();
        return new CallIntent(
                provenance.bindingId(),
                provenance,
                decision.endpoint(),
                decision.namespace(),
                decision.timeoutMs(),
                decision.maxConcurrency(),
                binding.effectiveAtoms(),
                credentialRequest(provenance));
    }
    public CallRequest request(CallIntent intent, String declaredTool, JsonNode arguments) {
        Objects.requireNonNull(intent, "intent");
        return new CallRequest(intent, names.addPrefix(intent.namespace(), declaredTool), arguments);
    }
    public Outcome invoke(Transport transport, CallRequest request) {
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(request, "request");
        try {
            Outcome outcome = transport.invoke(request);
            if (outcome != null) {
                return outcome;
            }
            return Outcome.failed(new Failure(Failure.REASON_UPSTREAM_ERROR, true, null));
        } catch (RuntimeException e) {
            return Outcome.failed(Failure.ofTransport(e));
        }
    }
    public static CredentialRequest credentialRequest(PluginProvenance provenance) {
        Map<String, String> claims = new LinkedHashMap<>();
        claims.put(CLAIM_BINDING_ID, provenance.bindingId());
        claims.put(CLAIM_PLUGIN_ID, provenance.pluginId());
        claims.put(CLAIM_DIGEST, provenance.digest());
        claims.put(CLAIM_SCOPE, PluginConnectorResolver.ATOM_INVOKE);
        return new CredentialRequest(CREDENTIAL_HEADER, CREDENTIAL_SCHEME, CREDENTIAL_AUDIENCE,
                CREDENTIAL_TTL_SECONDS, claims);
    }
    private static CpApiException unavailable(PluginConnectorResolver.Decision decision) {
        String reason = decision.unavailableReason() == null
                ? PluginConnectorResolver.UNAVAILABLE_RUNNER_PENDING_M2
                : decision.unavailableReason();
        String detail = PluginConnectorResolver.UNAVAILABLE_RUNNER_PENDING_M2.equals(reason)
                ? "plugin " + decision.provenance().pluginId()
                        + " needs the local stdio runner, which is not delivered yet (M2)"
                : "plugin " + decision.provenance().pluginId() + " is unavailable: " + reason;
        Map<String, Object> extra = decision.provenance().auditFields();
        extra.put("reason", reason);
        return new CpApiException(HttpStatus.BAD_GATEWAY, CODE_TOOLS_UNAVAILABLE, detail)
                .withExtra(extra);
    }
    public record CallIntent(
            String bindingId,
            PluginProvenance provenance,
            String endpoint,
            String namespace,
            int timeoutMs,
            int maxConcurrency,
            List<String> effectiveAtoms,
            CredentialRequest credential) {
        private static final ToolNameRewriter REWRITER = new ToolNameRewriter();
        public CallIntent {
            Objects.requireNonNull(provenance, "provenance");
            endpoint = requireText(endpoint, "endpoint");
            namespace = requireText(namespace, "namespace");
            if (timeoutMs < PluginConnectorResolver.MIN_TIMEOUT_MS
                    || timeoutMs > PluginConnectorResolver.MAX_TIMEOUT_MS) {
                throw new IllegalArgumentException("timeoutMs out of range: " + timeoutMs);
            }
            if (maxConcurrency < PluginConnectorResolver.MIN_MAX_CONCURRENCY
                    || maxConcurrency > PluginConnectorResolver.MAX_MAX_CONCURRENCY) {
                throw new IllegalArgumentException(
                        "maxConcurrency out of range: " + maxConcurrency);
            }
            Objects.requireNonNull(credential, "credential");
            effectiveAtoms = effectiveAtoms == null ? List.of() : List.copyOf(effectiveAtoms);
        }
        public String toolName(String declaredTool) {
            return REWRITER.addPrefix(namespace, requireText(declaredTool, "declaredTool"));
        }
        public Map<String, Object> auditFields() {
            Map<String, Object> fields = provenance.auditFields();
            fields.put("endpointHost", hostOf(endpoint));
            fields.put("timeoutMs", timeoutMs);
            return fields;
        }
    }
    public record CallRequest(CallIntent intent, String toolName, JsonNode arguments) {
        public CallRequest {
            Objects.requireNonNull(intent, "intent");
            toolName = requireText(toolName, "toolName");
            if (!toolName.startsWith(intent.namespace() + "__")) {
                throw new IllegalArgumentException(
                        "toolName must be namespaced under " + intent.namespace());
            }
        }
    }
    public record CredentialRequest(
            String headerName,
            String scheme,
            String audience,
            int ttlSeconds,
            Map<String, String> claims) {
        public CredentialRequest {
            headerName = requireText(headerName, "headerName");
            scheme = requireText(scheme, "scheme");
            audience = requireText(audience, "audience");
            if (ttlSeconds <= 0) {
                throw new IllegalArgumentException("ttlSeconds must be positive");
            }
            Objects.requireNonNull(claims, "claims");
            claims = Collections.unmodifiableMap(new LinkedHashMap<>(claims));
        }
        public long expiresAt(long issuedAtEpochSecond) {
            return issuedAtEpochSecond + ttlSeconds;
        }
    }
    public interface Transport {
        Outcome invoke(CallRequest request);
    }
    public record Outcome(JsonNode result, Failure failure) {
        public Outcome {
            if ((result == null) == (failure == null)) {
                throw new IllegalArgumentException("exactly one of result/failure must be set");
            }
        }
        public static Outcome success(JsonNode result) {
            return new Outcome(Objects.requireNonNull(result, "result"), null);
        }
        public static Outcome failed(Failure failure) {
            return new Outcome(null, Objects.requireNonNull(failure, "failure"));
        }
        public boolean ok() {
            return failure == null;
        }
    }
    public record Failure(String reason, boolean retryable, Integer upstreamStatus) {
        public static final String REASON_AUTH_FAILED = "auth_failed";
        public static final String REASON_TIMEOUT = "timeout";
        public static final String REASON_UNREACHABLE = "unreachable";
        public static final String REASON_UPSTREAM_ERROR = "upstream_error";
        public Failure {
            reason = requireText(reason, "reason");
        }
        public static Failure ofStatus(int status) {
            if (status == 401 || status == 403) {
                return new Failure(REASON_AUTH_FAILED, false, status);
            }
            if (status == 408 || status == 504) {
                return new Failure(REASON_TIMEOUT, true, status);
            }
            return new Failure(REASON_UPSTREAM_ERROR, status >= 500, status);
        }
        public static Failure ofTransport(Throwable error) {
            Objects.requireNonNull(error, "error");
            Throwable cause = error;
            if (cause instanceof UncheckedIOException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            boolean timeout = cause instanceof HttpTimeoutException
                    || cause instanceof TimeoutException;
            return new Failure(timeout ? REASON_TIMEOUT : REASON_UNREACHABLE, true, null);
        }
        public boolean countsTowardSuspend() {
            return true;
        }
    }
    private static String hostOf(String endpoint) {
        int schemeEnd = endpoint.indexOf("://");
        int start = schemeEnd < 0 ? 0 : schemeEnd + 3;
        int pathStart = endpoint.indexOf('/', start);
        return pathStart < 0 ? endpoint.substring(start) : endpoint.substring(start, pathStart);
    }
    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
