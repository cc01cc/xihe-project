package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Create/update/type-change mutations for provider connections. */
final class ProviderConnectionMutationService {
    private final ProviderConnectionRepository repository;
    private final ProviderCatalogService catalog;
    private final ApiInputTypeService apiTypes;
    private final CredentialService credentialService;
    private final ProviderCredentialAccess credentialAccess;
    private final com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates;
    private final ProviderConnectionProfileService connectionProfiles;
    private final ProxyPolicyService proxyPolicies;
    private final ProviderConnectionAuthority authority;
    private final ProviderConnectionRules rules;
    private final ProviderConnectionAuditWriter auditWriter;
    private final ProviderConnectionViewMapper viewMapper;

    ProviderConnectionMutationService(ProviderConnectionRepository repository,
                                      ProviderCatalogService catalog, ApiInputTypeService apiTypes,
                                      CredentialService credentialService,
                                      ProviderCredentialAccess credentialAccess,
                                      com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates,
                                      ProviderConnectionProfileService connectionProfiles,
                                      ProxyPolicyService proxyPolicies,
                                      ProviderConnectionAuthority authority,
                                      ProviderConnectionRules rules,
                                      ProviderConnectionAuditWriter auditWriter,
                                      ProviderConnectionViewMapper viewMapper) {
        this.repository = repository;
        this.catalog = catalog;
        this.apiTypes = apiTypes;
        this.credentialService = credentialService;
        this.credentialAccess = credentialAccess;
        this.requestTemplates = requestTemplates;
        this.connectionProfiles = connectionProfiles;
        this.proxyPolicies = proxyPolicies;
        this.authority = authority;
        this.rules = rules;
        this.auditWriter = auditWriter;
        this.viewMapper = viewMapper;
    }

    ProviderConnection create(ProviderConnectionService.ConnectionInput input) {
        return create(input, null, null);
    }

    ProviderConnection create(ProviderConnectionService.ConnectionInput input, String apiTypeId,
                              Integer apiTypeVersion) {
        String userId = authority.requireUserId();
        String scope = authority.normalizeScope(input.scope());
        String ownerId = authority.resolveOwnerId(scope, userId);
        String connectionKey = rules.requireConnectionKey(input.connectionKey());
        ProviderCatalogService.ApiTypeRef defaultType = catalog.defaultApiType(input.providerId());
        if (apiTypeId != null && apiTypeVersion != null) {
            catalog.supportedPair(input.providerId(), apiTypeId, apiTypeVersion);
            defaultType = new ProviderCatalogService.ApiTypeRef(apiTypeId, apiTypeVersion,
                    apiTypes.operation(apiTypeId, apiTypeVersion));
        }
        JsonNode pair = catalog.supportedPair(input.providerId(), defaultType.apiTypeId(), defaultType.version());
        String baseUrl = rules.normalizeBaseUrl(input.baseUrl(), pair);
        rules.validateBaseUrl(baseUrl, defaultType.apiTypeId(), defaultType.version());
        String apiKey = rules.blankToNull(input.apiKey());
        String credentialId = rules.blankToNull(input.credentialId());
        if (apiKey != null && credentialId != null) {
            throw new IllegalArgumentException("apiKey and credentialId are mutually exclusive");
        }
        if (catalog.requiresCredential(input.providerId()) && apiKey == null && credentialId == null) {
            throw new IllegalArgumentException("Provider requires an API key");
        }
        if (repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                scope, ownerId, input.providerId(), connectionKey).isPresent()) {
            throw new ProviderConnectionService.KeyConflictException(
                    "A connection already exists for this provider, key and scope");
        }
        String label = rules.requireLabel(input.label());
        String modelDiscovery = rules.requireModelDiscovery(
                input.modelDiscovery() == null || input.modelDiscovery().isBlank()
                ? pair.path("modelDiscovery").asText("remote-models")
                : input.modelDiscovery());
        String modelDiscoveryUrl = null;
        String modelDiscoveryUrlIgnoredReason = null;
        if (input.modelDiscoveryUrl() != null && !input.modelDiscoveryUrl().isBlank()) {
            if (ModelDiscoveryProfile.parse(modelDiscovery).usesDiscoveryUrl()) {
                modelDiscoveryUrl = rules.requireModelDiscoveryUrl(input.modelDiscoveryUrl());
            } else {
                modelDiscoveryUrlIgnoredReason = ProviderConnectionRules.ignoredReason(modelDiscovery);
            }
        }
        rules.requireUniqueLabel(scope, ownerId, input.providerId(), label, null);
        UUID linkedCredentialId = rules.resolveCredentialLink(apiKey, credentialId, scope, userId,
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
        connection.setManualModels(rules.serializeModels(input.manualModels()));
        ProviderConnection saved = rules.saveAndFlushTranslatingLabelConflict(connection);
        auditWriter.audit(saved, "CREATED", null, saved.getStatus());
        connectionProfiles.persistDerived(saved, input.transportHeaders(),
                ProviderConnectionViewMapper.capabilityOverrides(input.capabilityOverride()));
        return saved;
    }

    ProviderConnection update(String id, ProviderConnectionService.ConnectionInput input) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        authority.requireVisible(id);
        authority.ensureCanManage(connection);
        String originalBaseUrl = connection.getBaseUrl();
        String originalModelDiscoveryUrl = connection.getModelDiscoveryUrl();
        if (input.connectionKey() != null
                && !input.connectionKey().equals(connection.getConnectionKey())) {
            throw new ProviderConnectionService.KeyImmutableException("Connection key cannot be changed");
        }
        if (input.label() != null) {
            String label = rules.requireLabel(input.label());
            rules.requireUniqueLabel(connection.getOwnerType(), connection.getOwnerId(),
                    connection.getProviderId(), label, connection.getId());
            connection.setLabel(label);
        }
        if (input.baseUrl() != null) {
            String baseUrl = rules.normalizeBaseUrl(input.baseUrl(), catalog.supportedPair(
                    connection.getProviderId(), connection.getApiTypeId(), connection.getApiTypeVersion()));
            rules.validateBaseUrl(baseUrl, connection.getApiTypeId(), connection.getApiTypeVersion());
            connection.setBaseUrl(baseUrl);
        }
        if (input.modelDiscovery() != null && !input.modelDiscovery().isBlank()) {
            connection.setModelDiscovery(rules.requireModelDiscovery(input.modelDiscovery()));
        }
        connection.setModelDiscoveryUrlIgnoredReason(null);
        if (input.modelDiscoveryUrl() != null) {
            if (input.modelDiscoveryUrl().isBlank()) {
                if (ModelDiscoveryProfile.parse(connection.getModelDiscovery()).usesDiscoveryUrl()) {
                    connection.setModelDiscoveryUrl(null);
                } else if (connection.getModelDiscoveryUrl() != null) {
                    connection.setModelDiscoveryUrlIgnoredReason(
                            ProviderConnectionRules.ignoredReason(connection.getModelDiscovery()));
                }
            } else if (ModelDiscoveryProfile.parse(
                    connection.getModelDiscovery()).usesDiscoveryUrl()) {
                connection.setModelDiscoveryUrl(rules.requireModelDiscoveryUrl(input.modelDiscoveryUrl()));
            } else {
                connection.setModelDiscoveryUrlIgnoredReason(
                        ProviderConnectionRules.ignoredReason(connection.getModelDiscovery()));
            }
        } else if (!ModelDiscoveryProfile.parse(
                connection.getModelDiscovery()).usesDiscoveryUrl()
                && connection.getModelDiscoveryUrl() != null) {
            connection.setModelDiscoveryUrlIgnoredReason(
                    ProviderConnectionRules.ignoredReason(connection.getModelDiscovery()));
        }
        if (input.manualModels() != null) {
            connection.setManualModels(rules.serializeModels(input.manualModels()));
        }
        String apiKey = rules.blankToNull(input.apiKey());
        String credentialId = rules.blankToNull(input.credentialId());
        if (apiKey != null && credentialId != null) {
            throw new IllegalArgumentException("apiKey and credentialId are mutually exclusive");
        }
        if (credentialId != null) {
            UUID linked = rules.requireCredentialId(credentialId);
            if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
                authority.requireInstanceOwnCredential(linked, authority.requireUserId());
            } else {
                credentialAccess.requireUsable(linked, authority.requireUserId(),
                        TenantContext.getWorkspaceId());
            }
            connection.setCredentialId(linked);
        }
        if (apiKey != null) {
            UUID linked = credentialService.create(
                    new com.cc01cc.p.xihe.cp.credentials.CredentialService.CreateRequest(
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER,
                            authority.requireUserId(),
                            connection.getLabel(),
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.KIND_TOKEN,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.TIER_LEASE,
                            com.cc01cc.p.xihe.cp.credentials.CredentialService.SecretPayload.ofToken(apiKey)),
                    authority.requireUserId()).getId();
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
            viewMapper.applyLimits(connection, input);
        }
        if (rules.originChanged(connection, originalBaseUrl, originalModelDiscoveryUrl)
                && ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && !authority.isInstanceAdmin()) {
            throw ProviderConnectionAuthority.forbidden(
                    "Changing a shared provider origin requires instance administrator permission");
        }
        ProviderConnection saved = rules.saveAndFlushTranslatingLabelConflict(connection);
        auditWriter.audit(saved, "UPDATED", null, saved.getStatus());
        connectionProfiles.persistDerived(saved, input.transportHeaders(),
                ProviderConnectionViewMapper.capabilityOverrides(input.capabilityOverride()));
        return saved;
    }

    ProviderConnection updateType(String id, ProviderConnectionService.ConnectionInput input, String type,
                                  Integer version, Long expectedRevision, JsonNode defaultRef,
                                  boolean confirmed) {
        ProviderConnection connection = requestTemplates.lockConnection(id);
        authority.requireVisible(id);
        authority.ensureCanManage(connection);
        if (expectedRevision != null && connection.getRevision() != expectedRevision) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.conflict(
                    "CONNECTION_REVISION_CHANGED", "Refresh the impact preview");
        }
        boolean changed = type != null
                && (!connection.getApiTypeId().equals(type) || connection.getApiTypeVersion() != version);
        if (changed && (expectedRevision == null || !confirmed
                || ("chat".equals(apiTypes.operation(type, version)) && defaultRef == null))) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid(
                    "Type change requires revision, confirmation and compatible default");
        }
        long previous = connection.getRevision();
        if (type != null) {
            catalog.supportedPair(connection.getProviderId(), type, version);
            connection.setApiTypeId(type);
            connection.setApiTypeVersion(version);
            rules.validateBaseUrl(connection.getBaseUrl(), type, version);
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
}
