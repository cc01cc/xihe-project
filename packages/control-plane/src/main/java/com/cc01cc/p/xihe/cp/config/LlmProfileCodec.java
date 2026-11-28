package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository;

/**
 * LLM profile parsing and whole-unit shape validation.
 *
 * <p>The codec owns the {@code providerId/connectionKey/model} wire unit; resolution against
 * provider connections and profile impact scans stay in this class as they are added.</p>
 */
@Component
public class LlmProfileCodec {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProviderConnectionService providerConnectionService;

    @Autowired
    private ConfigJpaRepository repo;

    @Value("${cp.llm.profile-legacy-connection-fallback:false}")
    private boolean legacyConnectionFallback;

    /** One complete model-config default profile unit. */
    public record LlmProfile(String providerId, String connectionKey, String model) {}

    /** Effective profile with the config layer it resolved from. */
    public record EffectiveLlmProfile(LlmProfile profile, String profileScope) {}

    /** Effective profile resolved to a concrete ready connection. */
    public record ResolvedLlmProfile(String providerId, String connectionKey, String model,
                                     String providerConnectionId, String connectionOwnerType,
                                     String connectionOwnerId, long connectionRevision,
                                     String profileScope) {}

    /** A profile row that points at the deleted connection, with its scope. */
    public record ProfileHit(String layer, UUID userId, UUID workspaceId) {}

    /**
     * Parse and validate one layer's `profile` value. Empty/absent means the
     * layer inherits; anything present must be the complete three-field unit
     * (no partial writes, no field merging — decision #4).
     */
    public LlmProfile parse(String raw) {
        return parseUnit(raw, "LLM profile");
    }

    /**
     * PLAN-0523 T2.1: shared whole-unit parser for the identical
     * providerId/connectionKey/model shape used by `profile` and
     * `imageProfile`.
     */
    public LlmProfile parseUnit(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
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

    /**
     * Effective whole-layer profile: workspace wins whole, else user, else
     * instance; layers never merge fields and a blank row counts as absent.
     */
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

    /**
     * Resolve the effective profile to a concrete usable connection in the
     * profile's own layer (decision #4, 2026-10-26): workspace -> workspace,
     * user -> user, instance -> the consuming user's USER connection. A profile
     * that cannot be resolved fails with LLM_PROFILE_CONFLICT instead of
     * silently falling back to another owner. The transition switch restores
     * the legacy workspace->user fallback.
     */
    public ResolvedLlmProfile resolve(UUID userId, UUID workspaceId) {
        EffectiveLlmProfile effective = effective(userId, workspaceId);
        if (effective.profile() == null) {
            return null;
        }
        LlmProfile profile = effective.profile();
        ProviderConnection connection = legacyConnectionFallback
                ? legacyResolveConnection(profile, userId, workspaceId)
                : strictResolveConnection(profile, effective.profileScope(), userId, workspaceId);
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
        // D-922 / task-152: the connection belongs to the profile's layer (workspace profile ->
        // WORKSPACE, user or instance profile -> consuming USER per T1.5); INSTANCE is the last
        // fallback. There is no cross-layer workspace<->user search.
        if (!"workspace".equals(profileScope) && !"workspace-default".equals(profileScope)
                && !"user".equals(profileScope) && !"instance".equals(profileScope)) {
            return null;
        }
        return providerConnectionService.findReadyForProfileScope(profileScope,
                userId == null ? null : userId.toString(),
                workspaceId == null ? null : workspaceId.toString(),
                profile.providerId(), profile.connectionKey()).orElse(null);
    }

    private ProviderConnection legacyResolveConnection(LlmProfile profile, UUID userId,
                                                       UUID workspaceId) {
        ProviderConnection connection = workspaceId == null ? null
                : providerConnectionService.findReadyByKey(
                        ProviderConnection.OWNER_WORKSPACE, workspaceId.toString(),
                        profile.providerId(), profile.connectionKey()).orElse(null);
        if (connection == null && userId != null) {
            connection = providerConnectionService.findReadyByKey(
                    ProviderConnection.OWNER_USER, userId.toString(),
                    profile.providerId(), profile.connectionKey()).orElse(null);
        }
        return connection;
    }

    /**
     * PLAN-0505 delete-impact profile scan (T2.1): rows in the instance, user
     * and workspace layers whose {@code profile} unit points at this
     * connection (providerId + connectionKey match, owner-correlated for the
     * user/workspace layers — see {@link #profileOwnedByDeletedConnection}).
     * Malformed rows are skipped. Read-only.
     */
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
        // PLAN-0766: the shared default layer is global (same shape as the instance layer).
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
            // A malformed profile row is skipped (M1): it neither counts as a
            // hit nor blocks the delete; the row stays for its owner to fix.
            return false;
        }
    }

    /**
     * PLAN-0505 review fix (decision #1 supersede): {@code connectionKey} is
     * only unique per {@code (owner_type, owner_id, provider_id)} and a
     * user/workspace profile resolves against its OWNER's own connection
     * ({@code findReadyByKey} in the row owner's scope), so a same-key row of
     * another user points at a different, surviving connection. Only the
     * instance layer is global; user/workspace rows count as hits only when
     * their owner scope matches the deleted connection's owner.
     */
    private boolean profileOwnedByDeletedConnection(ProfileHit hit, String ownerType, UUID ownerId) {
        if ("instance".equals(hit.layer()) || "workspace-default".equals(hit.layer())) {
            // PLAN-0766: the workspace-default layer is one deployment-wide row set, global
            // in exactly the same sense as the instance layer.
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
