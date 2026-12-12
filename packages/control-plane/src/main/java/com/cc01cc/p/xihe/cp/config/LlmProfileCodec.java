package com.cc01cc.p.xihe.cp.config;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;

@Component
public class LlmProfileCodec {
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ProviderConnectionService providerConnectionService;
    @Autowired
    private ConfigJpaRepository repo;
    public record LlmProfile(String providerId, String connectionKey, String model) {}
    public record EffectiveLlmProfile(LlmProfile profile, String profileScope) {}
    public record ResolvedLlmProfile(String providerId, String connectionKey, String model,
                                     String providerConnectionId, String connectionOwnerType,
                                     String connectionOwnerId, long connectionRevision,
                                     String profileScope) {}
    public record ProfileHit(String layer, UUID userId, UUID workspaceId) {}
    public LlmProfile parse(String raw) {
        return parseUnit(raw, "LLM profile");
    }
    public LlmProfile parseUnit(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", fieldName + " is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw invalidProfileUnit(fieldName);
        }
        String providerId = node.path("providerId").asText(null);
        String connectionKey = node.path("connectionKey").asText(null);
        String model = node.path("model").asText(null);
        if (providerId == null || providerId.isBlank()
                || connectionKey == null || connectionKey.isBlank()
                || model == null || model.isBlank()
                || node.size() != 3) {
            throw invalidProfileUnit(fieldName);
        }
        return new LlmProfile(providerId, connectionKey, model);
    }
    private CpApiException invalidProfileUnit(String fieldName) {
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                fieldName + " must be a complete providerId/connectionKey/model unit");
    }
    private CpApiException invalidLlmProfile() {
        return invalidProfileUnit("LLM profile");
    }
    public EffectiveLlmProfile effective(UUID userId, UUID workspaceId) {
        ConfigLayerResolver.LayerHit<LlmProfile> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer) && workspaceId == null) {
                return null;
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer) && userId == null) {
                return null;
            }
            Optional<ConfigEntity> row = findExisting(layer, "model-config", "profile", userId, workspaceId);
            if (row.isEmpty()) {
                return null;
            }
            String raw = row.get().getConfigValue();
            return raw == null || raw.isBlank() ? null : parse(raw);
        });
        return new EffectiveLlmProfile(hit.value(), hit.layer());
    }
    public ResolvedLlmProfile resolve(UUID userId, UUID workspaceId) {
        EffectiveLlmProfile effective = effective(userId, workspaceId);
        if (effective.profile() == null) {
            return null;
        }
        LlmProfile profile = effective.profile();
        ProviderConnection connection =
                strictResolveConnection(profile, effective.profileScope(), userId, workspaceId);
        if (connection == null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "LLM_PROFILE_CONFLICT",
                    "No usable provider connection matches the profile");
        }
        return new ResolvedLlmProfile(
                profile.providerId(), profile.connectionKey(), profile.model(),
                connection.getId().toString(), connection.getOwnerType(), connection.getOwnerId(),
                connection.getRevision(), effective.profileScope());
    }
    private ProviderConnection strictResolveConnection(LlmProfile profile, String profileScope,
                                                       UUID userId, UUID workspaceId) {
        if (!"workspace".equals(profileScope) && !"workspace-default".equals(profileScope)
                && !"user".equals(profileScope) && !"instance".equals(profileScope)) {
            return null;
        }
        return providerConnectionService.findReadyForProfileScope(profileScope,
                userId == null ? null : userId.toString(),
                workspaceId == null ? null : workspaceId.toString(),
                profile.providerId(), profile.connectionKey()).orElse(null);
    }
    public List<ProfileHit> profileImpact(String providerId, String connectionKey,
            String ownerType, UUID ownerId) {
        List<ProfileHit> hits = new ArrayList<>();
        for (ConfigEntity row : repo.findByLayerAndDomain("instance", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && targetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                hits.add(new ProfileHit("instance", null, null));
            }
        }
        for (ConfigEntity row : repo.findByLayerAndDomain("user", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && targetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                var hit = new ProfileHit("user", row.getUserId(), null);
                if (profileOwnedByDeletedConnection(hit, ownerType, ownerId)) {
                    hits.add(hit);
                }
            }
        }
        for (ConfigEntity row : repo.findByLayerAndDomain("workspace", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && targetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                var hit = new ProfileHit("workspace", null, row.getWorkspaceId());
                if (profileOwnedByDeletedConnection(hit, ownerType, ownerId)) {
                    hits.add(hit);
                }
            }
        }
        for (ConfigEntity row : repo.findByLayerAndDomain("workspace-default", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && targetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                hits.add(new ProfileHit("workspace-default", null, null));
            }
        }
        return hits;
    }
    boolean targetsConnection(String raw, String providerId, String connectionKey) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            LlmProfile profile = parse(raw);
            return profile.providerId().equals(providerId) && profile.connectionKey().equals(connectionKey);
        } catch (CpApiException malformed) {
            return false;
        }
    }
    private boolean profileOwnedByDeletedConnection(ProfileHit hit, String ownerType, UUID ownerId) {
        if ("instance".equals(hit.layer()) || "workspace-default".equals(hit.layer())) {
            return true;
        }
        if ("user".equals(hit.layer())) {
            return "USER".equalsIgnoreCase(ownerType) && ownerId != null && ownerId.equals(hit.userId());
        }
        return "WORKSPACE".equalsIgnoreCase(ownerType) && ownerId != null && ownerId.equals(hit.workspaceId());
    }
    private Optional<ConfigEntity> findExisting(String layer, String domain, String key,
                                                UUID userId, UUID workspaceId) {
        return switch (layer) {
            case "instance" -> repo.findByLayerAndDomainAndConfigKey("instance", domain, key);
            case "workspace-default" -> repo.findByLayerAndDomainAndConfigKey("workspace-default", domain, key);
            case "user" -> repo.findByUserIdAndDomainAndConfigKey(userId, domain, key);
            case "workspace" -> repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key);
            default -> Optional.empty();
        };
    }
}
