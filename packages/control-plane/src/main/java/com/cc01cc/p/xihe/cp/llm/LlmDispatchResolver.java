package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.egress.OutboundTarget;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

/**
 * Resolves a dispatch request's identity and wire context (task-1201 run path, task-1284 lease path).
 *
 * <p>The transport slice owns only the request shape and the outbound contract. Provider binding,
 * credential redemption and apiType lookup are supplied by {@link LlmDispatchBindingPort}; this
 * class never loads provider entities or repositories.</p>
 */
@Service
public class LlmDispatchResolver {

    private static final String OPERATION_EMBEDDING = "embedding";

    private final LlmRunSnapshotPort runs;
    private final LlmDispatchBindingPort bindings;
    private final ObjectMapper mapper;
    private final OutboundUrlPolicy outboundUrlPolicy;

    public LlmDispatchResolver(LlmRunSnapshotPort runs,
                               LlmDispatchBindingPort bindings,
                               ObjectMapper mapper,
                               OutboundUrlPolicy outboundUrlPolicy) {
        this.runs = runs;
        this.bindings = bindings;
        this.mapper = mapper;
        this.outboundUrlPolicy = outboundUrlPolicy;
    }

    /** Embedding may carry both a run and its independently issued provider lease. */
    @Transactional
    public AttemptContext resolve(LlmDispatchRequest request, String expectedOperation) {
        boolean hasRun = request != null && !isBlank(request.runId());
        boolean hasLease = request != null && !isBlank(request.lease());
        if ((!hasRun && !hasLease) || (hasRun && hasLease && !OPERATION_EMBEDDING.equals(expectedOperation))) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST,
                    hasRun ? "LLM_DISPATCH_IDENTITY_AMBIGUOUS" : "LLM_DISPATCH_IDENTITY_REQUIRED",
                    hasRun ? "provide either runId or lease, not both" : "runId or lease is required");
        }
        if (isBlank(request.apiTypeId()) || request.apiTypeVersion() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "apiTypeId and apiTypeVersion are required");
        }
        if (hasLease) {
            LlmRunSnapshot run = hasRun ? findRun(request.runId()) : null;
            return resolveLease(request, expectedOperation, run);
        }
        if (request.connectionRevision() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "connectionRevision is required on the run identity path");
        }
        return resolveRun(request, expectedOperation);
    }

    private AttemptContext resolveRun(LlmDispatchRequest request, String expectedOperation) {
        LlmRunSnapshot run = findRun(request.runId());
        if (isBlank(run.providerConnectionId())) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "run has no bound provider connection");
        }
        LlmDispatchBindingPort.Binding binding =
                bindings.resolveRun(request, run, expectedOperation);
        return buildContext(run, null, binding, request, expectedOperation);
    }

    private LlmRunSnapshot findRun(String runId) {
        try {
            return runs.findById(UUID.fromString(runId))
                    .orElseThrow(() -> new LlmDispatchException(HttpStatus.NOT_FOUND,
                            "LLM_DISPATCH_RUN_NOT_FOUND", "run not found"));
        } catch (IllegalArgumentException badUuid) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_INVALID",
                    "runId is not a UUID");
        }
    }

    private AttemptContext resolveLease(LlmDispatchRequest request, String expectedOperation, LlmRunSnapshot run) {
        LlmDispatchBindingPort.LeaseBinding lease = bindings.resolveLease(request, expectedOperation, run);
        if (!request.apiTypeId().equals(lease.apiTypeId())
                || request.apiTypeVersion() != lease.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "credential lease is bound to a different API Type");
        }
        LlmDispatchBindingPort.Binding binding = lease.binding();
        LeaseIdentity identity = new LeaseIdentity(
                binding.userId(), binding.workspaceId(), binding.sessionId());
        return buildContext(run, identity, binding, request, expectedOperation);
    }

    private AttemptContext buildContext(LlmRunSnapshot run,
                                        LeaseIdentity leaseIdentity,
                                        LlmDispatchBindingPort.Binding binding,
                                        LlmDispatchRequest request,
                                        String expectedOperation) {
        Map<String, Object> definition = binding.definition();
        String operation = String.valueOf(definition.get("operation"));
        if (!expectedOperation.equals(operation)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_OPERATION_MISMATCH",
                    "apiType " + request.apiTypeId() + " is operation=" + operation
                            + ", this endpoint serves " + expectedOperation);
        }
        String shape = String.valueOf(definition.get("shape"));
        String path = String.valueOf(definition.get("path"));
        String requiredSuffix = String.valueOf(definition.get("requiredBaseSuffix"));
        LlmAuthScheme scheme;
        try {
            scheme = LlmAuthScheme.parse(String.valueOf(definition.get("authScheme")));
        } catch (IllegalArgumentException badScheme) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_AUTH_SCHEME_INVALID",
                    badScheme.getMessage());
        }
        String baseUrl = binding.baseUrl();
        if (isBlank(baseUrl) || !baseUrl.stripTrailing().endsWith(requiredSuffix)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_BASE_URL_INVALID",
                    "provider base URL does not end with " + requiredSuffix);
        }
        OutboundTarget target;
        try {
            URI endpoint = URI.create(baseUrl.stripTrailing() + endpointPath(path, requiredSuffix));
            target = outboundUrlPolicy.resolveForConnection(endpoint.toString(), "Provider endpoint");
        } catch (IllegalArgumentException invalid) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_BASE_URL_INVALID",
                    invalid.getMessage());
        }
        byte[] payload = request.bodyBytes();
        if (payload.length == 0) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_BODY_REQUIRED",
                    "rendered request body is empty");
        }
        if (OPERATION_EMBEDDING.equals(expectedOperation) && readBoolean(payload, "stream")) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_EMBED_STREAM_UNSUPPORTED",
                    "embedding requests must not set stream=true");
        }
        return new AttemptContext(run, leaseIdentity, request.apiTypeId(),
                request.apiTypeVersion(), shape, readString(payload, "model"),
                readBoolean(payload, "stream"), payload, target,
                scheme.headers(binding.apiKey()), scheme.token(),
                binding.transportHeaders(), binding.proxySelection());
    }

    private static String endpointPath(String path, String requiredSuffix) {
        if (!requiredSuffix.isBlank() && path.startsWith(requiredSuffix + "/")) {
            return path.substring(requiredSuffix.length());
        }
        return path;
    }

    private String readString(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private boolean readBoolean(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isBoolean() && value.asBoolean();
    }

    private JsonNode parseQuietly(byte[] payload) {
        try {
            return mapper.readTree(payload);
        } catch (tools.jackson.core.JacksonException notJson) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    record AttemptContext(
            LlmRunSnapshot run,
            LeaseIdentity leaseIdentity,
            String apiTypeId,
            int apiTypeVersion,
            String shape,
            String model,
            boolean stream,
            byte[] payload,
            OutboundTarget target,
            Map<String, String> authHeaders,
            String schemeToken,
            Map<String, String> transportHeaders,
            ProxySelection proxySelection) {}

    public record LeaseIdentity(String userId, String workspaceId, String sessionId) {}
}
