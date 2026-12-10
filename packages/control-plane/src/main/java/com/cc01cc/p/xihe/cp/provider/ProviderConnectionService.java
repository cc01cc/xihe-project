package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpResponse;
import com.cc01cc.p.xihe.cp.egress.OutboundTarget;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionAudit;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionAuditRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import com.cc01cc.p.xihe.cp.policy.LimitSpec;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class ProviderConnectionService {

    private static final Logger logger = LoggerFactory.getLogger(ProviderConnectionService.class);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private static final Pattern CONNECTION_KEY_PATTERN =
            Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final int MODEL_DISCOVERY_URL_MAX_LENGTH = 2048;
    /** PLAN-0563: display names are short, single-line labels. */
    private static final int LABEL_MAX_CODE_POINTS = 40;

    private final ProviderConnectionRepository repository;
    private final ProviderConnectionAuditRepository auditRepository;
    private final com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository leaseRepository;
    private final ProviderCatalogService catalog;
    private final ApiInputTypeService apiTypes;
    private final com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService;
    private final ProviderCredentialAccess credentialAccess;
    private final ObjectMapper objectMapper;
    private final com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates;
    // ConfigService field-injects ProviderConnectionService, so a constructor
    // dependency here would be an unresolvable cycle; ObjectProvider defers the
    // resolution to first use (same pattern as ApiRequestTemplateService in
    // ConfigService).
    private final org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.config.ConfigService> configService;
    private final com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository modelLimitRepository;
    private final RequesterAuthority requesterAuthority;
    private final InstanceIdentityService instanceIdentity;
    private final OutboundUrlPolicy outboundUrlPolicy;
    private final OutboundHttpExecutor httpExecutor;
    private final ProviderConnectionProfileService connectionProfiles;
    private final ProxyPolicyService proxyPolicies;

    public ProviderConnectionService(
            ProviderConnectionRepository repository,
            ProviderConnectionAuditRepository auditRepository,
            com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository leaseRepository,
            ProviderCatalogService catalog,
            ApiInputTypeService apiTypes,
            com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService,
            ProviderCredentialAccess credentialAccess,
            ObjectMapper objectMapper,
            com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates,
            org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.config.ConfigService> configService,
            com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository modelLimitRepository,
            RequesterAuthority requesterAuthority,
            InstanceIdentityService instanceIdentity,
            OutboundUrlPolicy outboundUrlPolicy,
            OutboundHttpExecutor httpExecutor,
            ProviderConnectionProfileService connectionProfiles,
            ProxyPolicyService proxyPolicies) {
        this.repository = repository;
        this.auditRepository = auditRepository;
        this.leaseRepository = leaseRepository;
        this.catalog = catalog;
        this.apiTypes = apiTypes;
        this.credentialService = credentialService;
        this.credentialAccess = credentialAccess;
        this.objectMapper = objectMapper;
        this.requestTemplates = requestTemplates;
        this.configService = configService;
        this.modelLimitRepository = modelLimitRepository;
        this.requesterAuthority = requesterAuthority;
        this.instanceIdentity = instanceIdentity;
        this.outboundUrlPolicy = outboundUrlPolicy;
        this.httpExecutor = httpExecutor;
        this.connectionProfiles = connectionProfiles;
        this.proxyPolicies = proxyPolicies;
    }

    @Transactional(readOnly = true)
    public List<ProviderConnectionView> listVisible() {
        return listVisibleEntities().stream().map(this::toView).toList();
    }

    @Transactional(readOnly = true)
    public List<ProviderConnection> listVisibleEntities() {
        String userId = requireUserId();
        List<ProviderConnection> connections = new ArrayList<>();
        connections.addAll(repository.findByOwnerTypeAndOwnerId(ProviderConnection.OWNER_USER, userId));
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId != null && !workspaceId.isBlank()) {
            connections.addAll(repository.findByOwnerTypeAndOwnerId(
                    ProviderConnection.OWNER_WORKSPACE, workspaceId));
        }
        // D-922: INSTANCE rows are visible only to cap:instance:admin; runtime resolution still
        // consumes them for every consumer through the profile chain.
        if (isInstanceAdmin()) {
            connections.addAll(repository.findByOwnerTypeAndOwnerId(
                    ProviderConnection.OWNER_INSTANCE, instanceIdentity.ownerId()));
        }
        return connections;
    }

    /** Bounded config export projection; plaintext is populated only on the audited admin path. */
    public record ConfigExportView(UUID id, String providerId, String label, String ownerType,
                                   String ownerId, String baseUrl, String status, boolean enabled,
                                   String connectionKey, String apiTypeId, int apiTypeVersion,
                                   String modelDiscovery, String manualModels, String apiKey) {}

    /**
     * PLAN-0470: ConfigService consumes a provider-owned export projection, not
     * ProviderConnection entities. Credential plaintext is materialized only
     * when the caller's already-authorized export explicitly requests secrets.
     */
    @Transactional(readOnly = true)
    public List<ConfigExportView> listForConfigExport(boolean includeSecrets) {
        return repository.findAll().stream()
                .map(connection -> new ConfigExportView(
                        connection.getId(), connection.getProviderId(), connection.getLabel(),
                        connection.getOwnerType(), connection.getOwnerId(), connection.getBaseUrl(),
                        connection.getStatus(), connection.isEnabled(), connection.getConnectionKey(),
                        connection.getApiTypeId(), connection.getApiTypeVersion(),
                        connection.getModelDiscovery(), connection.getManualModels(),
                        includeSecrets && connection.getCredentialId() != null
                                ? credentialAccess.decryptForDelivery(connection.getCredentialId())
                                : null))
                .toList();
    }

    /** PLAN-0470: connection count for the config export audit record. */
    @Transactional(readOnly = true)
    public long countForConfigExport() {
        return repository.count();
    }

    /**
     * PLAN-0504: ready connection lookup by logical key, consumed by the
     * model-config profile write validation and profile resolution (the
     * connection is identified by owner scope + provider + connectionKey; V57
     * unique constraint). Returns empty unless the connection is enabled and
     * READY.
     */
    @Transactional(readOnly = true)
    public Optional<ProviderConnection> findReadyByKey(String ownerType, String ownerId,
                                                       String provider, String connectionKey) {
        return repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ownerType, ownerId, provider, connectionKey)
                .filter(connection -> connection.isEnabled()
                        && ProviderConnection.STATUS_READY.equals(connection.getStatus()));
    }

    /**
     * D-922 / task-152: profile connection resolution. The connection belongs to the layer that
     * supplied the profile (workspace profile -> WORKSPACE, user or instance profile -> the
     * consuming user's USER scope per T1.5); a missing layer connection falls through to the
     * INSTANCE shared connection as the last resort. It never searches the other personal or
     * workspace layer (that would be the BL-581 divergence).
     */
    @Transactional(readOnly = true)
    public Optional<ProviderConnection> findReadyForProfileScope(
            String profileScope, String userId, String workspaceId,
            String provider, String connectionKey) {
        Optional<ProviderConnection> own = Optional.empty();
        // PLAN-0766 (task-158 contract): a workspace-default profile owns its connection in the
        // current WORKSPACE layer; only a missing workspace connection falls through to INSTANCE.
        if (("workspace".equals(profileScope) || "workspace-default".equals(profileScope))
                && workspaceId != null && !workspaceId.isBlank()) {
            own = findReadyByKey(ProviderConnection.OWNER_WORKSPACE, workspaceId, provider, connectionKey);
        } else if (("user".equals(profileScope) || "instance".equals(profileScope))
                && userId != null && !userId.isBlank()) {
            own = findReadyByKey(ProviderConnection.OWNER_USER, userId, provider, connectionKey);
        }
        if (own.isPresent()) {
            return own;
        }
        return findReadyByKey(ProviderConnection.OWNER_INSTANCE,
                instanceIdentity.ownerId(), provider, connectionKey);
    }

    @Transactional
    public ProviderConnection create(ConnectionInput input) {
        return create(input, null, null);
    }

    @Transactional
    public ProviderConnection create(ConnectionInput input, String apiTypeId, Integer apiTypeVersion) {
        String userId = requireUserId();
        String scope = normalizeScope(input.scope());
        String ownerId = resolveOwnerId(scope, userId);
        String connectionKey = requireConnectionKey(input.connectionKey());
        ProviderCatalogService.ApiTypeRef defaultType = catalog.defaultApiType(input.providerId());
        if (apiTypeId != null && apiTypeVersion != null) {
            catalog.supportedPair(input.providerId(), apiTypeId, apiTypeVersion);
            defaultType = new ProviderCatalogService.ApiTypeRef(apiTypeId, apiTypeVersion, apiTypes.operation(apiTypeId, apiTypeVersion));
        }
        JsonNode pair = catalog.supportedPair(input.providerId(), defaultType.apiTypeId(), defaultType.version());
        String baseUrl = normalizeBaseUrl(input.baseUrl(), pair);
        validateBaseUrl(baseUrl, defaultType.apiTypeId(), defaultType.version());
        String apiKey = blankToNull(input.apiKey());
        String credentialId = blankToNull(input.credentialId());
        if (apiKey != null && credentialId != null) {
            throw new IllegalArgumentException("apiKey and credentialId are mutually exclusive");
        }
        if (catalog.requiresCredential(input.providerId()) && apiKey == null && credentialId == null) {
            throw new IllegalArgumentException("Provider requires an API key");
        }
        if (repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                scope, ownerId, input.providerId(), connectionKey).isPresent()) {
            throw new KeyConflictException("A connection already exists for this provider, key and scope");
        }
        String label = requireLabel(input.label());
        // Validate data fields before the uniqueness pre-check so an invalid
        // request still reports its field error rather than a conflict.
        String modelDiscovery = requireModelDiscovery(
                input.modelDiscovery() == null || input.modelDiscovery().isBlank()
                ? pair.path("modelDiscovery").asText("remote-models")
                : input.modelDiscovery());
        String modelDiscoveryUrl = null;
        String modelDiscoveryUrlIgnoredReason = null;
        if (input.modelDiscoveryUrl() != null && !input.modelDiscoveryUrl().isBlank()) {
            if (ModelDiscoveryProfile.parse(modelDiscovery).usesDiscoveryUrl()) {
                modelDiscoveryUrl = requireModelDiscoveryUrl(input.modelDiscoveryUrl());
            } else {
                modelDiscoveryUrlIgnoredReason = ignoredReason(modelDiscovery);
            }
        }
        requireUniqueLabel(scope, ownerId, input.providerId(), label, null);
        UUID linkedCredentialId = resolveCredentialLink(apiKey, credentialId, scope, userId,
                TenantContext.getWorkspaceId(), label);
        ProxySelection proxySelection =
                proxyPolicies.validateProviderConnectionSelection(input.proxySelection());

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(scope);
        connection.setOwnerId(ownerId);
        connection.setProviderId(input.providerId());
        connection.setConnectionKey(connectionKey);
        connection.setApiTypeId(defaultType.apiTypeId());
        connection.setApiTypeVersion(defaultType.version());
        connection.setLabel(label);
        connection.setBaseUrl(baseUrl);
        connection.setCredentialId(linkedCredentialId);
        connection.setProxySelection(proxySelection == null ? null : proxySelection.wireValue());
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_VERIFYING);
        connection.setModelDiscovery(modelDiscovery);
        connection.setModelDiscoveryUrl(modelDiscoveryUrl);
        connection.setModelDiscoveryUrlIgnoredReason(modelDiscoveryUrlIgnoredReason);
        connection.setManualModels(serializeModels(input.manualModels()));
        ProviderConnection saved = saveAndFlushTranslatingLabelConflict(connection);
        audit(saved, "CREATED", null, saved.getStatus());
        connectionProfiles.persistDerived(saved, input.transportHeaders(),
                capabilityOverrides(input.capabilityOverride()));
        return saved;
    }

    @Transactional
    public ProviderConnection update(String id, ConnectionInput input) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        requireVisible(id);
        ensureCanManage(connection);
        String originalBaseUrl = connection.getBaseUrl();
        String originalModelDiscoveryUrl = connection.getModelDiscoveryUrl();
        if (input.connectionKey() != null
                && !input.connectionKey().equals(connection.getConnectionKey())) {
            throw new KeyImmutableException("Connection key cannot be changed");
        }
        if (input.label() != null) {
            String label = requireLabel(input.label());
            requireUniqueLabel(connection.getOwnerType(), connection.getOwnerId(),
                    connection.getProviderId(), label, connection.getId());
            connection.setLabel(label);
        }
        if (input.baseUrl() != null) {
            String baseUrl = normalizeBaseUrl(input.baseUrl(), catalog.supportedPair(
                    connection.getProviderId(), connection.getApiTypeId(), connection.getApiTypeVersion()));
            validateBaseUrl(baseUrl, connection.getApiTypeId(), connection.getApiTypeVersion());
            connection.setBaseUrl(baseUrl);
        }
        if (input.modelDiscovery() != null && !input.modelDiscovery().isBlank()) {
            connection.setModelDiscovery(requireModelDiscovery(input.modelDiscovery()));
        }
        connection.setModelDiscoveryUrlIgnoredReason(null);
        if (input.modelDiscoveryUrl() != null) {
            if (input.modelDiscoveryUrl().isBlank()) {
                if (ModelDiscoveryProfile.parse(connection.getModelDiscovery()).usesDiscoveryUrl()) {
                    connection.setModelDiscoveryUrl(null);
                } else if (connection.getModelDiscoveryUrl() != null) {
                    connection.setModelDiscoveryUrlIgnoredReason(
                            ignoredReason(connection.getModelDiscovery()));
                }
            } else if (ModelDiscoveryProfile.parse(
                    connection.getModelDiscovery()).usesDiscoveryUrl()) {
                connection.setModelDiscoveryUrl(requireModelDiscoveryUrl(input.modelDiscoveryUrl()));
            } else {
                connection.setModelDiscoveryUrlIgnoredReason(
                        ignoredReason(connection.getModelDiscovery()));
            }
        } else if (!ModelDiscoveryProfile.parse(
                connection.getModelDiscovery()).usesDiscoveryUrl()
                && connection.getModelDiscoveryUrl() != null) {
            connection.setModelDiscoveryUrlIgnoredReason(ignoredReason(connection.getModelDiscovery()));
        }
        if (input.manualModels() != null) {
            connection.setManualModels(serializeModels(input.manualModels()));
        }
        String apiKey = blankToNull(input.apiKey());
        String credentialId = blankToNull(input.credentialId());
        if (apiKey != null && credentialId != null) {
            throw new IllegalArgumentException("apiKey and credentialId are mutually exclusive");
        }
        if (credentialId != null) {
            UUID linked = requireCredentialId(credentialId);
            if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
                requireInstanceOwnCredential(linked, requireUserId());
            } else {
                credentialAccess.requireUsable(linked, requireUserId(), TenantContext.getWorkspaceId());
            }
            connection.setCredentialId(linked);
        }
        if (apiKey != null) {
            UUID linked = credentialService.create(
                    new com.cc01cc.p.xihe.cp.credentials.CredentialService.CreateRequest(
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER,
                            requireUserId(),
                            connection.getLabel(),
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.KIND_TOKEN,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.TIER_LEASE,
                            com.cc01cc.p.xihe.cp.credentials.CredentialService.SecretPayload.ofToken(apiKey)),
                    requireUserId()).getId();
            connection.setCredentialId(linked);
        }
        if (input.proxySelection() != null) {
            ProxySelection selection =
                    proxyPolicies.validateProviderConnectionSelection(input.proxySelection());
            connection.setProxySelection(selection == null ? null : selection.wireValue());
        }
        if (input.hasChanges()) {
            connection.setRevision(connection.getRevision() + 1);
            if (Boolean.FALSE.equals(input.enabled())) {
                connection.setEnabled(false);
                connection.setStatus(ProviderConnection.STATUS_DISABLED);
            } else {
                connection.setEnabled(true);
                connection.setStatus(ProviderConnection.STATUS_VERIFYING);
            }
            connection.setLastErrorCode(null);
            connection.setLastVerifiedAt(null);
        }
        if (input.hasLimitChanges()) {
            applyLimits(connection, input);
        }
        if (originChanged(connection, originalBaseUrl, originalModelDiscoveryUrl)
                && ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && !isInstanceAdmin()) {
            throw forbidden(
                    "Changing a shared provider origin requires instance administrator permission");
        }
        ProviderConnection saved = saveAndFlushTranslatingLabelConflict(connection);
        audit(saved, "UPDATED", null, saved.getStatus());
        connectionProfiles.persistDerived(saved, input.transportHeaders(),
                capabilityOverrides(input.capabilityOverride()));
        return saved;
    }

    /*
     * Deliberately not transactional: the provider HTTP call must not hold a DB
     * transaction open. The VERIFYING transition is committed first, then the
     * bounded outbound request runs, and the terminal status is persisted after
     * it returns. Authorization and ownership are re-read before the transition.
     */
    public ProviderConnection verify(String id) {
        ProviderConnection connection = requireVisible(id);
        ensureCanManage(connection);
        String previousStatus = connection.getStatus();
        connection.setStatus(ProviderConnection.STATUS_VERIFYING);
        connection.setLastErrorCode(null);
        repository.saveAndFlush(connection);
        try {
            connectionProfiles.persistDerived(connection);
        } catch (IllegalArgumentException invalidProfile) {
            logger.warn("Provider profile rejected provider={} connectionId={} reason={}",
                    connection.getProviderId(), connection.getId(), invalidProfile.getMessage());
            return markVerificationFailure(
                    connection, "LLM_PROVIDER_PROFILE_INVALID", previousStatus);
        }

        ModelDiscoveryProfile discovery =
                ModelDiscoveryProfile.parse(connection.getModelDiscovery());
        if (!discovery.remoteFirst()) {
            if (connection.getManualModels() == null || connection.getManualModels().isBlank()) {
                return markVerificationFailure(connection, "LLM_MODEL_CATALOG_INVALID", previousStatus);
            }
            return markReady(connection, previousStatus);
        }

        String baseUrl = connection.getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            return markVerificationFailure(connection, "LLM_PROVIDER_BASE_URL_MISSING", previousStatus);
        }
        String modelsUrl = discovery.usesDiscoveryUrl()
                && connection.getModelDiscoveryUrl() != null
                ? connection.getModelDiscoveryUrl()
                : baseUrl.replaceAll("/$", "") + "/models";
        URI modelsUri;
        OutboundTarget modelsTarget;
        try {
            ProviderEndpointProfile.resolve(outboundUrlPolicy, baseUrl, "Base URL");
            modelsTarget = ProviderEndpointProfile.resolve(
                    outboundUrlPolicy, modelsUrl, "modelDiscoveryUrl").target();
            modelsUri = modelsTarget.uri();
        } catch (IllegalArgumentException invalidUrl) {
            logger.warn("Provider verification URL rejected provider={} connectionId={} reason={}",
                    connection.getProviderId(), connection.getId(), invalidUrl.getMessage());
            return markVerificationFailure(connection, "LLM_PROVIDER_URL_INVALID", previousStatus);
        }
        boolean sameOrigin = outboundUrlPolicy.isSameOrigin(URI.create(baseUrl), modelsUri);
        // D-922: INSTANCE verifies the admin-owned credential by shape only. A required provider
        // with no link is a diagnosed failure, not a 500; credential-less providers verify (task-1403).
        // A cross-origin discovery URL is deliberately anonymous, so it must not trigger decryption.
        if (connection.getCredentialId() == null
                && catalog.requiresCredential(connection.getProviderId())) {
            return markVerificationFailure(connection, "LLM_CREDENTIALS_INVALID", previousStatus);
        }
        String apiKey = connection.getCredentialId() == null || !sameOrigin ? null
                : ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                        ? credentialAccess.decryptForDelivery(connection.getCredentialId())
                        : credentialAccess.decryptForUse(connection.getCredentialId(),
                                requireUserId(), TenantContext.getWorkspaceId());
        try {
            // A model-discovery URL may live on a different origin, but a
            // credential may only travel to the connection's own origin.
            java.util.Map<String, String> headers = ProviderTransportHeaders.withBearer(
                    ProviderTransportHeaders.withCustom(
                            ProviderTransportHeaders.acceptJson(),
                            connectionProfiles.transportHeaders(connection)),
                    sameOrigin ? apiKey : null);
            ProxySelection selection = storedProxySelection(connection);
            OutboundHttpResponse response = httpExecutor.execute(
                    modelsTarget, selection, "GET", headers, null,
                    Duration.ofSeconds(5), VERIFY_TIMEOUT);
            String responseBody;
            try (InputStream body = response.body()) {
                responseBody = new String(body.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return markVerificationFailure(connection,
                        apiKey == null ? "LLM_PROVIDER_UNREACHABLE" : "LLM_CREDENTIALS_INVALID",
                        previousStatus);
            }
            if ((response.statusCode() == 404 || response.statusCode() == 405)
                    && discovery.manualFallback() && hasManualModels(connection)) {
                return markReady(connection, previousStatus);
            }
            if (response.statusCode() >= 400) {
                return markVerificationFailure(connection, "LLM_PROVIDER_UNREACHABLE", previousStatus);
            }
            JsonNode body = objectMapper.readTree(responseBody);
            if (body == null || !body.path("data").isArray()) {
                if (discovery.manualFallback() && hasManualModels(connection)) {
                    return markReady(connection, previousStatus);
                }
                return markVerificationFailure(connection, "LLM_MODEL_CATALOG_INVALID", previousStatus);
            }
            return markReady(connection, previousStatus);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return markVerificationFailure(connection, "LLM_PROVIDER_INTERRUPTED", previousStatus);
        } catch (Exception e) {
            logger.warn("Provider verification failed provider={} connectionId={} errorType={}",
                    connection.getProviderId(), connection.getId(), e.getClass().getSimpleName());
            return markVerificationFailure(connection, "LLM_PROVIDER_UNREACHABLE", previousStatus);
        }
    }

    private static boolean hasManualModels(ProviderConnection connection) {
        return connection.getManualModels() != null
                && !connection.getManualModels().isBlank();
    }

    @Transactional
    public void delete(String id) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        requireVisible(id);
        ensureCanManage(connection);
        // PLAN-0505 I6: session references block the delete inside the same
        // transaction and connection lock as the cleanup below (no
        // check-then-act window against SessionService.bindProviderConnection,
        // which takes the same lock since this PLAN).
        long sessionCount = requestTemplates.sessionReferenceCount(connection.getId().toString());
        if (sessionCount > 0) {
            throw new SessionBlockedException(connection.getId().toString(), sessionCount);
        }
        var counts = requestTemplates.cleanupReferences(connection);
        UUID profileOwnerId = ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                ? null : UUID.fromString(connection.getOwnerId());
        int removedProfiles = configService.getObject().cleanupProfiles(
                connection.getProviderId(), connection.getConnectionKey(),
                connection.getOwnerType(), profileOwnerId,
                TenantContext.getUserId());
        revokeLeases(connection.getId().toString());
        audit(connection, "DELETED", connection.getStatus(), "DELETED");
        logger.info("Provider connection deleted connectionId={} removedBindings={} removedDefaultTemplate={} "
                        + "bindingScopes={} removedProfiles={} sessionCount={}",
                connection.getId(), counts.removedBindings(), counts.removedDefaultTemplate(),
                counts.bindingScopes(), removedProfiles, sessionCount);
        repository.delete(connection);
    }

    /** PLAN-0505 I6: the delete is rejected while sessions reference the connection. */
    public static class SessionBlockedException extends RuntimeException {
        private final String connectionId;
        private final long sessionCount;

        public SessionBlockedException(String connectionId, long sessionCount) {
            super("Connection is referenced by " + sessionCount + " session(s); delete or rebind them first");
            this.connectionId = connectionId;
            this.sessionCount = sessionCount;
        }

        public String getConnectionId() {
            return connectionId;
        }

        public long getSessionCount() {
            return sessionCount;
        }
    }

    /** PLAN-0505 T2.1: read-only delete impact preview (no locks, no writes). */
    @Transactional(readOnly = true)
    public java.util.Map<String, Object> deleteImpact(String id) {
        ProviderConnection connection = requireVisible(id);
        ensureCanManage(connection);
        java.util.Map<String, Object> impact =
                new java.util.LinkedHashMap<>(requestTemplates.deleteImpact(connection));
        UUID profileOwnerId = ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                ? null : UUID.fromString(connection.getOwnerId());
        var profileHits = configService.getObject().profileImpact(
                connection.getProviderId(), connection.getConnectionKey(),
                connection.getOwnerType(), profileOwnerId);
        impact.put("profileCount", profileHits.size());
        impact.put("profileScopes", profileHits.stream()
                .map(com.cc01cc.p.xihe.cp.config.ConfigService.ProfileHit::layer).distinct().toList());
        return impact;
    }

    private void revokeLeases(String connectionId) {
        Instant now = Instant.now();
        List<ProviderCredentialLease> leases =
                leaseRepository.findByProviderConnectionIdAndRedeemedAtIsNullAndRevokedAtIsNull(connectionId);
        for (ProviderCredentialLease lease : leases) {
            lease.setRevokedAt(now);
        }
        if (!leases.isEmpty()) {
            leaseRepository.saveAll(leases);
        }
    }

    public ProviderConnection requireVisible(String id) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        String userId = requireUserId();
        return requireVisible(connection, userId, TenantContext.getWorkspaceId());
    }

    /**
     * Admission-time freeze owner check. The Run carries the exact user/workspace it was admitted
     * for, so a direct service call (workspace jobs, tests, continuation) does not depend on an
     * ambient request thread. Instance-owned connections still use the full instance-admin gate.
     */
    public ProviderConnection requireVisibleForRun(String id, String userId, String workspaceId) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && userId != null && userId.equals(connection.getOwnerId())) {
            return connection;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && workspaceId != null && workspaceId.equals(connection.getOwnerId())) {
            return connection;
        }
        return requireVisible(connection, requireUserId(), TenantContext.getWorkspaceId());
    }

    private ProviderConnection requireVisible(ProviderConnection connection, String userId,
                                              String workspaceId) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && userId.equals(connection.getOwnerId())) {
            return connection;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(workspaceId)) {
            return connection;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            if (instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                    && isInstanceAdmin()) {
                return connection;
            }
            throw forbidden("Instance provider connection is not accessible");
        }
        throw new IllegalArgumentException("Provider connection is not accessible");
    }

    public ProviderConnection requireUsable(String id) {
        ProviderConnection connection = requireVisible(id);
        if (!connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            throw new IllegalArgumentException("Provider connection is not ready");
        }
        return connection;
    }

    public ProviderConnection requireUsableForOwner(String id, String userId, String workspaceId) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        boolean visible = (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(userId))
                || (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(workspaceId))
                // D-922: an INSTANCE connection is usable by any authenticated consumer bound to
                // it (listing/writing stays admin-only).
                || (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                && instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                && userId != null && !userId.isBlank());
        if (!visible || !connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            throw new IllegalArgumentException("Provider connection is not ready or not accessible");
        }
        return connection;
    }

    public ProviderConnectionView view(ProviderConnection connection) {
        return toView(connection);
    }

    /** D-2019: the Run admission copy of the connection-level selection; never resolves a default. */
    @Transactional(readOnly = true)
    public ProxySelection proxySelectionForRun(String connectionId) {
        UUID id;
        try {
            id = UUID.fromString(connectionId);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Provider connection not found");
        }
        ProviderConnection connection = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Provider connection not found"));
        String selection = connection.getProxySelection();
        return selection == null || selection.isBlank()
                ? ProxySelection.systemValue()
                : ProxySelection.parse(selection);
    }

    /** D-2034: a NULL provider selection means "follow the system", not "bypass it". */
    private static ProxySelection storedProxySelection(ProviderConnection connection) {
        String selection = connection.getProxySelection();
        return selection == null || selection.isBlank()
                ? ProxySelection.systemValue()
                : ProxySelection.parse(selection);
    }

    private void ensureCanManage(ProviderConnection connection) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())) {
            if (!requireUserId().equals(connection.getOwnerId())) {
                throw new IllegalArgumentException("Provider connection is not writable");
            }
            return;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())) {
            String role = TenantContext.getWorkspaceRole();
            // PLAN-0610 W1b (R2-9): the instance-level bypass is a capability.
            if (!connection.getOwnerId().equals(TenantContext.getWorkspaceId())
                    || !(WorkspaceRole.canWrite(role)
                    || canManageProviderConnections())) {
                throw new IllegalArgumentException("Workspace provider connection is not writable");
            }
            return;
        }
        // D-922: the INSTANCE write surface is cap:instance:admin only; non-admins get 403.
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            if (!instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                    || !isInstanceAdmin()) {
                throw forbidden("Instance provider connection is not writable");
            }
            return;
        }
        throw new IllegalArgumentException("Provider connection owner type is not writable");
    }

    @Transactional(readOnly = true)
    public java.util.Map<String, Object> typeImpact(String id, String type, int version) {
        ProviderConnection connection = requireVisible(id);
        ensureCanManage(connection);
        catalog.supportedPair(connection.getProviderId(), type, version);
        return requestTemplates.impact(connection, type, version);
    }

    @Transactional
    public ProviderConnection updateType(String id, ConnectionInput input, String type, Integer version,
                                          Long expectedRevision, JsonNode defaultRef, boolean confirmed) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        requireVisible(id);
        ensureCanManage(connection);
        if (expectedRevision != null && connection.getRevision() != expectedRevision) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict("CONNECTION_REVISION_CHANGED", "Refresh the impact preview");
        }
        boolean changed = type != null && (!connection.getApiTypeId().equals(type) || connection.getApiTypeVersion() != version);
        if (changed && (expectedRevision == null || !confirmed || ("chat".equals(apiTypes.operation(type, version)) && defaultRef == null))) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid("Type change requires revision, confirmation and compatible default");
        }
        long previous = connection.getRevision();
        if (type != null) {
            catalog.supportedPair(connection.getProviderId(), type, version);
            connection.setApiTypeId(type);
            connection.setApiTypeVersion(version);
            validateBaseUrl(connection.getBaseUrl(), type, version);
        }
        repository.saveAndFlush(connection);
        if (defaultRef != null || changed) {
            requestTemplates.changeConnectionDefault(connection, defaultRef);
        }
        ProviderConnection updated = update(id, input);
        if (changed && updated.getRevision() == previous) {
            updated.setRevision(previous + 1);
        }
        return repository.saveAndFlush(updated);
    }

    /**
     * PLAN-0651 M3 T3.4 (A16/A17): the workspace provider-connection face is the N6 atom,
     * {@code MANAGE_PROVIDER_CONNECTIONS}, evaluated at workspace scope (instance rows always
     * participate, so the built-in ADMIN/SUPER_ADMIN bypass is preserved). The existing
     * {@code WorkspaceRole.canWrite(role)} judgement is kept (D51-28) so a plain EDITOR keeps
     * today's reach even without an explicit atom grant.
     */
    private boolean isInstanceAdmin() {
        return requesterAuthority.holdsCapabilityAtom(PermissionAtomCatalog.CAP_INSTANCE_ADMIN);
    }

    private static CpApiException forbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
    }

    /**
     * D-922: an INSTANCE connection may only link the calling admin's own USER lease-tier
     * credential, so the consumer leases a credential whose owner is an instance administrator.
     */
    private void requireInstanceOwnCredential(UUID credentialId, String userId) {
        com.cc01cc.p.xihe.cp.credentials.entity.Credential credential =
                credentialAccess.findUsable(credentialId).orElse(null);
        if (credential == null
                || !com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER.equals(credential.getOwnerType())
                || userId == null || !userId.equalsIgnoreCase(credential.getOwnerId())) {
            throw new IllegalArgumentException(
                    "Instance connections must link the admin's own active lease-tier USER credential");
        }
    }

    private boolean canManageProviderConnections() {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            return false;
        }
        try {
            UUID subject = UUID.fromString(actor);
            String workspace = TenantContext.getWorkspaceId();
            UUID workspaceUuid = workspace == null || workspace.isBlank()
                    ? null : UUID.fromString(workspace);
            return requesterAuthority.holdsActionAtom(subject,
                    ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS, workspaceUuid);
        } catch (IllegalArgumentException invalidIdentity) {
            return false;
        }
    }

    private String resolveOwnerId(String scope, String userId) {
        if (ProviderConnection.OWNER_USER.equals(scope)) {
            return userId;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(scope)) {
            if (!isInstanceAdmin()) {
                throw forbidden("Instance provider connections require cap:instance:admin");
            }
            return instanceIdentity.ownerId();
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(scope)) {
            String workspaceId = TenantContext.getWorkspaceId();
            String role = TenantContext.getWorkspaceRole();
            // PLAN-0610 W1b (R2-9): the instance-level bypass is a capability.
            if (workspaceId == null || !(WorkspaceRole.canWrite(role)
                    || canManageProviderConnections())) {
                throw new IllegalArgumentException("Workspace editor permission is required");
            }
            return workspaceId;
        }
        throw new IllegalArgumentException("Unsupported provider connection scope");
    }

    private String normalizeScope(String scope) {
        String normalized = scope == null || scope.isBlank()
                ? ProviderConnection.OWNER_USER : scope.trim().toUpperCase(Locale.ROOT);
        if (!ProviderConnection.OWNER_USER.equals(normalized)
                && !ProviderConnection.OWNER_WORKSPACE.equals(normalized)
                && !ProviderConnection.OWNER_INSTANCE.equals(normalized)) {
            throw new IllegalArgumentException("Unsupported provider connection scope");
        }
        return normalized;
    }

    private String requireConnectionKey(String value) {
        if (value == null || value.isBlank() || value.length() > 64
                || !CONNECTION_KEY_PATTERN.matcher(value).matches()) {
            throw new KeyInvalidException("Connection key must be a 1-64 character lowercase slug");
        }
        return value;
    }

    private String requireModelDiscovery(String value) {
        return ModelDiscoveryProfile.parse(value).wireValue();
    }

    /**
     * R17: a supplied URL is absolute and http(s) only. Validation lives here rather than in the
     * controller so every writer (HTTP, future importers) shares the same rule; the exception
     * carries the field name the client must fix.
     */
    private String requireModelDiscoveryUrl(String value) {
        String normalized = value.trim();
        if (normalized.length() > MODEL_DISCOVERY_URL_MAX_LENGTH) {
            throw new ModelDiscoveryUrlInvalidException(
                    "modelDiscoveryUrl must be at most 2048 characters");
        }
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme();
            if (scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new ModelDiscoveryUrlInvalidException(
                        "modelDiscoveryUrl must use http or https");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ModelDiscoveryUrlInvalidException(
                        "modelDiscoveryUrl must be an absolute URL with a host");
            }
            outboundUrlPolicy.requireSafe(normalized, "modelDiscoveryUrl", true);
        } catch (IllegalArgumentException e) {
            if (e instanceof ModelDiscoveryUrlInvalidException invalid) {
                throw invalid;
            }
            throw new ModelDiscoveryUrlInvalidException(e.getMessage());
        }
        return normalized;
    }

    private static String ignoredReason(String modelDiscovery) {
        return "modelDiscoveryUrl is ignored because modelDiscovery is " + modelDiscovery
                + "; it only applies to auto or remote-models";
    }

    /** Cross-origin is a warning, never a rejection: same-origin/unknown stay false. */
    private boolean isCrossOrigin(String modelDiscovery, String baseUrl, String url) {
        if (!ModelDiscoveryProfile.parse(modelDiscovery).usesDiscoveryUrl()
                || url == null || url.isBlank() || baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        try {
            return outboundUrlPolicy.isCrossOrigin(
                    URI.create(baseUrl.trim()), URI.create(url.trim()));
        } catch (IllegalArgumentException e) {
            // A malformed stored value must not break the read projection; it simply cannot be
            // classified as cross-origin.
            return false;
        }
    }

    private String normalizeBaseUrl(String input, JsonNode definition) {
        if (input != null && !input.isBlank()) {
            return input.trim().replaceAll("/$", "");
        }
        JsonNode value = definition.get("defaultBaseUrl");
        return value == null || value.isNull() ? null : value.asText().replaceAll("/$", "");
    }

    private void validateBaseUrl(String value, String apiTypeId, int apiTypeVersion) {
        if (value == null || value.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Base URL must use http or https");
            }
            if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("Base URL must not contain credentials, query or fragment");
            }
            if (value.length() > 2048) {
                throw new IllegalArgumentException("Base URL is too long");
            }
            String requiredSuffix = apiTypes.requiredBaseSuffix(apiTypeId, apiTypeVersion);
            if (!requiredSuffix.isEmpty() && !value.endsWith(requiredSuffix)) {
                // 官方端点并非都以 /v1 结尾（Gemini …/v1beta/openai、智谱 …/api/paas/v4、
                // 火山 …/api/v3）。requiredBaseSuffix 只是"必须带版本段"的默认期望；
                // 接受任意以版本段结尾的路径，否则这些 provider 的默认连接会被直接 400 挡死。
                boolean versionedPath = value.matches(".*/v\\d+[A-Za-z0-9]*(/openai)?$");
                if (!versionedPath) {
                    throw new IllegalArgumentException(
                            "Base URL must end with the API Type path prefix " + requiredSuffix);
                }
            }
            // PLAN-0485 spec §API Type: the embedding type contract pins this
            // host (probe evidence: the workspace endpoint rejected the key).
            // This is a type-contract pin, not a generic policy — other types
            // keep legitimate custom endpoints.
            if (ApiTypeShapes.DASHSCOPE_MULTIMODAL_EMBEDDING.equals(apiTypes.shape(apiTypeId, apiTypeVersion))) {
                String host = uri.getHost();
                if (host == null || !host.equalsIgnoreCase("dashscope.aliyuncs.com")) {
                    throw new IllegalArgumentException(
                            "This embedding API Type only supports the pinned dashscope.aliyuncs.com host");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid provider Base URL", e);
        }
        outboundUrlPolicy.requireSafe(value, "Base URL", true);
    }

    private boolean originChanged(
            ProviderConnection connection, String originalBaseUrl, String originalModelDiscoveryUrl) {
        return originChanged(originalBaseUrl, connection.getBaseUrl())
                || originChanged(originalModelDiscoveryUrl, connection.getModelDiscoveryUrl());
    }

    /** A path-only edit is not an origin change; scheme/host/port changes are. */
    private boolean originChanged(String before, String after) {
        if (java.util.Objects.equals(before, after)) {
            return false;
        }
        if (before == null || before.isBlank() || after == null || after.isBlank()) {
            return true;
        }
        try {
            return !outboundUrlPolicy.isSameOrigin(URI.create(before), URI.create(after));
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    /**
     * PLAN-0553 decision #10: a connection can link an existing credential
     * (owner/use/manage checked by the credential domain) or quick-create a
     * USER lease-tier token from the dialog's apiKey. It never stores a secret.
     */
    private UUID resolveCredentialLink(String apiKey, String credentialId, String scope,
                                       String userId, String workspaceId, String label) {
        if (apiKey != null) {
            return credentialService.create(
                    new com.cc01cc.p.xihe.cp.credentials.CredentialService.CreateRequest(
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER,
                            userId,
                            label,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.KIND_TOKEN,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.TIER_LEASE,
                            com.cc01cc.p.xihe.cp.credentials.CredentialService.SecretPayload.ofToken(apiKey)),
                    userId).getId();
        }
        if (credentialId != null) {
            UUID linked = requireCredentialId(credentialId);
            if (ProviderConnection.OWNER_INSTANCE.equals(scope)) {
                requireInstanceOwnCredential(linked, userId);
            } else {
                credentialAccess.requireUsable(linked, userId, workspaceId);
            }
            return linked;
        }
        return null;
    }

    private UUID requireCredentialId(String value) {
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("credentialId must be a UUID", e);
        }
    }

    private ProviderConnection markReady(ProviderConnection connection, String previousStatus) {
        ProviderConnection target = currentVerificationTarget(connection);
        if (target == null) {
            return discardSupersededVerification(connection, previousStatus);
        }
        target.setStatus(ProviderConnection.STATUS_READY);
        target.setLastVerifiedAt(Instant.now());
        target.setLastErrorCode(null);
        ProviderConnection saved = repository.save(target);
        audit(saved, "VERIFIED", previousStatus, saved.getStatus());
        return saved;
    }

    private ProviderConnection markVerificationFailure(
            ProviderConnection connection, String code, String previousStatus) {
        ProviderConnection target = currentVerificationTarget(connection);
        if (target == null) {
            return discardSupersededVerification(connection, previousStatus);
        }
        target.setStatus(code.endsWith("CREDENTIALS_INVALID")
                ? ProviderConnection.STATUS_INVALID_CREDENTIALS
                : ProviderConnection.STATUS_UNREACHABLE);
        target.setLastErrorCode(code);
        ProviderConnection saved = repository.save(target);
        audit(saved, "VERIFY_FAILED", previousStatus, saved.getStatus());
        return saved;
    }

    /**
     * Verification runs outside a transaction: the outbound call can take seconds, so the
     * connection may be edited meanwhile. Re-read before publishing the result and refuse to
     * overwrite a newer address, credential or enablement. update() bumps the revision on every
     * such change, so a stale READY/UNREACHABLE write can never resurrect an old origin or a
     * rotated credential.
     */
    private ProviderConnection currentVerificationTarget(ProviderConnection connection) {
        ProviderConnection current = repository.findById(connection.getId()).orElse(null);
        if (current == null
                || current.getRevision() != connection.getRevision()
                || current.isEnabled() != connection.isEnabled()
                || !java.util.Objects.equals(current.getBaseUrl(), connection.getBaseUrl())
                || !java.util.Objects.equals(
                        current.getCredentialId(), connection.getCredentialId())) {
            return null;
        }
        return current;
    }

    private ProviderConnection discardSupersededVerification(
            ProviderConnection connection, String previousStatus) {
        ProviderConnection current = repository.findById(connection.getId())
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        audit(current, "VERIFY_SUPERSEDED", previousStatus, current.getStatus());
        return current;
    }

    private void audit(ProviderConnection connection, String action, String fromStatus, String toStatus) {
        ProviderConnectionAudit entry = new ProviderConnectionAudit();
        entry.setId(UUID.randomUUID());
        entry.setProviderConnectionId(connection.getId().toString());
        entry.setOwnerType(connection.getOwnerType());
        entry.setOwnerId(connection.getOwnerId());
        entry.setSource(connection.getOwnerType());
        entry.setProviderId(connection.getProviderId());
        entry.setAction(action);
        String changedBy = TenantContext.getUserId();
        entry.setChangedBy(changedBy == null || changedBy.isBlank() ? "internal-service" : changedBy);
        entry.setFromStatus(fromStatus);
        entry.setToStatus(toStatus);
        entry.setCredentialPresent(credentialAccess.isUsable(connection.getCredentialId()));
        entry.setCredentialLast4(null);
        entry.setConnectionRevision(connection.getRevision());
        auditRepository.save(entry);
    }

    /**
     * D-922 (task-152 F2): one secret-free consumption row per lease issued against an INSTANCE
     * connection. The consumer (user/workspace) and source=INSTANCE are stored explicitly so usage
     * is readable from provider_connection_audit instead of inferred from the lease table; USER and
     * WORKSPACE connections keep their historical management-only audit surface.
     */
    @Transactional
    public void recordConsumptionAudit(ProviderConnection connection, String userId, String workspaceId) {
        if (!ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                || !instanceIdentity.isInstanceOwnerId(connection.getOwnerId())) {
            return;
        }
        ProviderConnectionAudit entry = new ProviderConnectionAudit();
        entry.setId(UUID.randomUUID());
        entry.setProviderConnectionId(connection.getId().toString());
        entry.setOwnerType(connection.getOwnerType());
        entry.setOwnerId(connection.getOwnerId());
        entry.setSource(ProviderConnection.OWNER_INSTANCE);
        entry.setProviderId(connection.getProviderId());
        entry.setAction("LEASED");
        entry.setChangedBy(userId == null || userId.isBlank() ? "internal-service" : userId);
        entry.setFromStatus(null);
        entry.setToStatus(null);
        entry.setCredentialPresent(credentialAccess.isUsable(connection.getCredentialId()));
        entry.setCredentialLast4(null);
        entry.setConsumerUserId(userId == null || userId.isBlank() ? null : userId);
        entry.setConsumerWorkspaceId(workspaceId == null || workspaceId.isBlank() ? null : workspaceId);
        entry.setConnectionRevision(connection.getRevision());
        auditRepository.save(entry);
    }

    private String serializeModels(List<String> models) {
        if (models == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(models);
        } catch (Exception e) {
            throw new IllegalArgumentException("Manual model list is invalid", e);
        }
    }

    private String requireLabel(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty()) {
            throw new LabelInvalidException("Connection label is required");
        }
        if (normalized.codePointCount(0, normalized.length()) > LABEL_MAX_CODE_POINTS) {
            throw new LabelInvalidException("Connection label must be at most 40 characters");
        }
        if (containsControlCharacter(normalized)) {
            throw new LabelInvalidException(
                    "Connection label must not contain control characters");
        }
        return normalized;
    }

    /** C0/C1 controls plus Unicode line/paragraph separators. */
    private static boolean containsControlCharacter(String value) {
        return value.codePoints().anyMatch(codePoint ->
                Character.isISOControl(codePoint) || codePoint == 0x2028 || codePoint == 0x2029);
    }

    /**
     * task-976 / R18: display names are unique per owner layer, case-insensitively and
     * after trimming. Cross-layer duplicates stay legal (INSTANCE and USER may both own
     * a "DeepSeek" connection). The layer-wide DB expression index is the authority;
     * this pre-check gives a stable 409 on the common path and keeps the error inside
     * the request transaction. The provider-scoped query is a subset of the same rule
     * and is merged in so the pre-check and the persisted rows never diverge.
     */
    private void requireUniqueLabel(String ownerType, String ownerId, String providerId,
                                    String label, UUID excludeId) {
        String normalized = normalizeLabelKey(label);
        Set<UUID> seen = new HashSet<>();
        List<ProviderConnection> candidates = new ArrayList<>(
                repository.findByOwnerTypeAndOwnerId(ownerType, ownerId));
        candidates.addAll(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                ownerType, ownerId, providerId));
        for (ProviderConnection existing : candidates) {
            if (existing.getId() != null && !seen.add(existing.getId())) {
                continue;
            }
            if (excludeId != null && excludeId.equals(existing.getId())) {
                continue;
            }
            if (normalizeLabelKey(existing.getLabel()).equals(normalized)) {
                throw new LabelConflictException(label);
            }
        }
    }

    /**
     * The unique index is the final arbiter for concurrent writers: the losing insert/update
     * fails at flush, and only the label indexes are translated to the typed 409. Any other
     * integrity failure (e.g. the connection-key slot) keeps its existing handling.
     */
    private ProviderConnection saveAndFlushTranslatingLabelConflict(ProviderConnection connection) {
        try {
            return repository.saveAndFlush(connection);
        } catch (DataIntegrityViolationException e) {
            if (isLabelUniquenessViolation(e)) {
                throw new LabelConflictException(connection.getLabel());
            }
            throw e;
        }
    }

    private static boolean isLabelUniquenessViolation(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException constraint
                    && constraint.getConstraintName() != null) {
                String name = constraint.getConstraintName();
                return "uq_provider_connections_owner_label".equals(name)
                        || "uq_provider_connections_owner_provider_label".equals(name);
            }
        }
        return false;
    }

    private static String normalizeLabelKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String requireUserId() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("Authentication required");
        }
        return userId;
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private ProviderConnectionView toView(ProviderConnection connection) {
        String operation = apiTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion());
        boolean hasKey = credentialAccess.isUsable(connection.getCredentialId());
        ProviderCapabilityProfile capability = connectionProfiles.capability(connection);
        if (capability == null) {
            capability = ProviderCapabilityProfile.resolve(
                    catalog, connection.getProviderId(), connection.getApiTypeId(),
                    connection.getApiTypeVersion(), null);
        }
        Map<String, String> transportHeaders = connectionProfiles.transportHeaders(connection);
        if (transportHeaders == null) {
            transportHeaders = Map.of();
        }
        return new ProviderConnectionView(
                connection.getId().toString(), connection.getProviderId(), connection.getLabel(),
                connection.getOwnerType(), connection.getOwnerId(), connection.getBaseUrl(),
                connection.getConnectionKey(), connection.getApiTypeId(), connection.getApiTypeVersion(),
                operation, hasKey, null, connection.isEnabled(), connection.getStatus(),
                connection.getLastVerifiedAt(), connection.getLastErrorCode(), connection.getRevision(),
                connection.getModelDiscovery(), readManualModels(connection),
                connection.getCredentialId() == null ? null : connection.getCredentialId().toString(),
                connection.getMaxInflight(), connection.getMaxQueue(), connection.getWindowTokenBudget(),
                connection.getWindowSeconds(), modelLimitsOf(connection.getId()),
                connection.getModelDiscoveryUrl(),
                isCrossOrigin(connection.getModelDiscovery(), connection.getBaseUrl(),
                        connection.getModelDiscoveryUrl()),
                connection.getModelDiscoveryUrlIgnoredReason(),
                capability.id(), capability.chat(), capability.streaming(),
                capability.tools(), capability.vision(), capability.embedding(),
                capability.evidence(), transportHeaders, connection.getProxySelection());
    }

    private static ProviderConnectionProfileDocument.CapabilityOverrides capabilityOverrides(
            CapabilityOverrideInput input) {
        if (input == null) {
            return null;
        }
        return new ProviderConnectionProfileDocument.CapabilityOverrides(
                input.streaming(), input.tools(), input.vision());
    }

    /**
     * PLAN-0622 M1.5 (A6 blocker): writes the resource-limit configuration. Scalars are set-only (an
     * absent field keeps the stored value); {@code modelLimits} is <b>full replacement</b> — any list,
     * including the empty one, replaces every row, so a caller clears them with {@code []}. Values are
     * validated through {@link LimitSpec}, the same type the governor enforces at admission, so a
     * stored value can never disagree with the admission rule.
     */
    private void applyLimits(ProviderConnection connection, ConnectionInput input) {
        new LimitSpec(input.maxInflight(), input.maxQueue(), input.windowTokenBudget(), input.windowSeconds());
        if (input.maxInflight() != null) {
            connection.setMaxInflight(input.maxInflight());
        }
        if (input.maxQueue() != null) {
            connection.setMaxQueue(input.maxQueue());
        }
        if (input.windowTokenBudget() != null) {
            connection.setWindowTokenBudget(input.windowTokenBudget());
        }
        if (input.windowSeconds() != null) {
            connection.setWindowSeconds(input.windowSeconds());
        }
        if (input.modelLimits() != null) {
            modelLimitRepository.deleteAll(modelLimitRepository.findByConnectionId(connection.getId()));
            List<com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimit> rows = new ArrayList<>();
            for (ModelLimitInput limit : input.modelLimits()) {
                if (limit == null || limit.provider() == null || limit.provider().isBlank()
                        || limit.model() == null || limit.model().isBlank()) {
                    throw new IllegalArgumentException("modelLimits entries need a provider and a model");
                }
                new LimitSpec(limit.maxInflight(), null, limit.windowTokenBudget(), limit.windowSeconds());
                com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimit row =
                        new com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimit();
                row.setConnectionId(connection.getId());
                row.setProvider(limit.provider());
                row.setModel(limit.model());
                row.setMaxInflight(limit.maxInflight());
                row.setWindowTokenBudget(limit.windowTokenBudget());
                row.setWindowSeconds(limit.windowSeconds());
                rows.add(row);
            }
            modelLimitRepository.saveAll(rows);
        }
    }

    private List<ModelLimitView> modelLimitsOf(UUID connectionId) {
        return modelLimitRepository.findByConnectionId(connectionId).stream()
                .map(row -> new ModelLimitView(row.getProvider(), row.getModel(), row.getMaxInflight(),
                        row.getWindowTokenBudget(), row.getWindowSeconds()))
                .toList();
    }

    private List<String> readManualModels(ProviderConnection connection) {
        String value = connection.getManualModels();
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            List<String> models = objectMapper.readValue(value, new TypeReference<List<String>>() {});
            if (models == null) {
                throw new IllegalStateException("Stored manual model list is invalid");
            }
            return models;
        } catch (tools.jackson.core.JacksonException e) {
            logger.warn("Manual model list read failed connectionId={} errorType={}",
                    connection.getId(), e.getClass().getSimpleName());
            throw new IllegalStateException("Stored manual model list is invalid", e);
        }
    }

    public record ConnectionInput(
            String providerId,
            String label,
            String scope,
            String apiKey,
            String baseUrl,
            String modelDiscovery,
            List<String> manualModels,
            Boolean enabled,
            String connectionKey,
            String credentialId,
            Integer maxInflight,
            Integer maxQueue,
            Long windowTokenBudget,
            Integer windowSeconds,
            List<ModelLimitInput> modelLimits,
            String modelDiscoveryUrl,
            Map<String, String> transportHeaders,
            CapabilityOverrideInput capabilityOverride,
            String proxySelection) {
        public ConnectionInput(String providerId, String label, String scope, String apiKey,
                               String baseUrl, String modelDiscovery, List<String> manualModels,
                               Boolean enabled, String connectionKey) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels,
                    enabled, connectionKey, null, null, null, null, null, null, null, null, null,
                    null);
        }

        /** PLAN-0622 M1.5: {@code modelLimits == null} keeps the rows; any list replaces them. */
        public ConnectionInput(String providerId, String label, String scope, String apiKey,
                               String baseUrl, String modelDiscovery, List<String> manualModels,
                               Boolean enabled, String connectionKey, String credentialId,
                               Integer maxInflight, Integer maxQueue, Long windowTokenBudget,
                               Integer windowSeconds, List<ModelLimitInput> modelLimits) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels, enabled,
                    connectionKey, credentialId, maxInflight, maxQueue, windowTokenBudget,
                    windowSeconds, modelLimits, null, null, null, null);
        }

        public ConnectionInput(String providerId, String label, String scope, String apiKey,
                               String baseUrl, String modelDiscovery, List<String> manualModels,
                               Boolean enabled, String connectionKey, String credentialId,
                               Integer maxInflight, Integer maxQueue, Long windowTokenBudget,
                               Integer windowSeconds, List<ModelLimitInput> modelLimits,
                               String modelDiscoveryUrl) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels, enabled,
                    connectionKey, credentialId, maxInflight, maxQueue, windowTokenBudget,
                    windowSeconds, modelLimits, modelDiscoveryUrl, null, null, null);
        }

        public ConnectionInput(String providerId, String label, String scope, String apiKey,
                               String baseUrl, String modelDiscovery, List<String> manualModels,
                               Boolean enabled, String connectionKey, String credentialId) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels, enabled,
                    connectionKey, credentialId, null, null, null, null, null, null, null, null,
                    null);
        }

        /** Pre-D-2019 callers keep the exact 18-argument shape and inherit the proxy policy. */
        public ConnectionInput(String providerId, String label, String scope, String apiKey,
                               String baseUrl, String modelDiscovery, List<String> manualModels,
                               Boolean enabled, String connectionKey, String credentialId,
                               Integer maxInflight, Integer maxQueue, Long windowTokenBudget,
                               Integer windowSeconds, List<ModelLimitInput> modelLimits,
                               String modelDiscoveryUrl, Map<String, String> transportHeaders,
                               CapabilityOverrideInput capabilityOverride) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels, enabled,
                    connectionKey, credentialId, maxInflight, maxQueue, windowTokenBudget,
                    windowSeconds, modelLimits, modelDiscoveryUrl, transportHeaders,
                    capabilityOverride, null);
        }

        /**
         * Resource limits are deliberately <b>not</b> connectivity changes: editing them must not
         * flip the connection back to VERIFYING or bump the revision beyond the save itself.
         */
        public boolean hasChanges() {
            return label != null || apiKey != null || credentialId != null || baseUrl != null
                    || modelDiscovery != null || modelDiscoveryUrl != null
                    || manualModels != null || enabled != null
                    || transportHeaders != null || capabilityOverride != null
                    || proxySelection != null;
        }

        /** Any limit dimension supplied (scalar or model list) means the caller wants them written. */
        public boolean hasLimitChanges() {
            return maxInflight != null || maxQueue != null || windowTokenBudget != null
                    || windowSeconds != null || modelLimits != null;
        }
    }

    public record ProviderConnectionView(
            String id,
            String providerId,
            String label,
            String scope,
            String ownerId,
            String baseUrl,
            String connectionKey,
            String apiTypeId,
            int apiTypeVersion,
            String operation,
            boolean hasKey,
            String maskedKey,
            boolean enabled,
            String status,
            Instant lastVerifiedAt,
            String lastErrorCode,
            long revision,
            String modelDiscovery,
            List<String> manualModels,
            String credentialId,
            Integer maxInflight,
            Integer maxQueue,
            Long windowTokenBudget,
            Integer windowSeconds,
            List<ModelLimitView> modelLimits,
            String modelDiscoveryUrl,
            boolean modelDiscoveryUrlCrossOrigin,
            String modelDiscoveryUrlIgnoredReason,
            String capabilityProfile,
            boolean capabilityChat,
            boolean capabilityStreaming,
            boolean capabilityTools,
            boolean capabilityVision,
            boolean capabilityEmbedding,
            String capabilityEvidence,
            Map<String, String> transportHeaders,
            String proxySelection) {}

    /** Explicit, evidence-bearing capability override for one connection. */
    public record CapabilityOverrideInput(
            Boolean streaming, Boolean tools, Boolean vision, String evidence) {}

    /** PLAN-0622 M1.5: one per-model limit override as accepted on PATCH. */
    public record ModelLimitInput(String provider, String model, Integer maxInflight,
                                  Long windowTokenBudget, Integer windowSeconds) {}

    /** PLAN-0622 M1.5: one per-model limit override as projected on read. */
    public record ModelLimitView(String provider, String model, Integer maxInflight,
                                 Long windowTokenBudget, Integer windowSeconds) {}

    public static final class KeyInvalidException extends IllegalArgumentException {
        public KeyInvalidException(String message) { super(message); }
    }

    /** PLAN-0555: label validation failure (empty or too long). */
    public static final class LabelInvalidException extends IllegalArgumentException {
        public LabelInvalidException(String message) { super(message); }
    }

    /** R17: modelDiscoveryUrl is not an absolute http(s) URL. */
    public static final class ModelDiscoveryUrlInvalidException extends IllegalArgumentException {
        public ModelDiscoveryUrlInvalidException(String message) { super(message); }
    }

    /** PLAN-0555: duplicate display name inside one owner + provider. */
    public static final class LabelConflictException extends IllegalStateException {
        public LabelConflictException(String label) {
            super("A connection with the label \"" + label + "\" already exists in this scope");
        }
    }

    public static final class KeyConflictException extends IllegalStateException {
        public KeyConflictException(String message) { super(message); }
    }

    public static final class KeyImmutableException extends IllegalStateException {
        public KeyImmutableException(String message) { super(message); }
    }
}



