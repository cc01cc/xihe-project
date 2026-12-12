package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.policy.LimitSpec;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-side projection and limit persistence for provider connections. */
final class ProviderConnectionViewMapper {
    private final ApiInputTypeService apiTypes;
    private final ProviderCredentialAccess credentialAccess;
    private final ProviderConnectionProfileService connectionProfiles;
    private final ProviderCatalogService catalog;
    private final ProviderConnectionModelLimitRepository modelLimitRepository;
    private final ProviderConnectionRules rules;

    ProviderConnectionViewMapper(ApiInputTypeService apiTypes, ProviderCredentialAccess credentialAccess,
                                 ProviderConnectionProfileService connectionProfiles,
                                 ProviderCatalogService catalog,
                                 ProviderConnectionModelLimitRepository modelLimitRepository,
                                 ProviderConnectionRules rules) {
        this.apiTypes = apiTypes;
        this.credentialAccess = credentialAccess;
        this.connectionProfiles = connectionProfiles;
        this.catalog = catalog;
        this.modelLimitRepository = modelLimitRepository;
        this.rules = rules;
    }

    ProviderConnectionService.ProviderConnectionView toView(ProviderConnection connection) {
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
        return new ProviderConnectionService.ProviderConnectionView(
                connection.getId().toString(), connection.getProviderId(), connection.getLabel(),
                connection.getOwnerType(), connection.getOwnerId(), connection.getBaseUrl(),
                connection.getConnectionKey(), connection.getApiTypeId(), connection.getApiTypeVersion(),
                operation, hasKey, null, connection.isEnabled(), connection.getStatus(),
                connection.getLastVerifiedAt(), connection.getLastErrorCode(), connection.getRevision(),
                connection.getModelDiscovery(), rules.readManualModels(connection),
                connection.getCredentialId() == null ? null : connection.getCredentialId().toString(),
                connection.getMaxInflight(), connection.getMaxQueue(), connection.getWindowTokenBudget(),
                connection.getWindowSeconds(), modelLimitsOf(connection.getId()),
                connection.getModelDiscoveryUrl(),
                rules.isCrossOrigin(connection.getModelDiscovery(), connection.getBaseUrl(),
                        connection.getModelDiscoveryUrl()),
                connection.getModelDiscoveryUrlIgnoredReason(),
                capability.id(), capability.chat(), capability.streaming(),
                capability.tools(), capability.vision(), capability.embedding(),
                capability.evidence(), transportHeaders, connection.getProxySelection());
    }

    static ProviderConnectionProfileDocument.CapabilityOverrides capabilityOverrides(
            ProviderConnectionService.CapabilityOverrideInput input) {
        if (input == null) {
            return null;
        }
        return new ProviderConnectionProfileDocument.CapabilityOverrides(
                input.streaming(), input.tools(), input.vision());
    }

    void applyLimits(ProviderConnection connection, ProviderConnectionService.ConnectionInput input) {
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
            List<ProviderConnectionModelLimit> rows = new ArrayList<>();
            for (ProviderConnectionService.ModelLimitInput limit : input.modelLimits()) {
                if (limit == null || limit.provider() == null || limit.provider().isBlank()
                        || limit.model() == null || limit.model().isBlank()) {
                    throw new IllegalArgumentException("modelLimits entries need a provider and a model");
                }
                new LimitSpec(limit.maxInflight(), null, limit.windowTokenBudget(), limit.windowSeconds());
                ProviderConnectionModelLimit row = new ProviderConnectionModelLimit();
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

    private List<ProviderConnectionService.ModelLimitView> modelLimitsOf(UUID connectionId) {
        return modelLimitRepository.findByConnectionId(connectionId).stream()
                .map(row -> new ProviderConnectionService.ModelLimitView(row.getProvider(), row.getModel(),
                        row.getMaxInflight(), row.getWindowTokenBudget(), row.getWindowSeconds()))
                .toList();
    }
}
