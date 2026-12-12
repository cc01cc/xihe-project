package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AgentPrincipalWireBody {
    private static final Set<String> OWNER_TRANSFER_KEYS = Set.of("newOwnerUserId");
    private static final Set<String> CREATE_KEYS = Set.of(
            "name", "templateId", "defaultModelProvider", "defaultModelName", "allowedModels",
            "hooks", "presetIds");
    private static final Set<String> DOCUMENT_KEYS = Set.of("hooks", "contextPolicy", "delegationPolicy",
            "defaultModelProvider", "defaultModelName", "allowedModels",
            "systemPrompt",
            "acceptsDelegation");
    private static final String CREATE_SHAPE_DETAIL = "Body must contain name plus optional templateId, "
            + "defaultModelProvider, defaultModelName, allowedModels, hooks and presetIds only";
    private static final String DOCUMENT_SHAPE_DETAIL =
            "Body must contain hooks, contextPolicy, delegationPolicy (object or null) and/or "
                    + "defaultModelProvider, defaultModelName (string or null), allowedModels (array or null), "
                    + "systemPrompt (string or null), acceptsDelegation (boolean or null)";
    private AgentPrincipalWireBody() {}
    public record CreateBody(String name, String templateId, String defaultModelProvider,
            String defaultModelName, JsonNode allowedModels, JsonNode hooks, List<UUID> presetIds) {}
    public static CreateBody parseCreate(Map<String, Object> body, ObjectMapper objectMapper) {
        if (body == null || body.isEmpty()
                || !body.containsKey("name")
                || body.keySet().stream().anyMatch(key -> !CREATE_KEYS.contains(key))
                || !(body.get("name") instanceof String name) || name.isBlank()
                || (body.containsKey("templateId") && body.get("templateId") != null
                && (!(body.get("templateId") instanceof String templateId) || templateId.isBlank()))
                || (body.containsKey("defaultModelProvider") && body.get("defaultModelProvider") != null
                && !(body.get("defaultModelProvider") instanceof String))
                || (body.containsKey("defaultModelName") && body.get("defaultModelName") != null
                && !(body.get("defaultModelName") instanceof String))) {
            throw invalidRequest(CREATE_SHAPE_DETAIL);
        }
        String templateId = body.get("templateId") instanceof String value ? value : null;
        List<UUID> presetIds = parsePresetIds(body.get("presetIds"));
        String defaultModelProvider = body.get("defaultModelProvider") instanceof String provider
                ? provider : null;
        String defaultModelName = body.get("defaultModelName") instanceof String model ? model : null;
        JsonNode allowedModels = null;
        if (body.get("allowedModels") != null) {
            try {
                allowedModels = objectMapper.valueToTree(body.get("allowedModels"));
            } catch (IllegalArgumentException e) {
                throw invalidRequest("allowedModels must be an array of {provider, model}");
            }
        }
        JsonNode hooks = body.get("hooks") == null ? null : objectMapper.valueToTree(body.get("hooks"));
        return new CreateBody(name, templateId, defaultModelProvider, defaultModelName, allowedModels,
                hooks, presetIds);
    }
    public static AgentPrincipalService.PrincipalSettingsPatch parseDocuments(Map<String, Object> body,
            ObjectMapper objectMapper) {
        boolean invalidDelegationConsent = body != null
                && body.containsKey("acceptsDelegation") && body.get("acceptsDelegation") != null
                && !(body.get("acceptsDelegation") instanceof Boolean);
        if (body == null || body.isEmpty()
                || body.keySet().stream().anyMatch(key -> !DOCUMENT_KEYS.contains(key))
                || (body.containsKey("defaultModelProvider") && body.get("defaultModelProvider") != null
                && !(body.get("defaultModelProvider") instanceof String))
                || (body.containsKey("defaultModelName") && body.get("defaultModelName") != null
                && !(body.get("defaultModelName") instanceof String))
                || (body.containsKey("systemPrompt") && body.get("systemPrompt") != null
                && !(body.get("systemPrompt") instanceof String))) {
            throw invalidRequest(DOCUMENT_SHAPE_DETAIL);
        }
        if (invalidDelegationConsent) {
            throw invalidRequest(DOCUMENT_SHAPE_DETAIL);
        }
        JsonNode allowedModels = null;
        if (body.get("allowedModels") != null) {
            try {
                allowedModels = objectMapper.valueToTree(body.get("allowedModels"));
            } catch (IllegalArgumentException e) {
                throw invalidRequest("allowedModels must be an array of {provider, model}");
            }
        }
        return new AgentPrincipalService.PrincipalSettingsPatch(
                body.get("hooks") == null ? null : objectMapper.valueToTree(body.get("hooks")),
                body.containsKey("hooks"),
                body.get("contextPolicy") == null ? null : objectMapper.valueToTree(body.get("contextPolicy")),
                body.containsKey("contextPolicy"),
                body.get("delegationPolicy") == null
                        ? null : objectMapper.valueToTree(body.get("delegationPolicy")),
                body.containsKey("delegationPolicy"),
                body.get("defaultModelProvider") instanceof String provider ? provider : null,
                body.containsKey("defaultModelProvider"),
                body.get("defaultModelName") instanceof String model ? model : null,
                body.containsKey("defaultModelName"),
                allowedModels,
                body.containsKey("allowedModels"),
                body.get("systemPrompt") instanceof String systemPrompt ? systemPrompt : null,
                body.containsKey("systemPrompt"),
                body.get("acceptsDelegation") instanceof Boolean acceptsDelegation
                        ? acceptsDelegation : null);
    }
    public static UUID parseOwnerTransfer(Map<String, Object> body) {
        if (body == null || body.size() != 1 || !body.containsKey("newOwnerUserId")
                || !(body.get("newOwnerUserId") instanceof String ownerId) || ownerId.isBlank()) {
            throw invalidRequest("Body must contain newOwnerUserId only");
        }
        try {
            return UUID.fromString(ownerId);
        } catch (IllegalArgumentException notAUuid) {
            throw invalidRequest("newOwnerUserId must be a UUID");
        }
    }
    private static List<UUID> parsePresetIds(Object raw) {
        List<UUID> presetIds = new ArrayList<>();
        if (raw == null) {
            return presetIds;
        }
        if (!(raw instanceof List<?> rawPresetIds)) {
            throw invalidRequest("presetIds must be an array of preset ids");
        }
        for (Object element : rawPresetIds) {
            if (!(element instanceof String presetIdText) || presetIdText.isBlank()) {
                throw invalidRequest("presetIds must be an array of preset ids");
            }
            try {
                presetIds.add(UUID.fromString(presetIdText));
            } catch (IllegalArgumentException notAUuid) {
                throw invalidRequest("presetIds must be an array of preset ids");
            }
        }
        return presetIds;
    }
    private static CpApiException invalidRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
