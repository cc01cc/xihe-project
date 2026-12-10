package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.FirstRunContentSeeder;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Gives a verified chat connection one idempotent chance to become the default model.
 *
 * <p>This is a post-verify finalizer, not the provider verifier itself: it never probes the
 * provider and never changes connection status. It only fills empty configuration when the
 * answer is unambiguous. A missing profile is written only when the same provider has exactly
 * one enabled READY chat connection in the connection's own scope. Existing profiles are
 * deliberately treated as intent and never overwritten.</p>
 */
@Service
public class ProviderVerificationFinalizer {

    private static final Logger logger = LoggerFactory.getLogger(ProviderVerificationFinalizer.class);
    private static final String MODEL_CONFIG = "model-config";
    private static final String PROFILE = "profile";
    private static final String AGENT_CONFIG = "agent-config";
    private static final String DEFAULT_AGENT_KEY = "defaultAgentPrincipalId";
    private static final String FIRST_RUN_LEAD_NAME = "Lead";

    private final ProviderConnectionRepository connections;
    private final ApiInputTypeService apiTypes;
    private final ProviderCatalogService catalog;
    private final ConfigService configService;
    private final FirstRunContentSeeder seeder;
    private final UserRepository users;
    private final AgentPrincipalRepository principals;
    private final AgentPrincipalService agentPrincipalService;
    private final ObjectMapper objectMapper;

    public ProviderVerificationFinalizer(
            ProviderConnectionRepository connections,
            ApiInputTypeService apiTypes,
            ProviderCatalogService catalog,
            ConfigService configService,
            FirstRunContentSeeder seeder,
            UserRepository users,
            AgentPrincipalRepository principals,
            AgentPrincipalService agentPrincipalService,
            ObjectMapper objectMapper) {
        this.connections = connections;
        this.apiTypes = apiTypes;
        this.catalog = catalog;
        this.configService = configService;
        this.seeder = seeder;
        this.users = users;
        this.principals = principals;
        this.agentPrincipalService = agentPrincipalService;
        this.objectMapper = objectMapper;
    }

    /**
     * The result is suitable for logs and tests. A repeated verify must be a stable no-op:
     * {@code profileUpdated=false} and {@code agentsUpdated=0} once the finalizer's writes exist.
     */
    public record Result(
            boolean profileUpdated,
            int agentsUpdated,
            boolean defaultAgentUpdated,
            String profileLayer,
            String model,
            String reason) {

        static Result skipped(String reason) {
            return new Result(false, 0, false, null, null, reason);
        }
    }

    @Transactional
    public Result finalizeAfterVerify(ProviderConnection connection) {
        if (connection == null || !connection.isEnabled()
                || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            return Result.skipped("NOT_READY");
        }
        if (!isChat(connection)) {
            return Result.skipped("NOT_CHAT");
        }

        List<ProviderConnection> readyChat = connections
                .findByOwnerTypeAndOwnerIdAndProviderId(
                        connection.getOwnerType(), connection.getOwnerId(), connection.getProviderId())
                .stream()
                .filter(ProviderConnection::isEnabled)
                .filter(candidate -> ProviderConnection.STATUS_READY.equals(candidate.getStatus()))
                .filter(this::isChat)
                .toList();
        if (readyChat.size() != 1) {
            return Result.skipped("PROVIDER_CONNECTION_AMBIGUOUS");
        }

        Scope scope = profileScope(connection);
        if (scope == null) {
            return Result.skipped("PROFILE_LAYER_UNSUPPORTED");
        }

        String model = modelFor(connection);
        boolean profileUpdated = false;
        if (model != null && profileMissing(scope)) {
            writeProfile(scope, connection, model);
            profileUpdated = true;
        }

        int agentsUpdated = repairSeededAgentModels(connection.getProviderId());
        boolean defaultAgentUpdated = repairDefaultAgent(scope);
        if (profileUpdated || agentsUpdated > 0 || defaultAgentUpdated) {
            logger.info("provider verify finalizer connectionId={} provider={} profileUpdated={} "
                            + "profileLayer={} model={} agentsUpdated={} defaultAgentUpdated={}",
                    connection.getId(), connection.getProviderId(), profileUpdated,
                    scope.profileLayer(), model, agentsUpdated, defaultAgentUpdated);
        }
        return new Result(profileUpdated, agentsUpdated, defaultAgentUpdated,
                scope.profileLayer(), model, null);
    }

    private boolean isChat(ProviderConnection connection) {
        try {
            return "chat".equals(apiTypes.operation(
                    connection.getApiTypeId(), connection.getApiTypeVersion()));
        } catch (RuntimeException unknownType) {
            return false;
        }
    }

    private Scope profileScope(ProviderConnection connection) {
        UUID workspaceId = uuidOrNull(TenantContext.getWorkspaceId());
        return switch (connection.getOwnerType()) {
            case ProviderConnection.OWNER_USER -> {
                UUID userId = uuidOrNull(connection.getOwnerId());
                yield userId == null ? null : new Scope("user", userId, null, userId, workspaceId);
            }
            // model-config is intentionally not writable at the workspace layer. A workspace
            // connection remains usable through explicit Session/Agent binding, but it has no
            // profile layer this finalizer could honestly write.
            case ProviderConnection.OWNER_WORKSPACE -> null;
            case ProviderConnection.OWNER_INSTANCE -> {
                UUID actor = uuidOrNull(TenantContext.getUserId());
                yield new Scope("instance", null, null, actor, workspaceId);
            }
            default -> null;
        };
    }

    private boolean profileMissing(Scope scope) {
        try {
            return configService.effectiveLlmProfile(
                    scope.checkUserId(), scope.checkWorkspaceId()).profile() == null;
        } catch (RuntimeException invalidExistingProfile) {
            // An existing malformed profile is still an existing instruction. Never replace it.
            logger.warn("provider verify finalizer left the existing profile untouched layer={} "
                            + "reason={}", scope.profileLayer(),
                    invalidExistingProfile.getClass().getSimpleName());
            return false;
        }
    }

    private void writeProfile(Scope scope, ProviderConnection connection, String model) {
        Map<String, String> profile = new LinkedHashMap<>();
        profile.put("providerId", connection.getProviderId());
        profile.put("connectionKey", connection.getConnectionKey());
        profile.put("model", model);
        try {
            configService.putLayer(scope.profileLayer(), MODEL_CONFIG,
                    Map.of(PROFILE, objectMapper.writeValueAsString(profile)),
                    "provider-verify-finalizer", scope.profileUserId(), scope.profileWorkspaceId());
        } catch (Exception serializationFailure) {
            throw new IllegalStateException("Cannot serialize the verified model profile",
                    serializationFailure);
        }
    }

    private String modelFor(ProviderConnection connection) {
        String manual = firstManualModel(connection);
        if (manual != null) {
            return manual;
        }
        try {
            JsonNode definition = catalog.require(connection.getProviderId());
            String declared = firstModel(definition.get("defaultModel"));
            if (declared == null) {
                declared = firstModel(definition.get("models"));
            }
            if (declared == null) {
                JsonNode pairs = definition.get("supportedApiTypes");
                if (pairs != null && pairs.isArray()) {
                    for (JsonNode pair : pairs) {
                        if (connection.getApiTypeId().equals(pair.path("apiTypeId").asText())
                                && connection.getApiTypeVersion() == pair.path("version").asInt()) {
                            declared = firstModel(pair.get("defaultModel"));
                            if (declared == null) {
                                declared = firstModel(pair.get("models"));
                            }
                            break;
                        }
                    }
                }
            }
            return declared;
        } catch (RuntimeException unavailable) {
            logger.warn("provider verify finalizer found no catalog model provider={}",
                    connection.getProviderId());
            return null;
        }
    }

    private String firstManualModel(ProviderConnection connection) {
        String raw = connection.getManualModels();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode models = objectMapper.readTree(raw);
            return firstModel(models);
        } catch (Exception invalid) {
            return null;
        }
    }

    private String firstModel(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isTextual()) {
            String value = node.asText("").trim();
            return value.isEmpty() ? null : value;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                String value = firstModel(item);
                if (value != null) {
                    return value;
                }
            }
            return null;
        }
        if (node.isObject()) {
            for (String field : List.of("id", "model", "name")) {
                String value = firstModel(node.get(field));
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    private int repairSeededAgentModels(String providerId) {
        User owner = currentUser();
        if (owner == null) {
            return 0;
        }
        try {
            return seeder.applyModelIntentToSeededSubjects(owner, providerId);
        } catch (RuntimeException failure) {
            logger.warn("provider verify finalizer could not bind seeded agent models provider={} "
                            + "errorType={}", providerId, failure.getClass().getSimpleName());
            return 0;
        }
    }

    private boolean repairDefaultAgent(Scope scope) {
        UUID workspaceId = scope.checkWorkspaceId();
        UUID actor = scope.checkUserId();
        if (workspaceId == null || actor == null) {
            return false;
        }
        String existing = configService.resolve(
                AGENT_CONFIG, DEFAULT_AGENT_KEY, actor, workspaceId);
        if (existing != null && !existing.isBlank()) {
            return false;
        }
        User owner = currentUser();
        if (owner == null) {
            return false;
        }
        for (AgentPrincipal principal : principals.findByCreatedByUserId(owner.getId().toString())) {
            if (!FIRST_RUN_LEAD_NAME.equals(principal.getName())) {
                continue;
            }
            if (!agentPrincipalService.isSessionAgentUsable(workspaceId, principal.getId())) {
                continue;
            }
            configService.putLayer("workspace", AGENT_CONFIG,
                    Map.of(DEFAULT_AGENT_KEY, principal.getId().toString()),
                    "provider-verify-finalizer", actor, workspaceId);
            return true;
        }
        return false;
    }

    private User currentUser() {
        UUID actor = uuidOrNull(TenantContext.getUserId());
        if (actor == null) {
            return null;
        }
        return users.findById(actor).orElse(null);
    }

    private static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private record Scope(
            String profileLayer,
            UUID profileUserId,
            UUID profileWorkspaceId,
            UUID checkUserId,
            UUID checkWorkspaceId) {
    }
}
