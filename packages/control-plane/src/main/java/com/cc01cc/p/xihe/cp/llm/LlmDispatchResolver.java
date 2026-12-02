package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.egress.OutboundTarget;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.ProviderCredentialLeaseRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * Resolves a dispatch request's identity and wire context (task-1201 run path, task-1284 lease path).
 *
 * <p>Split out of {@link LlmDispatcher} to keep that class under the Checkstyle {@code FileLength}
 * ceiling (500). The transport/retry loop stays in the dispatcher; this class owns only "who is the
 * caller, which connection/apiType, and is the body legal for this endpoint".</p>
 */
@Service
public class LlmDispatchResolver {

    private static final String OPERATION_EMBEDDING = "embedding";

    private final ChatRunRepository chatRuns;
    private final ProviderConnectionService connections;
    private final ProviderCredentialAccess credentials;
    private final ProviderCredentialLeaseService leases;
    private final ProviderCredentialLeaseRepository leaseRepository;
    private final ApiInputTypeService apiTypes;
    private final ObjectMapper mapper;
    private final OutboundUrlPolicy outboundUrlPolicy;

    public LlmDispatchResolver(ChatRunRepository chatRuns,
                               ProviderConnectionService connections,
                               ProviderCredentialAccess credentials,
                               ProviderCredentialLeaseService leases,
                               ProviderCredentialLeaseRepository leaseRepository,
                               ApiInputTypeService apiTypes,
                               ObjectMapper mapper,
                               OutboundUrlPolicy outboundUrlPolicy) {
        this.chatRuns = chatRuns;
        this.connections = connections;
        this.credentials = credentials;
        this.leases = leases;
        this.leaseRepository = leaseRepository;
        this.apiTypes = apiTypes;
        this.mapper = mapper;
        this.outboundUrlPolicy = outboundUrlPolicy;
    }

    /** Identity is exactly one of runId (chat) or lease (judge/probe); both or neither is a 400. */
    @Transactional
    public AttemptContext resolve(LlmDispatchRequest request, String expectedOperation) {
        boolean hasRun = request != null && !isBlank(request.runId());
        boolean hasLease = request != null && !isBlank(request.lease());
        if (hasRun == hasLease) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST,
                    hasRun ? "LLM_DISPATCH_IDENTITY_AMBIGUOUS" : "LLM_DISPATCH_IDENTITY_REQUIRED",
                    hasRun ? "provide either runId or lease, not both" : "runId or lease is required");
        }
        if (isBlank(request.apiTypeId()) || request.apiTypeVersion() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "apiTypeId and apiTypeVersion are required");
        }
        if (hasLease) {
            return resolveLease(request, expectedOperation);
        }
        if (request.connectionRevision() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "connectionRevision is required on the run identity path");
        }
        return resolveRun(request, expectedOperation);
    }

    /** Run-identity path (task-1201), unchanged in semantics. */
    private AttemptContext resolveRun(LlmDispatchRequest request,
                                                    String expectedOperation) {
        ChatRun run;
        try {
            run = chatRuns.findById(UUID.fromString(request.runId()))
                    .orElseThrow(() -> new LlmDispatchException(HttpStatus.NOT_FOUND,
                            "LLM_DISPATCH_RUN_NOT_FOUND", "run not found"));
        } catch (IllegalArgumentException badUuid) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_INVALID",
                    "runId is not a UUID");
        }
        if (isBlank(run.getProviderConnectionId())) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "run has no bound provider connection");
        }
        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    run.getProviderConnectionId(), run.getUserId(), run.getWorkspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }
        long revision = request.connectionRevision();
        if ((run.getConnectionRevision() != null && run.getConnectionRevision() != revision)
                || connection.getRevision() != revision) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "STALE_PROVIDER_CONNECTION",
                    "provider connection revision mismatch");
        }
        if (!request.apiTypeId().equals(connection.getApiTypeId())
                || connection.getApiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "provider connection is bound to a different API Type");
        }
        String apiKey = connection.getCredentialId() == null
                ? null
                : credentials.decryptForDelivery(connection.getCredentialId());
        return buildContext(run, null, connection, apiKey, request, expectedOperation);
    }

    /**
     * Connection-scoped lease path (task-1284): the judge and the template probe hold no chat run.
     *
     * <p>The lease is validated and consumed through {@code ProviderCredentialLeaseService.redeem},
     * the same gate the Agent used before — one credential/lease resolver, not a second one. The
     * connection binding (id/provider/model/revision) is read from the lease, so the caller need not
     * resend it. A run-scoped lease is refused here instead of silently degrading into the run path.</p>
     */
    private AttemptContext resolveLease(LlmDispatchRequest request,
                                                      String expectedOperation) {
        ProviderCredentialLease lease = leaseRepository.findByLeaseHash(leaseHash(request.lease()))
                .orElseThrow(() -> new LlmDispatchException(HttpStatus.CONFLICT,
                        "PROVIDER_CREDENTIAL_LEASE_INVALID", "credential lease not found"));
        if (lease.getRunId() != null) {
            // A run-scoped lease belongs to the run path; accepting it here would let a run identity
            // borrow the connection path and skip the run binding checks.
            throw new LlmDispatchException(HttpStatus.CONFLICT, "LEASE_IDENTITY_MISMATCH",
                    "a run-scoped lease must use the runId identity path");
        }
        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    lease.getProviderConnectionId(), lease.getUserId(), lease.getWorkspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }
        long revision = request.connectionRevision() != null
                ? request.connectionRevision()
                : connection.getRevision();
        ProviderCredentialLeaseService.CredentialGrant grant;
        try {
            grant = leases.redeem(new ProviderCredentialLeaseService.RedeemRequest(
                    request.lease(), null, lease.getProviderConnectionId(),
                    lease.getProviderId(), lease.getModel(), revision));
        } catch (CpApiException conflict) {
            throw new LlmDispatchException(conflict.getStatus(), conflict.getCode(), conflict.getMessage());
        } catch (IllegalArgumentException rejected) {
            throw new LlmDispatchException(HttpStatus.CONFLICT,
                    "PROVIDER_CREDENTIAL_LEASE_INVALID", rejected.getMessage());
        }
        if (!request.apiTypeId().equals(grant.apiTypeId())
                || grant.apiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "credential lease is bound to a different API Type");
        }
        LeaseIdentity identity = new LeaseIdentity(
                lease.getUserId(), lease.getWorkspaceId(), lease.getSessionId());
        return buildContext(null, identity, connection, grant.apiKey(), request, expectedOperation);
    }

    /** Shared tail of both identity paths: registry lookup + wire-shape/auth/body checks. */
    private AttemptContext buildContext(ChatRun run,
                                                      LeaseIdentity leaseIdentity,
                                                      ProviderConnection connection, String apiKey,
                                                      LlmDispatchRequest request,
                                                      String expectedOperation) {
        Map<String, Object> definition = apiTypes.require(request.apiTypeId(), request.apiTypeVersion());
        // The endpoint chooses the wire family; the registry is the authority on the apiType. A chat
        // apiType must not be sent to /embed and vice versa, otherwise a caller could push an
        // embedding body at a chat endpoint and get a relayed 4xx counted as embedding usage.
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
        String baseUrl = connection.getBaseUrl();
        if (isBlank(baseUrl) || !baseUrl.stripTrailing().endsWith(requiredSuffix)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_BASE_URL_INVALID",
                    "provider base URL does not end with " + requiredSuffix);
        }
        OutboundTarget target;
        try {
            // Resolve the final endpoint once. The same address set is carried
            // into every retry so the transport cannot be rebound by DNS.
            URI endpoint = URI.create(
                    baseUrl.stripTrailing() + endpointPath(path, requiredSuffix));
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
            // The embedding family has no streamShape; relaying a half-body as a complete vector
            // response would be worse than refusing it.
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_EMBED_STREAM_UNSUPPORTED",
                    "embedding requests must not set stream=true");
        }
        return new AttemptContext(run, leaseIdentity, request.apiTypeId(),
                request.apiTypeVersion(), shape, readString(payload, "model"),
                readBoolean(payload, "stream"), payload,
                target,
                scheme.headers(apiKey), scheme.token());
    }

    /**
     * API Type paths are written from the public host. Some families (DashScope
     * multimodal embedding) repeat the version prefix that is already part of the
     * connection base URL; append only the suffix-relative remainder so CP does
     * not produce {@code /api/v1/api/v1/...}.
     */
    private static String endpointPath(String path, String requiredSuffix) {
        if (!requiredSuffix.isBlank() && path.startsWith(requiredSuffix + "/")) {
            return path.substring(requiredSuffix.length());
        }
        return path;
    }

    /** Mirrors ProviderCredentialLeaseService: sha256(token) as url-safe base64 without padding. */
    private static String leaseHash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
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
        } catch (IOException notJson) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }


    /**
     * Everything one dispatch needs, resolved once and reused by every attempt. Exactly one of
     * {@code run} (chat) or {@code leaseIdentity} (judge/probe) is non-null; the recorder picks the
     * usage/audit sink from whichever one is present.
     */
    record AttemptContext(
            ChatRun run,
            LeaseIdentity leaseIdentity,
            String apiTypeId,
            int apiTypeVersion,
            String shape,
            String model,
            boolean stream,
            byte[] payload,
            OutboundTarget target,
            Map<String, String> authHeaders,
            String schemeToken) {}

    /** Owner context of a connection-scoped lease; {@code sessionId} may be null for the probe. */
    record LeaseIdentity(String userId, String workspaceId, String sessionId) {}
}
