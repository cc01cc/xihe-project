package com.cc01cc.p.xihe.cp.provider.service;

import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ApiTypeShapes;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Built-in template bodies, revisions and JSON helpers. */
final class ApiRequestTemplateBuiltinSupport {
    private static final Logger logger = LoggerFactory.getLogger(ApiRequestTemplateService.class);
    private final ApiRequestTemplateService owner;
    private final ConfigJpaRepository configs;
    private final ObjectMapper json;
    private final ApiInputTypeService types;

    ApiRequestTemplateBuiltinSupport(ApiRequestTemplateService owner, ConfigJpaRepository configs,
                                     ObjectMapper json, ApiInputTypeService types) {
        this.owner = owner;
        this.configs = configs;
        this.json = json;
        this.types = types;
    }
    List<ConfigEntity> bindingRows(ProviderConnection connection) {
        String connectionId = connection.getId().toString();
        String ownerLayer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        List<ConfigEntity> rows = new ArrayList<>();
        if (!"user".equals(ownerLayer)) {
            rows.addAll(bindingRowsIn(ownerLayer, owner, connectionId));
        }
        rows.addAll(bindingRowsIn("user", null, connectionId));
        rows.sort(Comparator.comparing(ConfigEntity::getLayer)
                .thenComparing(row -> String.valueOf(row.getUserId())));
        return rows;
    }
    List<ConfigEntity> bindingRowsIn(String layer, UUID owner, String connectionId) {
        return configs.findByLayerAndDomain(layer, ApiRequestTemplateService.DOMAIN).stream()
                .filter(row -> row.getConfigKey().equals("providerModelBindings"))
                .filter(row -> matchesOwnerScope(row, layer, owner))
                .filter(row -> {
                    JsonNode bound = object(row.getConfigValue()).path(connectionId);
                    return bound.isObject() && !bound.isEmpty();
                })
                .toList();
    }
    boolean matchesOwnerScope(ConfigEntity row, String layer, UUID owner) {
        if ("instance".equals(layer)) {
            return row.getUserId() == null && row.getWorkspaceId() == null;
        }
        if ("workspace".equals(layer)) {
            return row.getUserId() == null && owner != null && owner.equals(row.getWorkspaceId());
        }
        return true;
    }
    String scopeKey(ConfigEntity row) {
        return switch (row.getLayer()) {
            case "instance" -> "instance:instance";
            case "workspace" -> "workspace:" + row.getWorkspaceId();
            default -> "user:" + row.getUserId();
        };
    }
    ObjectNode ownerDefaultTemplates(ProviderConnection connection) {
        String layer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        return object(this.owner.accessSupport.raw(layer, layer.equals("user") ? owner : null,
                layer.equals("workspace") ? owner : null).getOrDefault("connectionDefaultTemplates", "{}"));
    }
    String ownerLayer(ProviderConnection connection) {
        return connection.getOwnerType().toLowerCase(java.util.Locale.ROOT);
    }
    UUID ownerUuid(ProviderConnection connection) {
        return ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                ? null : UUID.fromString(connection.getOwnerId());
    }
    UUID builtinId(String type, int version) {
        return UUID.nameUUIDFromBytes((ApiRequestTemplateService.DOMAIN + ":" + type + "@" + version).getBytes(StandardCharsets.UTF_8));
    }
    static final Set<String> BUILTIN_DISPLAY_FIELDS = Set.of("name", "description", "components");
    JsonNode builtinComparable(JsonNode value) {
        if (!(value instanceof ObjectNode node)) {
            return value;
        }
        ObjectNode copy = node.deepCopy();
        for (String field : BUILTIN_DISPLAY_FIELDS) {
            copy.remove(field);
        }
        JsonNode body = copy.get("bodySource");
        if (body != null && body.isTextual()) {
            copy.put("bodySource", canonicalJson(body.asText()));
        }
        return copy;
    }
    boolean sameBuiltinRevision(JsonNode builtin, JsonNode value) {
        return builtin.path("id").asText().equals(value.path("id").asText())
                && builtin.path("version").asInt() == value.path("version").asInt()
                && builtinComparable(builtin).equals(builtinComparable(value));
    }
    boolean samePublishedRevision(JsonNode old, JsonNode value) {
        if (old.equals(value)) {
            return true;
        }
        for (JsonNode builtin : builtins()) {
            if (builtin.path("id").asText().equals(old.path("id").asText())
                    && builtin.path("version").asInt() == old.path("version").asInt()) {
                return sameBuiltinRevision(builtin, old) && sameBuiltinRevision(builtin, value);
            }
        }
        return false;
    }
    String canonicalJson(String text) {
        try {
            return write(json.readTree(text));
        } catch (JacksonException | IllegalArgumentException unparsable) {
            return text;
        }
    }
    public List<JsonNode> builtins() {
        List<JsonNode> result = new ArrayList<>();
        for (Map<String, Object> type : types.list()) {
            String id = type.get("apiTypeId").toString();
            int version = ((Number) type.get("version")).intValue();
            String operation = java.util.Objects.toString(type.get("operation"), "");
            String shape = java.util.Objects.toString(type.get("shape"), "");
            result.add(builtin(id, version, 1, builtinDisplayName(id) + BUILTIN_NAME_SUFFIX,
                    legacyBody(shape, operation)));
            result.add(builtin(id, version, 2, builtinDisplayName(id) + BUILTIN_NAME_SUFFIX,
                    contextBody(shape, operation)));
        }
        return List.copyOf(result);
    }
    static final String BUILTIN_NAME_SUFFIX = " · Built-in";
    static final Map<String, String> BUILTIN_DISPLAY_NAMES = Map.of(
            "openai-chat-completions", "OpenAI Chat Completions",
            "anthropic-messages", "Anthropic Messages",
            "openai-responses", "OpenAI Responses",
            "dashscope-multimodal-embedding", "DashScope Multimodal Embedding");
    static String builtinDisplayName(String apiTypeId) {
        return BUILTIN_DISPLAY_NAMES.getOrDefault(apiTypeId, apiTypeId);
    }
    String legacyBody(String shape, String operation) {
        if ("embedding".equals(operation)) {
            return embeddingBody();
        } else if (ApiTypeShapes.RESPONSES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"input\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.use"
                    + "r_input}\"}],\"instructions\":\"${xh.agent_instructions}\",\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"system\":\"${xh.agent_instructions}\",\"messages\":[\"${xh.conversation_history}"
                    + "\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"max_tokens\":4096,\"str"
                    + "eam\":true}";
        } else if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},\"${xh"
                    + ".conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"s"
                    + "tream\":true}";
        }
        throw new IllegalStateException("No built-in request body for API Type shape: " + shape);
    }
    String contextBody(String shape, String operation) {
        if ("embedding".equals(operation)) {
            return embeddingBody();
        } else if (ApiTypeShapes.RESPONSES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"input\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.use"
                    + "r_input}\"}],\"instructions\":\"${xh.agent_instructions}\\n\\n${xh.skill_catalog}\\n\\n${xh.agent_memory}\",\""
                    + "tools\":[\"${xh.tools}\"],\"stream\":true}";
        } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"system\":\"${xh.agent_instructions}\\n\\n${xh.skill_catalog}\\n\\n${xh.agent_memo"
                    + "ry}\",\"messages\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"too"
                    + "ls\":[\"${xh.tools}\"],\"max_tokens\":4096,\"stream\":true}";
        } else if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\\n\\n${xh"
                    + ".skill_catalog}\\n\\n${xh.agent_memory}\"},\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${x"
                    + "h.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        }
        throw new IllegalStateException("No built-in request body for API Type shape: " + shape);
    }
    String embeddingBody() {
        return "{\"model\":\"${xh.model}\",\"input\":{\"contents\":[{\"text\":\"${xh.user_input}\"}]},\"parameters\":{\"dimension\":1024}}";
    }
    ObjectNode builtin(String id, int apiTypeVersion, int revision, String name, String body) {
        ObjectNode node = json.createObjectNode().put("id", builtinId(id, apiTypeVersion).toString())
                .put("version", revision)
                .put("name", name)
                .put("description", "Built-in API Request Template (read-only). Copy it to create your own editable template.")
                .put("apiTypeId", id).put("apiTypeVersion", apiTypeVersion)
                .put("bodySource", body).put("status", "published");
        if (revision >= 2) {
            node.set("components", builtinContextComponents());
        }
        return node;
    }
    ArrayNode builtinContextComponents() {
        ArrayNode components = json.createArrayNode();
        ObjectNode prompt = components.addObject();
        prompt.put("instanceId", UUID.nameUUIDFromBytes("context:system_prompt".getBytes(StandardCharsets.UTF_8)).toString());
        prompt.put("type", "system_prompt");
        prompt.put("enabled", true);
        prompt.set("config", json.createObjectNode().put("source", "system").put("includeAgentPrompt", true));
        ObjectNode history = components.addObject();
        history.put("instanceId", UUID.nameUUIDFromBytes("context:conversation_history".getBytes(StandardCharsets.UTF_8)).toString());
        history.put("type", "conversation_history");
        history.put("enabled", true);
        history.set("config", json.createObjectNode().put("selection", "recent")
                .put("maxTurns", 20).put("maxTokens", 32000).put("includeCompaction", true));
        addComponent(components, "agent_memory",
                json.createObjectNode().put("maxEntries", 24).put("maxTokens", 4000));
        addComponent(components, "skill_catalog",
                json.createObjectNode().put("maxSkills", 40).put("includeDescriptions", true).put("sort", "binding"));
        return components;
    }
    void addComponent(ArrayNode components, String type, ObjectNode config) {
        ObjectNode component = components.addObject();
        component.put("instanceId", UUID.nameUUIDFromBytes(("context:" + type).getBytes(StandardCharsets.UTF_8)).toString());
        component.put("type", type);
        component.put("enabled", true);
        component.set("config", config);
    }
    JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JacksonException e) {
            throw ApiRequestTemplateService.invalid("Invalid config JSON");
        }
    }
    static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw ApiRequestTemplateService.invalid("Identifier must be a UUID");
        }
    }
    static String auditHash(String value) {
        if (value == null) {
            return "missing";
        }
        try {
            return "present:" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required for config audit", e);
        }
    }
    ObjectNode object(String value) {
        JsonNode parsed = parse(value);
        if (parsed == null || !parsed.isObject()) {
            throw ApiRequestTemplateService.invalid("Binding maps must be objects");
        }
        return (ObjectNode) parsed;
    }
    ArrayNode array(String value) {
        JsonNode parsed = parse(value);
        if (parsed == null || !parsed.isArray()) {
            throw ApiRequestTemplateService.invalid("templates must be an array");
        }
        return (ArrayNode) parsed;
    }
    String write(JsonNode value) {
        try {
            return json.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unable to serialize API Request Template config", e);
        }
    }
}
