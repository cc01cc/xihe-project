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
            if (catalog.requiresCredential(connection.getProviderId())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID",
                        "Provider connection has no credential but provider '"
                                + connection.getProviderId() + "' requires one");
            }
        } else if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            credentialAccess.requireUsableForSharedConnection(connection.getCredentialId());
        } else if (agentPrincipalId == null || agentPrincipalId.isBlank()) {
            credentialAccess.requireUsable(connection.getCredentialId(), userId, workspaceId);
        } else {
            String credentialId = connection.getCredentialId() == null
                    ? null : connection.getCredentialId().toString();
            credentialAccess.requireUsableForAgentPrincipal(connection.getCredentialId(), userId, workspaceId,
                    agentPrincipalId, CredentialUseCap.grants(agentCap, credentialId));
        }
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
        connectionService.recordConsumptionAudit(connection, userId, workspaceId);
        return new IssuedLease(token, lease.getExpiresAt());
    }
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
            governor.release(leases.get(0));
            throw refusal;
        }
        return new Admission(connection.getId().toString(), providerId, model, List.copyOf(leases));
    }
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
