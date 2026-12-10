package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.policy.CredentialUseCap;
import com.cc01cc.p.xihe.cp.policy.LimitSpec;
import com.cc01cc.p.xihe.cp.policy.ResourceGovernor;
import com.cc01cc.p.xihe.cp.policy.ResourceKey;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ProviderCredentialLeaseService {
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates;
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(5);
    /**
     * Catalog discovery leases carry the wildcard instead of a concrete model:
     * the models proxy enumerates a connection's catalog (manual models are
     * returned by the Agent from the redeemed grant), so the dispatch-time
     * model registration check does not apply.
     */
    private static final String CATALOG_WILDCARD = "*";
    private final ProviderCredentialLeaseRepository repository;
    private final ProviderConnectionRepository connectionRepository;
    private final ProviderConnectionService connectionService;
    private final ProviderCatalogService catalog;
    private final ApiInputTypeService apiTypes;
    private final ObjectMapper objectMapper;
    private final ProviderCredentialAccess credentialAccess;
    private final ProviderConnectionModelLimitRepository modelLimitRepository;
    private final ResourceGovernor governor;
    private final ProviderConnectionProfileService connectionProfiles;
    private final SecureRandom random = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    public ProviderCredentialLeaseService(
            ProviderCredentialLeaseRepository repository,
            ProviderConnectionRepository connectionRepository,
            ProviderConnectionService connectionService,
            ProviderCatalogService catalog,
            ApiInputTypeService apiTypes,
            ObjectMapper objectMapper,
            ProviderCredentialAccess credentialAccess,
            ProviderConnectionModelLimitRepository modelLimitRepository,
            ResourceGovernor governor,
            ProviderConnectionProfileService connectionProfiles) {
        this.repository = repository;
        this.connectionRepository = connectionRepository;
        this.connectionService = connectionService;
        this.catalog = catalog;
        this.apiTypes = apiTypes;
        this.objectMapper = objectMapper;
        this.credentialAccess = credentialAccess;
        this.modelLimitRepository = modelLimitRepository;
        this.governor = governor;
        this.connectionProfiles = connectionProfiles;
    }
    /** Test seam retained for callers that do not exercise connection profile overrides. */
    public ProviderCredentialLeaseService(
            ProviderCredentialLeaseRepository repository,
            ProviderConnectionRepository connectionRepository,
            ProviderConnectionService connectionService,
            ProviderCatalogService catalog,
            ApiInputTypeService apiTypes,
            ObjectMapper objectMapper,
            ProviderCredentialAccess credentialAccess,
            ProviderConnectionModelLimitRepository modelLimitRepository,
            ResourceGovernor governor) {
        this(repository, connectionRepository, connectionService, catalog, apiTypes,
                objectMapper, credentialAccess, modelLimitRepository, governor, null);
    }
    @Transactional
    public IssuedLease issue(
            String userId,
            String workspaceId,
            String sessionId,
            String runId,
            String providerConnectionId,
            String providerId,
            String model) {
        return issue(userId, workspaceId, sessionId, runId, providerConnectionId, providerId, model, null);
    }
    @Transactional
    public IssuedLease issue(
            String userId,
            String workspaceId,
            String sessionId,
            String runId,
            String providerConnectionId,
            String providerId,
            String model,
            Long expectedRevision) {
        return issue(userId, workspaceId, sessionId, runId, providerConnectionId,
                providerId, model, expectedRevision, DEFAULT_TTL);
    }
    /**
     * PLAN-0354 spec §3: callers with a shorter window (e.g. the summary hop,
     * bounded by summaryTimeoutMs ≤ 60s) pass an explicit TTL. The lease row
     * keeps its existing bindings (session/run/connection/provider/model);
     * no purpose column is added.
     */
    @Transactional
    public IssuedLease issue(
            String userId,
            String workspaceId,
            String sessionId,
            String runId,
            String providerConnectionId,
            String providerId,
            String model,
            Long expectedRevision,
            Duration ttl) {
        return issue(userId, workspaceId, sessionId, runId, providerConnectionId, providerId, model,
                expectedRevision, ttl, null, null);
    }
    /**
     * PLAN-0622 M1.4 (K3): the agent-principal overload. It is the <b>only</b> new signature —
     * every legacy overload keeps its shape and reaches this one with a null principal, which
     * routes to the untouched three-argument gate (byte-equivalent to pre-0622 behaviour).
     *
     * <p>{@code agentCap} is the principal's frozen permission cap (the Session snapshot resolved
     * through {@code AgentPrincipalService.resolveCapFor}); it only answers whether the principal
     * carries an exact {@code credential_use@credential:<id>} for this credential (task-1659: a
     * wildcard is fail-closed). The visibility conjunction is enforced in
     * {@code ProviderCredentialAccess} (K4), not here.</p>
     */
    @Transactional
    public IssuedLease issue(
            String userId,
            String workspaceId,
            String sessionId,
            String runId,
            String providerConnectionId,
            String providerId,
            String model,
            Long expectedRevision,
            Duration ttl,
            String agentPrincipalId,
            JsonNode agentCap) {
        return issue(userId, workspaceId, sessionId, runId, providerConnectionId, providerId, model,
                expectedRevision, ttl, agentPrincipalId, agentCap, null);
    }
    /**
     * PLAN-0622 D28: the admission-carrying overload. {@code admission} non-null means the chat
     * admission path already borrowed this run's governor slots on the request thread (so the
     * refusal is an HTTP 429 before the 202); the slots are therefore <b>not</b> acquired a second
     * time here — double counting would halve every configured limit. A null or non-matching
     * admission keeps the pre-D28 behaviour byte-for-byte (acquire here, in the worker thread).
     */
    @Transactional
    public IssuedLease issue(
            String userId,
            String workspaceId,
            String sessionId,
            String runId,
            String providerConnectionId,
            String providerId,
            String model,
            Long expectedRevision,
            Duration ttl,
            String agentPrincipalId,
            JsonNode agentCap,
            Admission admission) {
        ProviderConnection connection = requestTemplates.lockConnection(providerConnectionId);
        if (expectedRevision != null && connection.getRevision() != expectedRevision) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict(
                    "STALE_PROVIDER_CONNECTION", "Provider connection revision is stale");
        }
        connectionService.requireUsableForOwner(providerConnectionId, userId, workspaceId);
        if (connection.getCredentialId() == null) {
            // Credential-less providers (a local ollama endpoint, for example) create their
            // connection without a credential: ProviderConnectionService.create enforces one only
            // when the catalog declares `credential.required` (ProviderCatalogService
            // .requiresCredential). The lease token is still minted below — it is what the runtime
            // redeems — but there is no credential row to authorize; the connection gate above
            // already covered ownership, visibility and READY state.
            //
            // A required-credential provider whose link is null is a broken data invariant, not a
            // credential-less provider. Refuse it as an invalid connection instead of letting
            // CredentialNotFoundException escape as an unhandled 500.
            if (catalog.requiresCredential(connection.getProviderId())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID",
                        "Provider connection has no credential but provider '"
                                + connection.getProviderId() + "' requires one");
            }
        } else if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            // D-922: the admin-owned credential backing an INSTANCE connection is leasable by
            // any consumer bound to that connection; shape-only check, no ownership borrow.
            credentialAccess.requireUsableForSharedConnection(connection.getCredentialId());
        } else if (agentPrincipalId == null || agentPrincipalId.isBlank()) {
            credentialAccess.requireUsable(connection.getCredentialId(), userId, workspaceId);
        } else {
            String credentialId = connection.getCredentialId() == null
                    ? null : connection.getCredentialId().toString();
            credentialAccess.requireUsableForAgentPrincipal(connection.getCredentialId(), userId, workspaceId,
                    agentPrincipalId, CredentialUseCap.grants(agentCap, credentialId));
        }
        // PLAN-0485 round-4 item 4: the connection's API Type operation governs
        // lease validation instead of the presence of a runId. Chat admission
        // keeps its explicit chat gate; a Run-bound embedding lease (0416) and
        // an operation-scoped lease without a run (embedding test/RAG) both
        // validate against the connection's actual operation without a new
        // purpose column. Model applicability stays operation-aware.
        String operation = apiTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion());
        if ("chat".equals(operation) && !CATALOG_WILDCARD.equals(model)) {
            requestTemplates.requireModel(connection, model);
        }
        if (!connection.getProviderId().equals(providerId)) {
            throw new IllegalArgumentException("Provider connection does not match provider");
        }
        if (expectedRevision != null && connection.getRevision() != expectedRevision) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict(
                    "STALE_PROVIDER_CONNECTION", "Provider connection revision is stale");
        }
        // PLAN-0622 M1.5 (R2): admission happens **before** anything is persisted — a refused
        // request must not leave a lease row behind. The slot TTL is the credential lease's own
        // lifetime, so a lost terminal callback degrades to "the limit heals when the lease
        // expires" instead of a permanently exhausted ceiling (R5's documented bottom line).
        //
        // PLAN-0622 D28: when admission already borrowed the slots (request thread, so the caller
        // saw a 429 before the 202) this block is skipped — acquiring again would double count and
        // silently halve the configured ceiling.
        LimitSpec connectionLimits = limitsOf(connection);
        Duration slotTtl = ttl == null ? DEFAULT_TTL : ttl;
        if (admission == null || !admission.covers(connection.getId().toString(), providerId, model)) {
            governor.tryAcquire(ResourceKey.connection(connection.getId().toString()), connectionLimits, slotTtl);
            governor.tryAcquire(ResourceKey.model(connection.getId().toString(), providerId, model),
                    modelLimits(connection.getId(), providerId, model, connectionLimits), slotTtl);
        }
        String token = "pl_" + randomToken();
        ProviderCredentialLease lease = new ProviderCredentialLease();
        lease.setId(UUID.randomUUID());
        lease.setLeaseHash(hash(token));
        lease.setProviderConnectionId(connection.getId().toString());
        lease.setUserId(userId);
        lease.setWorkspaceId(workspaceId);
        lease.setSessionId(sessionId);
        lease.setRunId(runId);
        lease.setProviderId(providerId);
        lease.setModel(model);
        lease.setExpiresAt(Instant.now().plus(ttl == null ? DEFAULT_TTL : ttl));
        repository.save(lease);
        // D-922 (task-152 F2): explicit secret-free consumption audit for instance connections.
        connectionService.recordConsumptionAudit(connection, userId, workspaceId);
        return new IssuedLease(token, lease.getExpiresAt());
    }
    /**
     * PLAN-0622 D28: the slots one chat admission borrowed, indexed by the controller under the
     * run id. {@link #covers} answers "these slots are for exactly this connection/provider/model",
     * which keeps a stale admission (Session re-bound between admission and persist) from muting the
     * ceiling of a different key.
     */
    public record Admission(String connectionId, String providerId, String model,
                            List<ResourceGovernor.Lease> leases) {

        private static final Admission NONE = new Admission(null, null, null, List.of());

        public static Admission none() {
            return NONE;
        }

        public boolean isEmpty() {
            return leases == null || leases.isEmpty();
        }

        public boolean covers(String connection, String provider, String wantedModel) {
            return !isEmpty()
                    && java.util.Objects.equals(connectionId, connection)
                    && java.util.Objects.equals(providerId, provider)
                    && java.util.Objects.equals(model, wantedModel);
        }
    }

    /**
     * PLAN-0622 D28: borrow this run's governor slots on the request thread, <b>before</b> any row is
     * written, so an over-limit {@code POST /chat} is refused with {@code 429 RESOURCE_EXHAUSTED}
     * instead of {@code 202} followed by an asynchronous failure (verify V7 / D14).
     *
     * <p>Returns {@link Admission#none()} when the run would not borrow a slot at all (unbound
     * Session, unknown connection, provider mismatch): the caller then dispatches exactly as before
     * and the worker-thread {@code issue()} owns the acquire, so no behaviour changes on that path.
     * Persists nothing (R2: a refused request must not leave a row behind).</p>
     */
    public Admission admit(String providerConnectionId, String providerId, String model, Duration ttl) {
        if (providerConnectionId == null || providerId == null || model == null) {
            return Admission.none();
        }
        ProviderConnection connection;
        try {
            connection = connectionRepository.findById(UUID.fromString(providerConnectionId)).orElse(null);
        } catch (IllegalArgumentException notAnId) {
            return Admission.none();
        }
        if (connection == null || !providerId.equals(connection.getProviderId())) {
            return Admission.none();
        }
        Duration slotTtl = ttl == null || ttl.isNegative() || ttl.isZero() ? DEFAULT_TTL : ttl;
        LimitSpec connectionLimits = limitsOf(connection);
        List<ResourceGovernor.Lease> leases = new ArrayList<>(2);
        leases.add(governor.tryAcquire(ResourceKey.connection(connection.getId().toString()),
                connectionLimits, slotTtl));
        try {
            leases.add(governor.tryAcquire(
                    ResourceKey.model(connection.getId().toString(), providerId, model),
                    modelLimits(connection.getId(), providerId, model, connectionLimits), slotTtl));
        } catch (RuntimeException refusal) {
            // A model-slot refusal must not leak the connection slot it was paired with.
            governor.release(leases.get(0));
            throw refusal;
        }
        return new Admission(connection.getId().toString(), providerId, model, List.copyOf(leases));
    }

    /** The connection-level ceiling; model rows inherit every dimension they leave null. */
    private LimitSpec limitsOf(ProviderConnection connection) {
        return new LimitSpec(connection.getMaxInflight(), connection.getMaxQueue(),
                connection.getWindowTokenBudget(), connection.getWindowSeconds());
    }

    @Transactional
    public CredentialGrant redeem(RedeemRequest request) {
        ProviderConnection connection = requestTemplates.lockConnection(request.providerConnectionId());
        ProviderCredentialLease lease = repository.findByLeaseHash(hash(request.lease()))
                .orElseThrow(() -> new IllegalArgumentException("Provider credential lease not found"));
        Instant now = Instant.now();
        if (lease.getExpiresAt().isBefore(now) || lease.getRevokedAt() != null || lease.getRedeemedAt() != null) {
            throw new IllegalArgumentException("Provider credential lease is no longer valid");
        }
        // A lease issued for catalog discovery carries no chat run (run_id NULL), so the run
        // binding is only enforced when the lease actually belongs to a run.
        if ((lease.getRunId() != null && !lease.getRunId().equals(request.runId()))
                || !lease.getProviderConnectionId().equals(request.providerConnectionId())
                || !lease.getProviderId().equals(request.providerId())
                || !lease.getModel().equals(request.model())) {
            throw new IllegalArgumentException("Provider credential lease binding mismatch");
        }
        requestTemplates.requireVisible(connection, lease.getUserId(), lease.getWorkspaceId());
        if (connection.getRevision() != request.connectionRevision()) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict(
                    "STALE_PROVIDER_CONNECTION", "Provider credential lease revision mismatch");
        }
        if (lease.getRunId() != null && "chat".equals(
                apiTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))) {
            requestTemplates.requireModel(connection, request.model());
        }
        if (connection.getRevision() != request.connectionRevision()) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict(
                    "STALE_PROVIDER_CONNECTION", "Provider credential lease revision mismatch");
        }
        if (!connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            throw new IllegalArgumentException("Provider connection is not ready");
        }
        lease.setRedeemedAt(now);
        repository.save(lease);
        String apiKey = connection.getCredentialId() == null
                ? null
                : credentialAccess.decryptForDelivery(connection.getCredentialId());
        String routeProvider = catalog.require(connection.getProviderId())
                .path("litellmProvider").asText(connection.getProviderId());
        List<String> manualModels = parseManualModels(connection.getManualModels());
        String operation = apiTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion());
        ProviderCapabilityProfile capability = connectionProfiles == null
                ? null : connectionProfiles.capability(connection);
        boolean toolsSupported = capability != null
                ? capability.tools()
                : catalog.toolsSupported(connection.getProviderId(), connection.getApiTypeId(),
                        connection.getApiTypeVersion());
        // PLAN-0605: per-API-Type vision capability travels with the lease so the Agent
        // gate can fail closed before any transport attempt.
        boolean visionSupported = capability != null
                ? capability.vision()
                : catalog.visionSupported(connection.getProviderId(), connection.getApiTypeId(),
                        connection.getApiTypeVersion());
        Map<String, String> transportHeaders = connectionProfiles == null
                ? Map.of() : connectionProfiles.transportHeaders(connection);
        return new CredentialGrant(
                connection.getProviderId(), routeProvider, request.model(), connection.getBaseUrl(),
                apiKey, connection.getRevision(), connection.getModelDiscovery(), manualModels,
                connection.getConnectionKey(), connection.getApiTypeId(),
                connection.getApiTypeVersion(), operation, toolsSupported, visionSupported,
                transportHeaders);
    }

    /**
     * PLAN-0622 M1.5: model-level overrides inherit the connection level for every omitted
     * dimension ({@code null} = inherit). Without a matching row the connection limits apply.
     */
    private LimitSpec modelLimits(UUID connectionId, String providerId, String model, LimitSpec connectionLimits) {
        return modelLimitRepository.findByConnectionId(connectionId).stream()
                .filter(row -> providerId.equals(row.getProvider()) && model.equals(row.getModel()))
                .findFirst()
                .map(row -> new LimitSpec(
                        row.getMaxInflight() == null ? connectionLimits.maxInflight() : row.getMaxInflight(),
                        connectionLimits.maxQueue(),
                        row.getWindowTokenBudget() == null
                                ? connectionLimits.windowTokenBudget() : row.getWindowTokenBudget(),
                        row.getWindowSeconds() == null
                                ? connectionLimits.windowSeconds() : row.getWindowSeconds()))
                .orElse(connectionLimits);
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record IssuedLease(String token, Instant expiresAt) {}

    public record RedeemRequest(
            String lease,
            String runId,
            String providerConnectionId,
            String providerId,
            String model,
            long connectionRevision) {}

    public record CredentialGrant(
            String provider,
            String routeProvider,
            String model,
            String baseUrl,
            String apiKey,
            long connectionRevision,
            String modelDiscovery,
            List<String> manualModels,
            String connectionKey,
            String apiTypeId,
            int apiTypeVersion,
            String operation,
            boolean toolsSupported,
            boolean visionSupported,
            Map<String, String> transportHeaders) {

        public CredentialGrant {
            transportHeaders = transportHeaders == null ? Map.of() : Map.copyOf(transportHeaders);
        }

        public CredentialGrant(
                String provider,
                String routeProvider,
                String model,
                String baseUrl,
                String apiKey,
                long connectionRevision,
                String modelDiscovery,
                List<String> manualModels,
                String connectionKey,
                String apiTypeId,
                int apiTypeVersion,
                String operation,
                boolean toolsSupported,
                boolean visionSupported) {
            this(provider, routeProvider, model, baseUrl, apiKey, connectionRevision,
                    modelDiscovery, manualModels, connectionKey, apiTypeId, apiTypeVersion,
                    operation, toolsSupported, visionSupported, Map.of());
        }
    }

    private List<String> parseManualModels(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("Manual model list is invalid", e);
        }
    }
}
