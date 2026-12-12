package com.cc01cc.p.xihe.cp.config;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;

@Component
public class ConfigValidator {
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private EmbeddingProfileService embeddingProfiles;
    @Autowired
    private ProviderCatalogService providerCatalog;
    @Autowired
    private ProviderConnectionService providerConnectionService;
    @Autowired
    private LlmProfileCodec llmProfiles;
    public void validateEmbeddingLayer(String layer, Map<String, String> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Set<String> keys = entries.keySet();
        if (keys.size() != 1 || !keys.contains("profile")) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST", "Embedding config accepts only the whole profile unit");
        }
        String value = entries.get("profile");
        if (value == null || value.isBlank()) {
            return;
        }
        embeddingProfiles.parseProfile(value);
    }
    public String validateLayerScope(String layer, String domain, Map<String, String> entries,
                                     UUID userId, UUID workspaceId) {
        switch (layer) {
            case "instance" -> {
                return null;
            }
            case "user", "workspace" -> {
                if (ConfigPolicy.isInstanceOnlyDomain(domain)) {
                    return "Domain is instance-only and cannot be written at layer " + layer + ": " + domain;
                }
                if ("user".equals(layer)) {
                    if (userId == null) {
                        return "User scope requires a user_id";
                    }
                    if (!ConfigPolicy.isUserWritableDomain(domain)) {
                        return "Domain is not writable at the user layer: " + domain;
                    }
                } else {
                    if (workspaceId == null) {
                        return "Workspace scope requires a workspace_id";
                    }
                    if (!ConfigPolicy.isWorkspaceWritableDomain(domain)
                            && !ConfigPolicy.allowsTemplateOnlyWrite(layer, domain, entries)) {
                        return "Domain is not writable at the workspace layer: " + domain;
                    }
                }
                return null;
            }
            case "workspace-default" -> {
                if (!ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)
                        && !ConfigPolicy.allowsTemplateOnlyWrite(layer, domain, entries)) {
                    throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                            "DOMAIN_NOT_WORKSPACE_WRITABLE",
                            "Domain is not writable at the workspace-default layer: " + domain);
                }
                return null;
            }
            default -> throw new IllegalArgumentException("Unknown config layer: " + layer);
        }
    }
    public String validateInstructionsScope(String layer, String domain, Map<String, String> entries) {
        Set<String> instanceOnly = ConfigKeyRegistry.current().instanceOnlyKeys(domain);
        if (instanceOnly.isEmpty() || "instance".equals(layer)) {
            return null;
        }
        for (String key : instanceOnly) {
            if (entries.containsKey(key)) {
                return "Key is instance-only and cannot be written at layer " + layer + ": " + key;
            }
        }
        return null;
    }
    public void rejectProviderSecrets(String domain, Map<String, String> entries,
                                      Function<String, RuntimeException> ownershipFailure) {
        boolean containsSecret = entries.keySet().stream().anyMatch(ConfigPolicy::isProviderSecretKey);
        if (containsSecret) {
            throw ownershipFailure.apply(
                "Provider credentials are stored in provider_connections, not in config layers");
        }
    }
    public List<String> validateProviderProfile(String layer, Map<String, String> entries,
                                                UUID userId, UUID workspaceId) {
        List<String> errors = new ArrayList<>();
        String raw = entries.get("profile");
        if (raw != null && !raw.isBlank()) {
            LlmProfileCodec.LlmProfile profile = llmProfiles.parse(raw);
            if (profile != null) {
                Set<String> supported = providerCatalog.providerIds();
                if (!supported.contains(profile.providerId())) {
                    errors.add("profile.providerId is unsupported: " + profile.providerId());
                } else if (requiresReadyConnection(layer)
                        && !hasReadyProfileConnection(profile, layer, userId, workspaceId)) {
                    errors.add("No ready provider connection for profile: "
                        + profile.providerId() + "/" + profile.connectionKey());
                }
            }
        }
        String imageRaw = entries.get("imageProfile");
        if (imageRaw != null && !imageRaw.isBlank()) {
            if (requiresReadyConnection(layer)) {
                errors.add("imageProfile is instance-layer only");
            } else {
                LlmProfileCodec.LlmProfile imageProfile = llmProfiles.parseUnit(imageRaw, "imageProfile");
                if (imageProfile != null
                        && !providerCatalog.providerIds().contains(imageProfile.providerId())) {
                    errors.add("imageProfile.providerId is unsupported: " + imageProfile.providerId());
                }
            }
        }
        return errors;
    }
    private static boolean requiresReadyConnection(String layer) {
        return "user".equals(layer) || "workspace".equals(layer) || "workspace-default".equals(layer);
    }
    private boolean hasReadyProfileConnection(LlmProfileCodec.LlmProfile profile, String layer,
                                              UUID userId, UUID workspaceId) {
        if ("workspace".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        if ("workspace-default".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace-default", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        if ("user".equals(layer)) {
            return userId != null && providerConnectionService.findReadyForProfileScope(
                    "user", userId.toString(), workspaceId == null ? null : workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        return false;
    }
    public void validateDefaultParticipants(String layer, Map<String, String> entries) {
        String raw = entries.get("defaultParticipants");
        if (raw == null || raw.isBlank()) {
            return;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(raw);
        } catch (JacksonException invalidJson) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array", invalidJson);
        }
        if (!parsed.isArray()) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array");
        }
        for (JsonNode entry : parsed) {
            String kind = entry.path("principalKind").asText("");
            String principalId = entry.path("principalId").asText("");
            if (com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.KIND_HUMAN.equals(kind)
                    && defaultsToTo(entry)) {
                throw new IllegalArgumentException(
                        "a HUMAN defaultParticipant cannot default to 'to' (a HUMAN target is a "
                                + "notification, never a responder, so defaulting every message to it "
                                + "would only fan out noise; D-1438, task-65 kept this domain "
                                + "prohibition); use 'cc' or 'mention_only': " + principalId);
            }
        }
    }
    public void validateThresholdOrder(Map<String, String> entries) {
        ConfigThresholdOrder.validate(objectMapper, entries);
    }
    private static boolean defaultsToTo(JsonNode entry) {
        JsonNode delivery = entry.path("deliveryDefaults");
        if (!delivery.isArray()) {
            return false;
        }
        for (JsonNode item : delivery) {
            if ("to".equals(item.asText())) {
                return true;
            }
        }
        return false;
    }
    public List<String> validateByDeclaration(String domain, Map<String, String> entries) {
        if (!ConfigPolicy.DOMAINS.contains(domain)) {
            return List.of("Unsupported domain: " + domain);
        }
        List<String> errors = new ArrayList<>(
                ConfigKeyRegistry.current().validateEntries(domain, entries));
        if (CompanionValidator.EGRESS_DOMAIN.equals(domain) && errors.isEmpty()) {
            String egressError = CompanionValidator.validateEgress(entries);
            if (egressError != null) {
                errors.add(egressError);
            }
        }
        return errors;
    }
}
