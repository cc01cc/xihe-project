package com.cc01cc.p.xihe.cp.provider.service;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Template draft validation, reference resolution and pinning helpers. */
final class ApiRequestTemplateValidationSupport {
    private static final Logger logger = LoggerFactory.getLogger(ApiRequestTemplateService.class);
    private final ApiRequestTemplateService owner;
    private final ProviderConnectionRepository connections;
    private final ObjectMapper json;
    private final ApiInputTypeService types;
    private final InstanceIdentityService instanceIdentity;

    ApiRequestTemplateValidationSupport(ApiRequestTemplateService owner,
                                        ProviderConnectionRepository connections, ObjectMapper json,
                                        ApiInputTypeService types, InstanceIdentityService instanceIdentity) {
        this.owner = owner;
        this.connections = connections;
        this.json = json;
        this.types = types;
        this.instanceIdentity = instanceIdentity;
    }
    ArrayNode validateTemplates(ArrayNode current, ArrayNode next) {
        Map<String, JsonNode> previous = new HashMap<>();
        Map<String, JsonNode> storedBuiltins = new HashMap<>();
        for (JsonNode value : current) {
            previous.put(value.path("id").asText() + "@" + value.path("version").asInt(), value);
            for (JsonNode builtin : owner.builtins()) {
                if (this.owner.builtinSupport.sameBuiltinRevision(builtin, value)) {
                    storedBuiltins.put(value.path("id").asText() + "@" + value.path("version").asInt(), value);
                }
            }
        }
        Set<String> seen = new HashSet<>();
        ArrayNode persisted = json.createArrayNode();
        for (JsonNode value : next) {
            ApiRequestTemplateBuiltinSupport.uuid(value.path("id").asText());
            boolean builtinRow = false;
            for (JsonNode builtin : owner.builtins()) {
                if (builtin.path("id").asText().equals(value.path("id").asText())
                        && builtin.path("version").asInt() == value.path("version").asInt()
                        && !this.owner.builtinSupport.sameBuiltinRevision(builtin, value)) {
                    throw ApiRequestTemplateService.conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE",
                            "Built-in templates are read-only; copy it to create an editable template");
                }
                if (builtin.path("id").asText().equals(value.path("id").asText())
                        && builtin.path("version").asInt() == value.path("version").asInt()) {
                    builtinRow = true;
                }
            }
            int version = value.path("version").asInt();
            String key = value.path("id").asText() + "@" + version;
            if (builtinRow) {
                seen.add(key);
                continue;
            }
            String type = value.path("apiTypeId").asText();
            int typeVersion = value.path("apiTypeVersion").asInt();
            String status = value.path("status").asText();
            if (!value.isObject() || !seen.add(key) || version < 1 || !value.path("bodySource").isTextual()
                    || !value.path("name").isTextual() || !Set.of("draft", "published").contains(status)
                    || !types.contains(type, typeVersion)) {
                throw ApiRequestTemplateService.invalid("Invalid API Request Template record");
            }
            for (JsonNode old : current) {
                if (old.path("id").equals(value.path("id"))
                        && (!old.path("apiTypeId").equals(value.path("apiTypeId"))
                        || !old.path("apiTypeVersion").equals(value.path("apiTypeVersion")))) {
                    throw ApiRequestTemplateService.invalid("Template API Type is immutable");
                }
            }
            if (status.equals("published")
                    && !owner.publishedBodyValid(type, typeVersion, value.path("bodySource").asText())) {
                throw ApiRequestTemplateService.invalid("API Type validation failed; retain the source as a draft");
            }
            JsonNode old = previous.get(key);
            if (old != null && old.path("status").asText().equals("published") && !this.owner.builtinSupport.samePublishedRevision(old, value)) {
                throw ApiRequestTemplateService.conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", "Published revisions cannot change");
            }
            persisted.add(value);
        }
        seen.addAll(storedBuiltins.keySet());
        for (Map.Entry<String, JsonNode> old : previous.entrySet()) {
            if (old.getValue().path("status").asText().equals("published") && !seen.contains(old.getKey())) {
                throw ApiRequestTemplateService.conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", "Published revisions cannot be deleted");
            }
        }
        return persisted;
    }
    void validateMaps(String layer, UUID user, UUID workspace, Map<String, String> entries, ArrayNode proposed) {
        UUID visibleWorkspace = workspace != null ? workspace : TenantContext.getWorkspaceId() == null ? null : ApiRequestTemplateBuiltinSupport.uuid(TenantContext.getWorkspaceId());
        ObjectNode defaults = this.owner.builtinSupport.object(entries.getOrDefault("connectionDefaultTemplates", "{}"));
        ObjectNode overrides = this.owner.builtinSupport.object(entries.getOrDefault("providerModelBindings", "{}"));
        String layerOwnerId = layer.equals("user") ? String.valueOf(user)
                : layer.equals("workspace") ? String.valueOf(workspace)
                : instanceIdentity.ownerId();
        if (!layer.equals("user")) {
            overrides.propertyNames().forEach(id -> {
                ProviderConnection connection = connections.findById(UUID.fromString(id)).orElseThrow();
                if (!connection.getOwnerType().equalsIgnoreCase(layer)
                        || !connection.getOwnerId().equals(layerOwnerId)) {
                    throw new CpApiException(HttpStatus.NOT_FOUND, "PROVIDER_CONNECTION_NOT_FOUND",
                            "Connection not found in this layer's scope");
                }
            });
        }
        defaults.properties().forEach(entry -> {
            ProviderConnection connection = connections.findById(UUID.fromString(entry.getKey())).orElseThrow();
            String owner = layerOwnerId;
            if (!connection.getOwnerType().equalsIgnoreCase(layer) || !connection.getOwnerId().equals(owner)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Default must be in Connection owner scope");
            }
            compatible(connection, resolveRef(entry.getValue(), user, visibleWorkspace, layer, proposed));
        });
        overrides.properties().forEach(entry -> {
            ProviderConnection connection = connections.findById(UUID.fromString(entry.getKey())).orElseThrow();
            requireVisible(connection, String.valueOf(user), workspace == null ? TenantContext.getWorkspaceId() : workspace.toString());
            if (!entry.getValue().isObject() || entry.getValue().isEmpty()) {
                throw ApiRequestTemplateService.invalid("Empty model override records are invalid; remove the entry to inherit");
            }
            entry.getValue().properties().forEach(model -> {
                if (model.getKey().isBlank()) {
                    throw ApiRequestTemplateService.invalid("Model is required");
                }
                compatible(connection, resolveRef(model.getValue(), user, visibleWorkspace, layer, proposed));
            });
        });
    }
    public void requireVisible(ProviderConnection connection, String user, String workspace) {
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                && instanceIdentity.isInstanceOwnerId(connection.getOwnerId())) {
            return;
        }
        if (!(connection.getOwnerType().equals("USER") && connection.getOwnerId().equals(user))
                && !(connection.getOwnerType().equals("WORKSPACE") && connection.getOwnerId().equals(workspace))) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Connection is not accessible");
        }
    }
    ObjectNode resolveRef(JsonNode ref, UUID user, UUID workspace, String proposedLayer, ArrayNode proposed) {
        if (!ref.isObject() || !ref.path("layer").isTextual() || !ref.path("templateId").isTextual()
                || !ref.path("version").isIntegralNumber() || ref.path("version").asInt() < 1) {
            throw ApiRequestTemplateService.invalid("A complete template ref is required");
        }
        String layer = ref.path("layer").asText();
        if (!Set.of("instance", "user", "workspace", "workspace-default").contains(layer)
                || layer.equals("user") && user == null || layer.equals("workspace") && workspace == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Template scope is not visible");
        }
        List<JsonNode> candidates = new ArrayList<>();
        if (layer.equals("instance")) {
            candidates.addAll(owner.builtins());
        }
        ArrayNode stored = layer.equals(proposedLayer) ? proposed : this.owner.builtinSupport.array(this.owner.accessSupport.raw(layer, user, workspace).getOrDefault("templates", "[]"));
        stored.forEach(candidates::add);
        return candidates.stream().filter(t -> t.path("id").asText().equals(ref.path("templateId").asText())
                        && t.path("version").asInt() == ref.path("version").asInt()
                        && t.path("status").asText().equals("published"))
                .map(t -> (ObjectNode) t.deepCopy()).findFirst()
                .orElseThrow(() -> ApiRequestTemplateService.conflict("API_TYPE_TEMPLATE_MISMATCH", "Published template is unavailable"));
    }
    void compatible(ProviderConnection connection, JsonNode template) {
        if (!connection.getApiTypeId().equals(template.path("apiTypeId").asText())
                || connection.getApiTypeVersion() != template.path("apiTypeVersion").asInt()
                || !"chat".equals(types.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))) {
            throw ApiRequestTemplateService.conflict("API_TYPE_TEMPLATE_MISMATCH", "Template and Connection API Type must match");
        }
    }
    void indexByType(JsonNode manifest) {
        Map<String, JsonNode> byType = new LinkedHashMap<>();
        for (JsonNode component : manifest) {
            String type = component.path("type").asText("");
            JsonNode previous = byType.put(type, component);
            if (previous != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "CONTEXT_TEMPLATE_COMPONENTS_CONFLICT",
                        "Duplicate component type in apiRequestTemplate: " + type);
            }
        }
    }
    public ObjectNode admissionSnapshot(Session session) {
        if (session.getContextTemplateLayer() == null || session.getContextTemplateId() == null
                || session.getContextTemplateVersion() == null) {
            throw rebindRequired("Explicit Session binding is required", "partial_binding");
        }
        if (ApiRequestTemplateService.isModelBindingComplete(session)) {
            ProviderConnection connection = connections.findById(UUID.fromString(session.getProviderConnectionId())).orElseThrow();
            requireVisible(connection, session.getUserId(), session.getWorkspaceId());
            owner.requireChat(connection);
            if (!Long.valueOf(connection.getRevision()).equals(session.getConnectionRevision())) {
                throw rebindRequired("Connection changed; explicitly rebind the Session",
                        "connection_revision_changed");
            }
            return owner.resolve(connection, session.getModelName(), UUID.fromString(session.getUserId()),
                    session.getWorkspaceId() == null ? null : UUID.fromString(session.getWorkspaceId()),
                    sessionTemplateRef(session));
        }
        return pinnedSnapshot(session);
    }
    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
    static CpApiException rebindRequired(String message, String reason) {
        return ApiRequestTemplateService.conflict("API_TYPE_REBIND_REQUIRED", message).withExtra(Map.of("reason", reason));
    }
    ObjectNode sessionTemplateRef(Session session) {
        return json.createObjectNode().put("layer", session.getContextTemplateLayer())
                .put("templateId", session.getContextTemplateId().toString())
                .put("version", session.getContextTemplateVersion());
    }
    ObjectNode pinnedSnapshot(Session session) {
        UUID user = UUID.fromString(session.getUserId());
        UUID workspace = UUID.fromString(session.getWorkspaceId());
        ObjectNode ref = sessionTemplateRef(session);
        ObjectNode template = resolveRef(ref, user, workspace, "", json.createArrayNode());
        owner.validateContextComponents(template);
        ObjectNode snapshot = json.createObjectNode();
        snapshot.setAll(ref.deepCopy());
        snapshot.put("source", "pinned");
        snapshot.set("template", template);
        return snapshot;
    }
}
