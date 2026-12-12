package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionAuditRepository;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

@Service
public class ProviderConnectionService {
    private static final Logger logger = LoggerFactory.getLogger(ProviderConnectionService.class);
    private final ProviderConnectionRepository repository;
    private final com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository leaseRepository;
    private final ProviderCatalogService catalog;
    private final com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService;
    private final ProviderCredentialAccess credentialAccess;
    private final com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates;
    private final org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.config.ConfigService> configService;
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity;
    private final ProviderConnectionAuthority authority;
    private final ProviderConnectionRules rules;
    private final ProviderConnectionAuditWriter auditWriter;
    private final ProviderConnectionViewMapper viewMapper;
    private final ProviderConnectionVerification verification;
    private final ProviderConnectionMutationService mutation;

    public ProviderConnectionService(
            ProviderConnectionRepository repository,
            ProviderConnectionAuditRepository auditRepository,
            com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository leaseRepository,
            ProviderCatalogService catalog,
            ApiInputTypeService apiTypes,
            com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService,
            ProviderCredentialAccess credentialAccess,
            tools.jackson.databind.ObjectMapper mapper,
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
        this.leaseRepository = leaseRepository;
        this.catalog = catalog;
        this.credentialService = credentialService;
        this.credentialAccess = credentialAccess;
        this.requestTemplates = requestTemplates;
        this.configService = configService;
        this.instanceIdentity = instanceIdentity;
        this.authority = new ProviderConnectionAuthority(repository, requesterAuthority,
                instanceIdentity, credentialAccess);
        this.rules = new ProviderConnectionRules(repository, apiTypes, outboundUrlPolicy, mapper,
                credentialService, credentialAccess, authority);
        this.auditWriter = new ProviderConnectionAuditWriter(auditRepository, credentialAccess,
                instanceIdentity);
        this.viewMapper = new ProviderConnectionViewMapper(apiTypes, credentialAccess,
                connectionProfiles, catalog, modelLimitRepository, rules);
        this.verification = new ProviderConnectionVerification(repository, catalog, credentialAccess,
                connectionProfiles, outboundUrlPolicy, httpExecutor, mapper, rules, authority, auditWriter);
        this.mutation = new ProviderConnectionMutationService(repository, catalog, apiTypes,
                credentialService, credentialAccess, requestTemplates, connectionProfiles,
                proxyPolicies, authority, rules, auditWriter, viewMapper);
    }

    @Transactional(readOnly = true)
    public List<ProviderConnectionView> listVisible() {
        return listVisibleEntities().stream().map(viewMapper::toView).toList();
    }

    @Transactional(readOnly = true)
    public List<ProviderConnection> listVisibleEntities() {
        String userId = authority.requireUserId();
        List<ProviderConnection> connections = new ArrayList<>();
        connections.addAll(repository.findByOwnerTypeAndOwnerId(ProviderConnection.OWNER_USER, userId));
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId != null && !workspaceId.isBlank()) {
            connections.addAll(repository.findByOwnerTypeAndOwnerId(
                    ProviderConnection.OWNER_WORKSPACE, workspaceId));
        }
        if (authority.isInstanceAdmin()) {
            connections.addAll(repository.findByOwnerTypeAndOwnerId(
                    ProviderConnection.OWNER_INSTANCE, instanceIdentity.ownerId()));
        }
        return connections;
    }

    public record ConfigExportView(UUID id, String providerId, String label, String ownerType,
                                   String ownerId, String baseUrl, String status, boolean enabled,
                                   String connectionKey, String apiTypeId, int apiTypeVersion,
                                   String modelDiscovery, String manualModels, String apiKey) {}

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

    @Transactional(readOnly = true)
    public long countForConfigExport() {
        return repository.count();
    }

    @Transactional(readOnly = true)
    public Optional<ProviderConnection> findReadyByKey(String ownerType, String ownerId,
                                                       String provider, String connectionKey) {
        return repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ownerType, ownerId, provider, connectionKey)
                .filter(connection -> connection.isEnabled()
                        && ProviderConnection.STATUS_READY.equals(connection.getStatus()));
    }

    @Transactional(readOnly = true)
    public Optional<ProviderConnection> findReadyForProfileScope(
            String profileScope, String userId, String workspaceId,
            String provider, String connectionKey) {
        Optional<ProviderConnection> own = Optional.empty();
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
        return mutation.create(input);
    }

    @Transactional
    public ProviderConnection create(ConnectionInput input, String apiTypeId, Integer apiTypeVersion) {
        return mutation.create(input, apiTypeId, apiTypeVersion);
    }

    @Transactional
    public ProviderConnection update(String id, ConnectionInput input) {
        return mutation.update(id, input);
    }

    public ProviderConnection verify(String id) {
        ProviderConnection connection = authority.requireVisible(id);
        authority.ensureCanManage(connection);
        return verification.verify(connection);
    }

    @Transactional
    public void delete(String id) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        authority.requireVisible(id);
        authority.ensureCanManage(connection);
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
        auditWriter.audit(connection, "DELETED", connection.getStatus(), "DELETED");
        logger.info("Provider connection deleted connectionId={} removedBindings={} removedDefaultTemplate={} "
                        + "bindingScopes={} removedProfiles={} sessionCount={}",
                connection.getId(), counts.removedBindings(), counts.removedDefaultTemplate(),
                counts.bindingScopes(), removedProfiles, sessionCount);
        repository.delete(connection);
    }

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

    @Transactional(readOnly = true)
    public java.util.Map<String, Object> deleteImpact(String id) {
        ProviderConnection connection = authority.requireVisible(id);
        authority.ensureCanManage(connection);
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
        return authority.requireVisible(id);
    }

    public ProviderConnection requireVisibleForRun(String id, String userId, String workspaceId) {
        return authority.requireVisibleForRun(id, userId, workspaceId);
    }

    public ProviderConnection requireUsable(String id) {
        return authority.requireUsable(id);
    }

    public ProviderConnection requireUsableForOwner(String id, String userId, String workspaceId) {
        return authority.requireUsableForOwner(id, userId, workspaceId);
    }

    public ProviderConnectionView view(ProviderConnection connection) {
        return viewMapper.toView(connection);
    }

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

    @Transactional(readOnly = true)
    public java.util.Map<String, Object> typeImpact(String id, String type, int version) {
        ProviderConnection connection = authority.requireVisible(id);
        authority.ensureCanManage(connection);
        catalog.supportedPair(connection.getProviderId(), type, version);
        return requestTemplates.impact(connection, type, version);
    }

    @Transactional
    public ProviderConnection updateType(String id, ConnectionInput input, String type, Integer version,
                                          Long expectedRevision, JsonNode defaultRef, boolean confirmed) {
        return mutation.updateType(id, input, type, version, expectedRevision, defaultRef, confirmed);
    }

    @Transactional
    public void recordConsumptionAudit(ProviderConnection connection, String userId, String workspaceId) {
        auditWriter.recordConsumptionAudit(connection, userId, workspaceId);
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

        public boolean hasChanges() {
            return label != null || apiKey != null || credentialId != null || baseUrl != null
                    || modelDiscovery != null || modelDiscoveryUrl != null
                    || manualModels != null || enabled != null
                    || transportHeaders != null || capabilityOverride != null
                    || proxySelection != null;
        }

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

    public record CapabilityOverrideInput(
            Boolean streaming, Boolean tools, Boolean vision, String evidence) {}

    public record ModelLimitInput(String provider, String model, Integer maxInflight,
                                  Long windowTokenBudget, Integer windowSeconds) {}

    public record ModelLimitView(String provider, String model, Integer maxInflight,
                                 Long windowTokenBudget, Integer windowSeconds) {}

    public static final class KeyInvalidException extends IllegalArgumentException {
        public KeyInvalidException(String message) { super(message); }
    }

    public static final class LabelInvalidException extends IllegalArgumentException {
        public LabelInvalidException(String message) { super(message); }
    }

    public static final class ModelDiscoveryUrlInvalidException extends IllegalArgumentException {
        public ModelDiscoveryUrlInvalidException(String message) { super(message); }
    }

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
