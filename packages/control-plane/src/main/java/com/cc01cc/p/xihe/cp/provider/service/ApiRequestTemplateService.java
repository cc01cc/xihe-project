package com.cc01cc.p.xihe.cp.provider.service;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ApiRequestValidator;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class ApiRequestTemplateService {
    public static final String DOMAIN = "model-config";
    private static final Set<String> KEYS = Set.of("templates", "connectionDefaultTemplates", "providerModelBindings");
    private final ConfigJpaRepository configs;
    private final ConfigAuditRepository audits;
    private final ProviderConnectionRepository connections;
    private final EntityManager em;
    private final ObjectMapper json;
    private final ApiInputTypeService types;
    private final ApiRequestValidator validator;
    private final org.springframework.beans.factory.ObjectProvider<WorkspaceService> workspaces;
    private final DbLockTimeout timeout;
    private final RequesterAuthority requesterAuthority;
    private final InstanceIdentityService instanceIdentity;
    ApiRequestTemplateAccessSupport accessSupport;
    ApiRequestTemplateValidationSupport validationSupport;
    ApiRequestTemplateBuiltinSupport builtinSupport;
    public ApiRequestTemplateService(ConfigJpaRepository configs, ConfigAuditRepository audits, ProviderConnectionRepository connections,
                                     EntityManager em, ObjectMapper json, ApiInputTypeService types,
                                     ApiRequestValidator validator, org.springframework.beans.factory.ObjectProvider<WorkspaceService> workspaces, DbLockTimeout timeout,
                                     RequesterAuthority requesterAuthority,
                                      InstanceIdentityService instanceIdentity) {
        this.configs = configs;
        this.audits = audits;
        this.connections = connections;
        this.em = em;
        this.json = json;
        this.types = types;
        this.validator = validator;
        this.workspaces = workspaces;
        this.timeout = timeout;
        this.requesterAuthority = requesterAuthority;
        this.instanceIdentity = instanceIdentity;
        this.accessSupport = new ApiRequestTemplateAccessSupport(
                this,
                configs,
                audits,
                em,
                json,
                workspaces,
                requesterAuthority);
        this.validationSupport = new ApiRequestTemplateValidationSupport(
                this,
                connections,
                json,
                types,
                instanceIdentity);
        this.builtinSupport = new ApiRequestTemplateBuiltinSupport(
                this,
                configs,
                json,
                types);
    }
    public static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }
    public static CpApiException conflict(String code, String message) {
        return new CpApiException(HttpStatus.CONFLICT, code, message);
    }
    public Map<String, String> readLayer(String layer, UUID user, UUID workspace) {
        return accessSupport.readLayer(layer, user, workspace);
    }
    @Transactional
    public void putLayer(String layer, Map<String, String> entries, String actor, UUID user, UUID workspace) {
        putLayer(layer, entries, actor, user, workspace, null);
    }
    @Transactional
    public void putLayer(String layer, Map<String, String> entries, String actor, UUID user, UUID workspace,
            String atomSource) {
        accessSupport.access(layer, user, workspace, true);
        if (entries == null || !KEYS.containsAll(entries.keySet())) {
            throw invalid("Unknown API Request Template config key");
        }
        timeout.apply();
        Set<String> locked = accessSupport.connectionIds(accessSupport.raw(layer, user, workspace));
        locked.addAll(accessSupport.connectionIds(entries));
        for (String id : locked.stream().sorted().toList()) {
            lockConnection(id);
        }
        accessSupport.lockScope(layer, user, workspace);
        Map<String, String> current = accessSupport.raw(layer, user, workspace);
        if (!locked.containsAll(accessSupport.connectionIds(current))) {
            throw conflict("CONNECTION_REVISION_CHANGED", "Bindings changed; refresh before saving");
        }
        Map<String, String> proposed = new LinkedHashMap<>(current);
        proposed.putAll(entries);
        ArrayNode old = builtinSupport.array(current.getOrDefault("templates", "[]"));
        ArrayNode next = builtinSupport.array(proposed.getOrDefault("templates", "[]"));
        ArrayNode persistedTemplates = validationSupport.validateTemplates(old, next);
        validationSupport.validateMaps(layer, user, workspace, proposed, next);
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String stored = "templates".equals(entry.getKey()) ? builtinSupport.write(persistedTemplates) : entry.getValue();
            accessSupport.save(layer, user, workspace, entry.getKey(), stored, actor, atomSource);
        }
    }
    @Transactional
    public ProviderConnection lockConnection(String id) {
        timeout.apply();
        UUID connectionId = ApiRequestTemplateAccessSupport.requireConnectionId(id);
        ProviderConnection connection = connections.findByIdForUpdate(connectionId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "PROVIDER_CONNECTION_NOT_FOUND", "Connection not found"));
        em.refresh(connection);
        return connection;
    }
    boolean publishedBodyValid(String type, int typeVersion, String bodySource) {
        if ("chat".equals(types.operation(type, typeVersion))) {
            return validator.validate(type, typeVersion, bodySource).valid();
        }
        try {
            JsonNode body = json.readTree(bodySource == null ? "" : bodySource);
            return body != null && body.isObject();
        } catch (JacksonException invalidJson) {
            return false;
        }
    }
    public void requireVisible(ProviderConnection connection, String user, String workspace) {
        validationSupport.requireVisible(connection, user, workspace);
    }
    public ObjectNode resolve(ProviderConnection connection, String model, UUID user, UUID workspace, JsonNode explicit) {
        JsonNode ref = explicit;
        String source = "explicit";
        if (ref == null) {
            ref = builtinSupport.object(accessSupport.raw("user", user, null).getOrDefault("providerModelBindings", "{}"))
                    .path(connection.getId().toString()).get(model);
            source = "provider-model";
        }
        if (ref == null) {
            String overrideLayer = builtinSupport.ownerLayer(connection);
            if (!"user".equals(overrideLayer)) {
                UUID overrideOwner = builtinSupport.ownerUuid(connection);
                ref = builtinSupport.object(accessSupport.raw(overrideLayer, null,
                        "workspace".equals(overrideLayer) ? overrideOwner : null)
                        .getOrDefault("providerModelBindings", "{}"))
                        .path(connection.getId().toString()).get(model);
                source = "provider-model";
            }
        }
        if (ref == null) {
            String layer = builtinSupport.ownerLayer(connection);
            UUID owner = builtinSupport.ownerUuid(connection);
            ref = builtinSupport.object(accessSupport.raw(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null)
                    .getOrDefault("connectionDefaultTemplates", "{}")).get(connection.getId().toString());
            source = "connection-default";
        }
        if (ref == null) {
            ref = builtinRef(connection.getApiTypeId(), connection.getApiTypeVersion());
            source = "builtin-default";
        }
        ObjectNode template = validationSupport.resolveRef(ref, user, workspace, "", json.createArrayNode());
        validationSupport.compatible(connection, template);
        validateContextComponents(template);
        ObjectNode snapshot = json.createObjectNode();
        snapshot.setAll((ObjectNode) ref);
        snapshot.put("source", source);
        snapshot.set("template", template);
        snapshot.put("providerConnectionId", connection.getId().toString());
        snapshot.put("connectionRevision", connection.getRevision());
        snapshot.put("apiTypeId", connection.getApiTypeId());
        snapshot.put("apiTypeVersion", connection.getApiTypeVersion());
        snapshot.put("connectionKey", connection.getConnectionKey());
        snapshot.put("connectionScope", connection.getOwnerType());
        return snapshot;
    }
    void validateContextComponents(ObjectNode template) {
        JsonNode existing = template.path("components");
        if (existing.isMissingNode() || existing.isNull()) {
            template.set("components", builtinSupport.builtinContextComponents());
            return;
        }
        if (!existing.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_COMPONENTS",
                    "components must be an array");
        }
        validationSupport.indexByType(existing);
    }
    public ObjectNode admissionSnapshot(Session session) {
        return validationSupport.admissionSnapshot(session);
    }
    public static boolean isModelBindingComplete(Session session) {
        return ApiRequestTemplateValidationSupport.hasText(session.getModelProvider()) && ApiRequestTemplateValidationSupport.hasText(session.getModelName())
                && ApiRequestTemplateValidationSupport.hasText(session.getProviderConnectionId()) && session.getConnectionRevision() != null;
    }
    public static boolean isModelBindingPartial(Session session) {
        boolean any = ApiRequestTemplateValidationSupport.hasText(session.getModelProvider()) || ApiRequestTemplateValidationSupport.hasText(session.getModelName())
                || ApiRequestTemplateValidationSupport.hasText(session.getProviderConnectionId()) || session.getConnectionRevision() != null;
        return any && !isModelBindingComplete(session);
    }
    public JsonNode pinnedTemplate(Session session) {
        if (session.getContextTemplateLayer() == null || session.getContextTemplateId() == null
                || session.getContextTemplateVersion() == null) {
            return null;
        }
        return validationSupport.resolveRef(json.createObjectNode().put("layer", session.getContextTemplateLayer())
                        .put("templateId", session.getContextTemplateId().toString()).put("version", session.getContextTemplateVersion()),
                ApiRequestTemplateBuiltinSupport.uuid(session.getUserId()), ApiRequestTemplateBuiltinSupport.uuid(session.getWorkspaceId()), "", json.createArrayNode());
    }
    public void requireChat(ProviderConnection connection) {
        if (!"chat".equals(types.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "API_TYPE_OPERATION_MISMATCH", "Chat requires operation=chat");
        }
    }
    public List<ProviderConnection> effectiveConnections(String user, String workspace, String provider) {
        Map<String, ProviderConnection> slots = new LinkedHashMap<>();
        List<ProviderConnection> visible = new ArrayList<>(connections.findByOwnerTypeAndOwnerId("USER", user));
        if (workspace != null) {
            visible.addAll(connections.findByOwnerTypeAndOwnerId("WORKSPACE", workspace));
        }
        for (ProviderConnection connection : visible) {
            if (!connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())
                    || !"chat".equals(types.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))
                    || provider != null && !provider.equals(connection.getProviderId())) {
                continue;
            }
            slots.put(connection.getProviderId() + ":" + connection.getConnectionKey(), connection);
        }
        if (slots.isEmpty()) {
            for (ProviderConnection connection : connections.findByOwnerTypeAndOwnerId(
                    ProviderConnection.OWNER_INSTANCE, instanceIdentity.ownerId())) {
                if (!connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())
                        || !"chat".equals(types.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))
                        || provider != null && !provider.equals(connection.getProviderId())) {
                    continue;
                }
                slots.put(connection.getProviderId() + ":" + connection.getConnectionKey(), connection);
            }
        }
        return List.copyOf(slots.values());
    }
    public void requireModel(ProviderConnection connection, String model) {
        if (model == null || model.isBlank()) {
            throw invalid("modelName is required");
        }
        if ("manual".equals(connection.getModelDiscovery())) {
            boolean found = false;
            for (JsonNode candidate : builtinSupport.array(connection.getManualModels() == null ? "[]" : connection.getManualModels())) {
                found |= candidate.isTextual() && model.equals(candidate.asText());
            }
            if (!found) {
                throw invalid("Model is not registered under this Connection");
            }
        }
    }
    public ObjectNode builtinRef(String type, int version) {
        types.require(type, version);
        return json.createObjectNode().put("layer", "instance").put("templateId", builtinSupport.builtinId(type, version).toString()).put("version", 2);
    }
    @Transactional
    public int changeConnectionDefault(ProviderConnection connection, JsonNode ref) {
        String layer = builtinSupport.ownerLayer(connection);
        UUID owner = builtinSupport.ownerUuid(connection);
        UUID user = layer.equals("user") ? owner : null;
        UUID workspace = layer.equals("workspace") ? owner : null;
        List<ConfigEntity> overrides = builtinSupport.bindingRows(connection);
        Set<String> scopes = new TreeSet<>();
        scopes.add(layer + ":" + (owner == null ? "instance" : owner));
        for (ConfigEntity row : overrides) {
            scopes.add(builtinSupport.scopeKey(row));
        }
        for (String scope : scopes) {
            String[] parts = scope.split(":", 2);
            if ("instance".equals(parts[0])) {
                accessSupport.lockScope("instance", null, null);
                continue;
            }
            UUID scopeOwner = UUID.fromString(parts[1]);
            accessSupport.lockScope(parts[0], parts[0].equals("user") ? scopeOwner : null,
                    parts[0].equals("workspace") ? scopeOwner : null);
        }
        ObjectNode defaults = builtinSupport.object(accessSupport.raw(layer, user, workspace).getOrDefault("connectionDefaultTemplates", "{}"));
        if (ref != null) {
            validationSupport.compatible(connection, validationSupport.resolveRef(ref, user, workspace, "", json.createArrayNode()));
            defaults.set(connection.getId().toString(), ref);
        } else {
            defaults.remove(connection.getId().toString());
        }
        accessSupport.save(layer, user, workspace, "connectionDefaultTemplates", builtinSupport.write(defaults), TenantContext.getUserId());
        int removed = 0;
        for (ConfigEntity row : overrides) {
            em.refresh(row);
            UUID rowUser = row.getUserId();
            UUID rowWorkspace = "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null;
            ObjectNode bindings = builtinSupport.object(row.getConfigValue());
            if (!bindings.path(connection.getId().toString()).isObject()) {
                continue;
            }
            ObjectNode models = (ObjectNode) bindings.path(connection.getId().toString());
            List<String> delete = new ArrayList<>();
            models.properties().forEach(entry -> {
                try {
                    validationSupport.compatible(connection, validationSupport.resolveRef(entry.getValue(), rowUser, rowWorkspace, "", json.createArrayNode()));
                } catch (CpApiException mismatch) {
                    if (!mismatch.getCode().equals("API_TYPE_TEMPLATE_MISMATCH")) {
                        throw mismatch;
                    }
                    delete.add(entry.getKey());
                }
            });
            delete.forEach(models::remove);
            removed += delete.size();
            if (models.isEmpty()) {
                bindings.remove(connection.getId().toString());
            }
            accessSupport.save(row.getLayer(), rowUser, rowWorkspace, "providerModelBindings", builtinSupport.write(bindings),
                    TenantContext.getUserId());
        }
        return removed;
    }
    public Map<String, Object> impact(ProviderConnection connection, String type, int version) {
        types.require(type, version);
        List<JsonNode> candidates = new ArrayList<>();
        for (JsonNode template : builtins()) {
            if (template.path("apiTypeId").asText().equals(type) && template.path("apiTypeVersion").asInt() == version) {
                candidates.add(json.createObjectNode().put("layer", "instance").put("templateId", template.path("id").asText())
                        .put("version", template.path("version").asInt()));
            }
        }
        String layer = builtinSupport.ownerLayer(connection);
        UUID owner = builtinSupport.ownerUuid(connection);
        for (JsonNode template : builtinSupport.array(accessSupport.raw(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null)
                .getOrDefault("templates", "[]"))) {
            if (template.path("status").asText().equals("published") && template.path("apiTypeId").asText().equals(type)
                    && template.path("apiTypeVersion").asInt() == version) {
                candidates.add(json.createObjectNode().put("layer", layer).put("templateId", template.path("id").asText())
                        .put("version", template.path("version").asInt()));
            }
        }
        int count = 0;
        int ownerLayerCount = 0;
        for (ConfigEntity row : builtinSupport.bindingRows(connection)) {
            UUID rowUser = row.getUserId();
            UUID rowWorkspace = "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null;
            boolean userRow = "user".equals(row.getLayer());
            for (JsonNode ref : builtinSupport.object(row.getConfigValue()).path(connection.getId().toString())) {
                JsonNode template = validationSupport.resolveRef(ref, rowUser, rowWorkspace, "", json.createArrayNode());
                if (!template.path("apiTypeId").asText().equals(type) || template.path("apiTypeVersion").asInt() != version) {
                    if (userRow) {
                        count++;
                    } else {
                        ownerLayerCount++;
                    }
                }
            }
        }
        List<Map<String, Object>> incompatibleOverrides = new ArrayList<>();
        incompatibleOverrides.add(Map.of("scope", "user", "count", count));
        if (ownerLayerCount > 0) {
            incompatibleOverrides.add(Map.of("scope", layer, "count", ownerLayerCount));
        }
        return Map.of("connectionRevision", connection.getRevision(),
                "currentType", Map.of("apiTypeId", connection.getApiTypeId(), "apiTypeVersion", connection.getApiTypeVersion()),
                "targetType", Map.of("apiTypeId", type, "apiTypeVersion", version),
                "compatibleTemplates", candidates, "incompatibleOverrides", incompatibleOverrides,
                "sessionRebindCount", connection.getApiTypeId().equals(type) && connection.getApiTypeVersion() == version ? 0L
                        : sessionReferenceCount(connection.getId().toString()));
    }
    public long sessionReferenceCount(String connectionId) {
        return em.createQuery("select count(s) from Session s where s.providerConnectionId = :id", Long.class)
                .setParameter("id", connectionId).getSingleResult();
    }
    public Map<String, Object> deleteImpact(ProviderConnection connection) {
        List<ConfigEntity> overrides = builtinSupport.bindingRows(connection);
        boolean defaultTemplateRef = builtinSupport.ownerDefaultTemplates(connection)
                .has(connection.getId().toString());
        long sessionCount = sessionReferenceCount(connection.getId().toString());
        return Map.of("connectionId", connection.getId().toString(),
                "providerId", connection.getProviderId(),
                "connectionKey", connection.getConnectionKey(),
                "bindingCount", overrides.stream()
                        .mapToInt(r -> builtinSupport.object(r.getConfigValue()).path(connection.getId().toString()).size()).sum(),
                "bindingUserScopes", (int) overrides.stream().filter(r -> "user".equals(r.getLayer())).count(),
                "defaultTemplateRef", defaultTemplateRef,
                "sessionCount", sessionCount,
                "blocked", sessionCount > 0);
    }
    public record CleanupCounts(int removedBindings, boolean removedDefaultTemplate, int bindingScopes) {}
    public CleanupCounts cleanupReferences(ProviderConnection connection) {
        String connectionId = connection.getId().toString();
        List<ConfigEntity> overrides = builtinSupport.bindingRows(connection);
        Set<String> scopes = new TreeSet<>();
        UUID connectionOwner = builtinSupport.ownerUuid(connection);
        scopes.add(builtinSupport.ownerLayer(connection) + ":" + (connectionOwner == null ? "instance" : connectionOwner));
        for (ConfigEntity row : overrides) {
            scopes.add(builtinSupport.scopeKey(row));
        }
        for (String scope : scopes) {
            String[] parts = scope.split(":", 2);
            if ("instance".equals(parts[0])) {
                accessSupport.lockScope("instance", null, null);
                continue;
            }
            UUID scopeOwner = UUID.fromString(parts[1]);
            accessSupport.lockScope(parts[0], parts[0].equals("user") ? scopeOwner : null,
                    parts[0].equals("workspace") ? scopeOwner : null);
        }
        int removedBindings = 0;
        for (ConfigEntity row : overrides) {
            em.refresh(row);
            ObjectNode bindings = builtinSupport.object(row.getConfigValue());
            JsonNode bound = bindings.path(connectionId);
            if (!bound.isObject() || bound.isEmpty()) {
                continue;
            }
            removedBindings += bound.size();
            bindings.remove(connectionId);
            accessSupport.save(row.getLayer(), row.getUserId(), "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null,
                    "providerModelBindings", builtinSupport.write(bindings), TenantContext.getUserId());
        }
        boolean removedDefaultTemplate = false;
        String layer = builtinSupport.ownerLayer(connection);
        UUID owner = builtinSupport.ownerUuid(connection);
        ObjectNode defaults = builtinSupport.ownerDefaultTemplates(connection);
        if (defaults.has(connectionId)) {
            defaults.remove(connectionId);
            accessSupport.save(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null,
                    "connectionDefaultTemplates", builtinSupport.write(defaults), TenantContext.getUserId());
            removedDefaultTemplate = true;
        }
        return new CleanupCounts(removedBindings, removedDefaultTemplate, overrides.size());
    }
    public List<JsonNode> builtins() {
        return builtinSupport.builtins();
    }
}
