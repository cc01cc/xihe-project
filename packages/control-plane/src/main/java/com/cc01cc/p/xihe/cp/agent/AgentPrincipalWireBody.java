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

/**
 * The wire-body gate for the ordinary principal write face. There is one create surface; a builtin
 * system preset is selected by template and authorized by the manager atom, not by a second route or
 * a request-side management field.
 */
public final class AgentPrincipalWireBody {

    /** {@code AgentOwnerTransferInput.additionalProperties:false} key set. */
    private static final Set<String> OWNER_TRANSFER_KEYS = Set.of("newOwnerUserId");

    /** {@code AgentPrincipalCreateRequest.additionalProperties:false} key set. */
    private static final Set<String> CREATE_KEYS = Set.of(
            "name", "templateId", "defaultModelProvider", "defaultModelName", "allowedModels",
            "hooks", "presetIds");

    /**
     * {@code AgentPrincipalUpdateRequest.additionalProperties:false} key set.
     *
     * <p>task-413 (G1 edit half): the model-intent triple joins the documents here.</p>
     */
    private static final Set<String> DOCUMENT_KEYS = Set.of("hooks", "contextPolicy", "delegationPolicy",
            "defaultModelProvider", "defaultModelName", "allowedModels",
            // task-974 / R35 (user ruling 2026-11-24): the persona becomes writable after creation.
            "systemPrompt",
            // task-1889: target-side consent is a governance boolean, not one of the documents.
            "acceptsDelegation");

    private static final String CREATE_SHAPE_DETAIL = "Body must contain name plus optional templateId, "
            + "defaultModelProvider, defaultModelName, allowedModels, hooks and presetIds only";

    private static final String DOCUMENT_SHAPE_DETAIL =
            "Body must contain hooks, contextPolicy, delegationPolicy (object or null) and/or "
                    + "defaultModelProvider, defaultModelName (string or null), allowedModels (array or null), "
                    + "systemPrompt (string or null), acceptsDelegation (boolean or null)";

    private AgentPrincipalWireBody() {}

    /** The create body after shape validation; {@code name} is the only required member. */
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
        // Shape validation of the documents themselves lives in the service (single write-side gate);
        // here we only tree-ify the wire value (same split as the pre-task-179 controller).
        JsonNode hooks = body.get("hooks") == null ? null : objectMapper.valueToTree(body.get("hooks"));
        return new CreateBody(name, templateId, defaultModelProvider, defaultModelName, allowedModels,
                hooks, presetIds);
    }

    public static AgentPrincipalService.PrincipalSettingsPatch parseDocuments(Map<String, Object> body,
            ObjectMapper objectMapper) {
        // task-1889: a boolean field must not accept "false" (string) and silently become absent.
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
        // task-413: same split as create — the wire edge only tree-ifies, the model-intent rule
        // (both-or-neither on the merged pair, allow-list shape) stays in the service's single
        // normalizeModelIntent so there is no second copy of the rule.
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
                // task-974: shape only here; the bounded length and the preset-guard refusal live in
                // the service's single write-side gate.
                body.get("systemPrompt") instanceof String systemPrompt ? systemPrompt : null,
                body.containsKey("systemPrompt"),
                body.get("acceptsDelegation") instanceof Boolean acceptsDelegation
                        ? acceptsDelegation : null);
    }

    /**
     * task-1855: the owner-transfer body is exactly {@code {newOwnerUserId}} — an extra key is a
     * 400 at the wire edge, before any authorization or lookup, so a malformed caller cannot learn
     * whether the target principal exists.
     */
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

    /** {@code presetIds} is a plain array of uuids; anything else is a 400 at the wire edge. */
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
