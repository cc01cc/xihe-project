package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class EmbeddingProfileService {
    public static final String DOMAIN = "embedding";
    public static final String FIXED_MODEL = "tongyi-embedding-vision-flash-2026-03-06";
    public static final int FIXED_DIMENSION = 768;
    static final String EMBEDDING_TYPE_ID = "dashscope-multimodal-embedding";
    static final int EMBEDDING_TYPE_VERSION = 1;
    private final ConfigJpaRepository configs;
    private final ProviderConnectionRepository connections;
    private final EnvOverlayRegistry envOverlay;
    private final ObjectMapper json;
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity;
    public record LayerProfile(String providerId, String connectionKey, String model) {
    }
    public record ResolvedProfile(
            UUID workspaceId,
            UUID userId,
            String connectionOwnerType,
            String connectionOwnerId,
            String providerConnectionId,
            String providerId,
            String connectionKey,
            long connectionRevision,
            String apiTypeId,
            int apiTypeVersion,
            String modelId,
            int dimension,
            String profileScope,
            String connectionOwnerScope,
            String modelSource) {
    }
    public LayerProfile parseProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = json.readTree(raw);
        } catch (Exception e) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Embedding profile is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw invalidProfile();
        }
        String providerId = node.path("providerId").asText(null);
        String connectionKey = node.path("connectionKey").asText(null);
        String model = node.path("model").asText(null);
        if (isBlank(providerId) || isBlank(connectionKey) || isBlank(model)) {
            throw invalidProfile();
        }
        if (node.size() != 3) {
            throw invalidProfile();
        }
        if (!FIXED_MODEL.equals(model)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "EMBEDDING_MODEL_UNSUPPORTED", "Embedding model is not supported");
        }
        return new LayerProfile(providerId, connectionKey, model);
    }
    public EffectiveProfile effectiveProfile(UUID userId, UUID workspaceId) {
        ConfigLayerResolver.LayerHit<LayerProfile> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
                return workspaceId == null ? null : readLayer("workspace", workspaceId);
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer)) {
                return userId == null ? null : readLayer("user", userId);
            }
            return readInstanceLikeLayer(layer);
        });
        return checkEnv(new EffectiveProfile(hit.value(), hit.layer()));
    }
    public record EffectiveProfile(LayerProfile profile, String profileScope) {
    }
    public ResolvedProfile resolve(UUID userId, UUID workspaceId) {
        EffectiveProfile effective = effectiveProfile(userId, workspaceId);
        if (effective.profile() == null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "EMBEDDING_PROFILE_REQUIRED", "No embedding profile is configured");
        }
        LayerProfile profile = effective.profile();
        ProviderConnection connection = null;
        if (("workspace".equals(effective.profileScope())
                || "workspace-default".equals(effective.profileScope())) && workspaceId != null) {
            connection = findOwningConnection("WORKSPACE", workspaceId.toString(), profile);
        } else if (("user".equals(effective.profileScope()) || "instance".equals(effective.profileScope()))
                && userId != null) {
            connection = findOwningConnection("USER", userId.toString(), profile);
        }
        if (connection == null) {
            connection = findOwningConnection("INSTANCE",
                    instanceIdentity.ownerId(), profile);
        }
        if (connection == null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "EMBEDDING_PROFILE_CONFLICT", "No usable embedding connection matches the profile");
        }
        if (!FIXED_MODEL.equals(profile.model())) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "EMBEDDING_MODEL_UNSUPPORTED", "Embedding model is not supported");
        }
        if (!EMBEDDING_TYPE_ID.equals(connection.getApiTypeId())
                || connection.getApiTypeVersion() != EMBEDDING_TYPE_VERSION) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "EMBEDDING_PROFILE_CONFLICT", "Connection API Type is not the embedding type");
        }
        return new ResolvedProfile(
                workspaceId,
                userId,
                connection.getOwnerType(),
                connection.getOwnerId(),
                connection.getId().toString(),
                connection.getProviderId(),
                connection.getConnectionKey(),
                connection.getRevision(),
                connection.getApiTypeId(),
                connection.getApiTypeVersion(),
                profile.model(),
                FIXED_DIMENSION,
                effective.profileScope(),
                connection.getOwnerType().toLowerCase(java.util.Locale.ROOT),
                "profile");
    }
    public EmbeddingProfileService(ConfigJpaRepository configs,
                                   ProviderConnectionRepository connections,
                                   EnvOverlayRegistry envOverlay,
                                   ObjectMapper json,
                                   com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity) {
        this.configs = configs;
        this.connections = connections;
        this.envOverlay = envOverlay;
        this.json = json;
        this.instanceIdentity = instanceIdentity;
    }
    private LayerProfile readInstanceLikeLayer(String layer) {
        Optional<ConfigEntity> entity =
                configs.findByLayerAndDomainAndConfigKey(layer, DOMAIN, "profile");
        return entity.map(e -> parseProfile(e.getConfigValue())).orElse(null);
    }
    private LayerProfile readLayer(String layer, UUID ownerId) {
        Optional<ConfigEntity> entity;
        if ("workspace".equals(layer)) {
            entity = configs.findByWorkspaceIdAndDomainAndConfigKey(ownerId, DOMAIN, "profile");
        } else {
            entity = configs.findByUserIdAndDomainAndConfigKey(ownerId, DOMAIN, "profile");
        }
        String raw = entity.map(ConfigEntity::getConfigValue).orElse(null);
        if (raw == null) {
            return null;
        }
        return parseProfile(raw);
    }
    private LayerProfile readInstanceLayer() {
        return readInstanceLikeLayer("instance");
    }
    private ProviderConnection findOwningConnection(String ownerType, String ownerId, LayerProfile profile) {
        ProviderConnection connection = connections
                .findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ownerType, ownerId, profile.providerId(), profile.connectionKey())
                .orElse(null);
        if (connection == null || !connection.isEnabled()
                || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            return null;
        }
        return connection;
    }
    private EffectiveProfile checkEnv(EffectiveProfile effective) {
        Map<String, String> overrides = envOverlay.activeOverrides(DOMAIN);
        String envModel = overrides.get("model");
        if (envModel == null) {
            return effective;
        }
        if (effective.profile() != null && !FIXED_MODEL.equals(effective.profile().model())) {
            throw conflictEnv();
        }
        if (!FIXED_MODEL.equals(envModel)) {
            throw conflictEnv();
        }
        return effective;
    }
    private CpApiException conflictEnv() {
        return new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                "EMBEDDING_PROFILE_CONFLICT",
                "XIHE_EMBEDDING_MODEL does not match the supported embedding model");
    }
    private CpApiException invalidProfile() {
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Embedding profile must be a complete providerId/connectionKey/model unit");
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
    public Map<String, Object> describe(ResolvedProfile profile) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("workspaceId", profile.workspaceId() == null ? null : profile.workspaceId().toString());
        view.put("userId", profile.userId() == null ? null : profile.userId().toString());
        view.put("connectionOwnerType", profile.connectionOwnerType());
        view.put("connectionOwnerId", profile.connectionOwnerId());
        view.put("providerId", profile.providerId());
        view.put("connectionKey", profile.connectionKey());
        view.put("providerConnectionId", profile.providerConnectionId());
        view.put("connectionOwnerScope", profile.connectionOwnerScope());
        view.put("connectionRevision", profile.connectionRevision());
        view.put("apiTypeId", profile.apiTypeId());
        view.put("apiTypeVersion", profile.apiTypeVersion());
        view.put("modelId", profile.modelId());
        view.put("dimension", profile.dimension());
        view.put("profileScope", profile.profileScope());
        view.put("modelSource", profile.modelSource());
        return view;
    }
}
