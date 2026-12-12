package com.cc01cc.p.xihe.cp.provider.service;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ApiRequestValidator;
import com.cc01cc.p.xihe.cp.provider.ApiTypeShapes;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
    }
    public static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }
    public static CpApiException conflict(String code, String message) {
        return new CpApiException(HttpStatus.CONFLICT, code, message);
    }
    private boolean canReadInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
    }
    private boolean canWriteInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT);
    }
    private boolean canManageAnyTemplateLayer() {
        return canReadInstanceContent() || canWriteInstanceContent();
    }
    private boolean holdsInstanceAtom(String actionClass) {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            return false;
        }
        try {
            return requesterAuthority.holdsActionAtom(UUID.fromString(actor), actionClass, null);
        } catch (IllegalArgumentException invalidActor) {
            return false;
        }
    }
    private void access(String layer, UUID user, UUID workspace, boolean write) {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        switch (layer) {
            case "instance" -> {
                if (write && !canWriteInstanceContent()) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance writes require admin");
                }
            }
            case "user" -> {
                if (user == null || (!actor.equals(user.toString())
                        && !(write ? canWriteInstanceContent() : canReadInstanceContent()))) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "User scope is not accessible");
                }
            }
            case "workspace" -> {
                if (workspace == null) {
                    throw invalid("workspaceId is required");
                }
                workspaces.getObject().requireAccessibleWorkspace(workspace.toString(), actor);
                if (write) {
                    String role = TenantContext.getWorkspaceRole();
                    if (!canManageAnyTemplateLayer() && !(workspace.toString().equals(TenantContext.getWorkspaceId())
                            && WorkspaceRole.canWrite(role))) {
                        throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace editor permission required");
                    }
                }
            }
            case "workspace-default" -> {
                if (write && !holdsInstanceAtom(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Workspace default writes require MANAGE_WORKSPACE_DEFAULT_CONFIG");
                }
            }
            default -> throw invalid("Unknown config layer");
        }
    }
    public Map<String, String> readLayer(String layer, UUID user, UUID workspace) {
        access(layer, user, workspace, false);
        Map<String, String> result = raw(layer, user, workspace);
        ArrayNode templates = array(result.getOrDefault("templates", "[]"));
        if (layer.equals("instance")) {
            if (!canReadInstanceContent()) {
                result.clear();
                ArrayNode visible = json.createArrayNode();
                for (JsonNode template : templates) {
                    if (template.path("status").asText().equals("published")) {
                        visible.add(template);
                    }
                }
                templates = visible;
            }
            for (JsonNode builtin : builtins()) {
                int kept = -1;
                for (int i = 0; i < templates.size(); i++) {
                    JsonNode item = templates.get(i);
                    if (item.path("id").equals(builtin.path("id"))
                            && item.path("version").asInt() == builtin.path("version").asInt()) {
                        kept = i;
                        break;
                    }
                }
                if (kept >= 0) {
                    templates.set(kept, builtin);
                } else {
                    templates.add(builtin);
                }
            }
        }
        result.put("templates", write(templates));
        return result;
    }
    private List<ConfigEntity> rows(String layer, UUID user, UUID workspace) {
        return switch (layer) {
            case "instance" -> configs.findByLayerAndDomain(layer, DOMAIN);
            case "workspace-default" -> configs.findByLayerAndDomain(layer, DOMAIN);
            case "user" -> configs.findByUserIdAndDomain(user, DOMAIN);
            case "workspace" -> configs.findByWorkspaceIdAndDomain(workspace, DOMAIN);
            default -> throw invalid("Unknown config layer");
        };
    }
    private Map<String, String> raw(String layer, UUID user, UUID workspace) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity row : rows(layer, user, workspace)) {
            result.put(row.getConfigKey(), row.getConfigValue());
        }
        return result;
    }
    @Transactional
    public void putLayer(String layer, Map<String, String> entries, String actor, UUID user, UUID workspace) {
        putLayer(layer, entries, actor, user, workspace, null);
    }
    @Transactional
    public void putLayer(String layer, Map<String, String> entries, String actor, UUID user, UUID workspace,
            String atomSource) {
        access(layer, user, workspace, true);
        if (entries == null || !KEYS.containsAll(entries.keySet())) {
            throw invalid("Unknown API Request Template config key");
        }
        timeout.apply();
        Set<String> locked = connectionIds(raw(layer, user, workspace));
        locked.addAll(connectionIds(entries));
        for (String id : locked.stream().sorted().toList()) {
            lockConnection(id);
        }
        lockScope(layer, user, workspace);
        Map<String, String> current = raw(layer, user, workspace);
        if (!locked.containsAll(connectionIds(current))) {
            throw conflict("CONNECTION_REVISION_CHANGED", "Bindings changed; refresh before saving");
        }
        Map<String, String> proposed = new LinkedHashMap<>(current);
        proposed.putAll(entries);
        ArrayNode old = array(current.getOrDefault("templates", "[]"));
        ArrayNode next = array(proposed.getOrDefault("templates", "[]"));
        ArrayNode persistedTemplates = validateTemplates(old, next);
        validateMaps(layer, user, workspace, proposed, next);
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String stored = "templates".equals(entry.getKey()) ? write(persistedTemplates) : entry.getValue();
            save(layer, user, workspace, entry.getKey(), stored, actor, atomSource);
        }
    }
    private Set<String> connectionIds(Map<String, String> entries) {
        Set<String> ids = new TreeSet<>();
        for (String key : List.of("connectionDefaultTemplates", "providerModelBindings")) {
            object(entries.getOrDefault(key, "{}")).propertyNames().forEach(id -> {
                uuid(id);
                ids.add(id);
            });
        }
        return ids;
    }
    @Transactional
    public ProviderConnection lockConnection(String id) {
        timeout.apply();
        UUID connectionId = requireConnectionId(id);
        ProviderConnection connection = connections.findByIdForUpdate(connectionId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "PROVIDER_CONNECTION_NOT_FOUND", "Connection not found"));
        em.refresh(connection);
        return connection;
    }
    private static UUID requireConnectionId(String id) {
        if (id == null || id.isBlank()) {
            throw invalid("providerConnectionId must be a UUID");
        }
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException notAUuid) {
            throw invalid("providerConnectionId must be a UUID");
        }
    }
    private void lockScope(String layer, UUID user, UUID workspace) {
        String owner = layer + ":" + (layer.equals("user") ? user : layer.equals("workspace") ? workspace : "instance") + ":" + DOMAIN;
        if (em.getEntityManagerFactory().getProperties().getOrDefault("hibernate.dialect", "").toString().contains("PostgreSQL")
                || em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class).getJdbcServices().getDialect()
                instanceof org.hibernate.dialect.PostgreSQLDialect) {
            em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:owner, 0))")
                    .setParameter("owner", owner).getSingleResult();
        }
        for (ConfigEntity row : rows(layer, user, workspace).stream()
                .sorted(Comparator.comparing(ConfigEntity::getConfigKey)).toList()) {
            em.lock(row, LockModeType.PESSIMISTIC_WRITE);
            em.refresh(row);
        }
    }
    private void save(String layer, UUID user, UUID workspace, String key, String value, String actor) {
        save(layer, user, workspace, key, value, actor, null);
    }
    private void save(String layer, UUID user, UUID workspace, String key, String value, String actor,
            String atomSource) {
        ConfigEntity row = rows(layer, user, workspace).stream().filter(r -> r.getConfigKey().equals(key))
                .findFirst().orElseGet(() -> {
                    ConfigEntity created = new ConfigEntity();
                    created.setLayer(layer);
                    created.setUserId(layer.equals("user") ? user : null);
                    created.setWorkspaceId(layer.equals("workspace") ? workspace : null);
                    created.setDomain(DOMAIN);
                    created.setConfigKey(key);
                    return created;
                });
        String previous = row.getConfigValue();
        row.setConfigValue(value);
        row.setUpdatedBy(actor == null ? "internal-service" : actor);
        configs.saveAndFlush(row);
        ConfigAuditEntity audit = new ConfigAuditEntity();
        audit.setConfigId(row.getId().toString());
        audit.setLayer(layer);
        audit.setDomain(DOMAIN);
        audit.setConfigKey(key);
        audit.setOldValue(auditHash(previous));
        audit.setNewValue(auditHash(value));
        audit.setChangedBy(actor == null ? "internal-service" : actor);
        audit.setAtomSource(atomSource);
        audits.save(audit);
    }
    private ArrayNode validateTemplates(ArrayNode current, ArrayNode next) {
        Map<String, JsonNode> previous = new HashMap<>();
        Map<String, JsonNode> storedBuiltins = new HashMap<>();
        for (JsonNode value : current) {
            previous.put(value.path("id").asText() + "@" + value.path("version").asInt(), value);
            for (JsonNode builtin : builtins()) {
                if (sameBuiltinRevision(builtin, value)) {
                    storedBuiltins.put(value.path("id").asText() + "@" + value.path("version").asInt(), value);
                }
            }
        }
        Set<String> seen = new HashSet<>();
        ArrayNode persisted = json.createArrayNode();
        for (JsonNode value : next) {
            uuid(value.path("id").asText());
            boolean builtinRow = false;
            for (JsonNode builtin : builtins()) {
                if (builtin.path("id").asText().equals(value.path("id").asText())
                        && builtin.path("version").asInt() == value.path("version").asInt()
                        && !sameBuiltinRevision(builtin, value)) {
                    throw conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE",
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
                throw invalid("Invalid API Request Template record");
            }
            for (JsonNode old : current) {
                if (old.path("id").equals(value.path("id"))
                        && (!old.path("apiTypeId").equals(value.path("apiTypeId"))
                        || !old.path("apiTypeVersion").equals(value.path("apiTypeVersion")))) {
                    throw invalid("Template API Type is immutable");
                }
            }
            if (status.equals("published")
                    && !publishedBodyValid(type, typeVersion, value.path("bodySource").asText())) {
                throw invalid("API Type validation failed; retain the source as a draft");
            }
            JsonNode old = previous.get(key);
            if (old != null && old.path("status").asText().equals("published") && !samePublishedRevision(old, value)) {
                throw conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", "Published revisions cannot change");
            }
            persisted.add(value);
        }
        seen.addAll(storedBuiltins.keySet());
        for (Map.Entry<String, JsonNode> old : previous.entrySet()) {
            if (old.getValue().path("status").asText().equals("published") && !seen.contains(old.getKey())) {
                throw conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", "Published revisions cannot be deleted");
            }
        }
        return persisted;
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
    private void validateMaps(String layer, UUID user, UUID workspace, Map<String, String> entries, ArrayNode proposed) {
        UUID visibleWorkspace = workspace != null ? workspace : TenantContext.getWorkspaceId() == null ? null : uuid(TenantContext.getWorkspaceId());
        ObjectNode defaults = object(entries.getOrDefault("connectionDefaultTemplates", "{}"));
        ObjectNode overrides = object(entries.getOrDefault("providerModelBindings", "{}"));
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
                throw invalid("Empty model override records are invalid; remove the entry to inherit");
            }
            entry.getValue().properties().forEach(model -> {
                if (model.getKey().isBlank()) {
                    throw invalid("Model is required");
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
    private ObjectNode resolveRef(JsonNode ref, UUID user, UUID workspace, String proposedLayer, ArrayNode proposed) {
        if (!ref.isObject() || !ref.path("layer").isTextual() || !ref.path("templateId").isTextual()
                || !ref.path("version").isIntegralNumber() || ref.path("version").asInt() < 1) {
            throw invalid("A complete template ref is required");
        }
        String layer = ref.path("layer").asText();
        if (!Set.of("instance", "user", "workspace", "workspace-default").contains(layer)
                || layer.equals("user") && user == null || layer.equals("workspace") && workspace == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Template scope is not visible");
        }
        List<JsonNode> candidates = new ArrayList<>();
        if (layer.equals("instance")) {
            candidates.addAll(builtins());
        }
        ArrayNode stored = layer.equals(proposedLayer) ? proposed : array(raw(layer, user, workspace).getOrDefault("templates", "[]"));
        stored.forEach(candidates::add);
        return candidates.stream().filter(t -> t.path("id").asText().equals(ref.path("templateId").asText())
                        && t.path("version").asInt() == ref.path("version").asInt()
                        && t.path("status").asText().equals("published"))
                .map(t -> (ObjectNode) t.deepCopy()).findFirst()
                .orElseThrow(() -> conflict("API_TYPE_TEMPLATE_MISMATCH", "Published template is unavailable"));
    }
    private void compatible(ProviderConnection connection, JsonNode template) {
        if (!connection.getApiTypeId().equals(template.path("apiTypeId").asText())
                || connection.getApiTypeVersion() != template.path("apiTypeVersion").asInt()
                || !"chat".equals(types.operation(connection.getApiTypeId(), connection.getApiTypeVersion()))) {
            throw conflict("API_TYPE_TEMPLATE_MISMATCH", "Template and Connection API Type must match");
        }
    }
    public ObjectNode resolve(ProviderConnection connection, String model, UUID user, UUID workspace, JsonNode explicit) {
        JsonNode ref = explicit;
        String source = "explicit";
        if (ref == null) {
            ref = object(raw("user", user, null).getOrDefault("providerModelBindings", "{}"))
                    .path(connection.getId().toString()).get(model);
            source = "provider-model";
        }
        if (ref == null) {
            String overrideLayer = ownerLayer(connection);
            if (!"user".equals(overrideLayer)) {
                UUID overrideOwner = ownerUuid(connection);
                ref = object(raw(overrideLayer, null,
                        "workspace".equals(overrideLayer) ? overrideOwner : null)
                        .getOrDefault("providerModelBindings", "{}"))
                        .path(connection.getId().toString()).get(model);
                source = "provider-model";
            }
        }
        if (ref == null) {
            String layer = ownerLayer(connection);
            UUID owner = ownerUuid(connection);
            ref = object(raw(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null)
                    .getOrDefault("connectionDefaultTemplates", "{}")).get(connection.getId().toString());
            source = "connection-default";
        }
        if (ref == null) {
            ref = builtinRef(connection.getApiTypeId(), connection.getApiTypeVersion());
            source = "builtin-default";
        }
        ObjectNode template = resolveRef(ref, user, workspace, "", json.createArrayNode());
        compatible(connection, template);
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
            template.set("components", builtinContextComponents());
            return;
        }
        if (!existing.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_COMPONENTS",
                    "components must be an array");
        }
        indexByType(existing);
    }
    private void indexByType(JsonNode manifest) {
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
        if (isModelBindingComplete(session)) {
            ProviderConnection connection = connections.findById(UUID.fromString(session.getProviderConnectionId())).orElseThrow();
            requireVisible(connection, session.getUserId(), session.getWorkspaceId());
            requireChat(connection);
            if (!Long.valueOf(connection.getRevision()).equals(session.getConnectionRevision())) {
                throw rebindRequired("Connection changed; explicitly rebind the Session",
                        "connection_revision_changed");
            }
            return resolve(connection, session.getModelName(), UUID.fromString(session.getUserId()),
                    session.getWorkspaceId() == null ? null : UUID.fromString(session.getWorkspaceId()),
                    sessionTemplateRef(session));
        }
        return pinnedSnapshot(session);
    }
    public static boolean isModelBindingComplete(Session session) {
        return hasText(session.getModelProvider()) && hasText(session.getModelName())
                && hasText(session.getProviderConnectionId()) && session.getConnectionRevision() != null;
    }
    public static boolean isModelBindingPartial(Session session) {
        boolean any = hasText(session.getModelProvider()) || hasText(session.getModelName())
                || hasText(session.getProviderConnectionId()) || session.getConnectionRevision() != null;
        return any && !isModelBindingComplete(session);
    }
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
    private static CpApiException rebindRequired(String message, String reason) {
        return conflict("API_TYPE_REBIND_REQUIRED", message).withExtra(Map.of("reason", reason));
    }
    private ObjectNode sessionTemplateRef(Session session) {
        return json.createObjectNode().put("layer", session.getContextTemplateLayer())
                .put("templateId", session.getContextTemplateId().toString())
                .put("version", session.getContextTemplateVersion());
    }
    private ObjectNode pinnedSnapshot(Session session) {
        UUID user = UUID.fromString(session.getUserId());
        UUID workspace = UUID.fromString(session.getWorkspaceId());
        ObjectNode ref = sessionTemplateRef(session);
        ObjectNode template = resolveRef(ref, user, workspace, "", json.createArrayNode());
        validateContextComponents(template);
        ObjectNode snapshot = json.createObjectNode();
        snapshot.setAll(ref.deepCopy());
        snapshot.put("source", "pinned");
        snapshot.set("template", template);
        return snapshot;
    }
    public JsonNode pinnedTemplate(Session session) {
        if (session.getContextTemplateLayer() == null || session.getContextTemplateId() == null
                || session.getContextTemplateVersion() == null) {
            return null;
        }
        return resolveRef(json.createObjectNode().put("layer", session.getContextTemplateLayer())
                        .put("templateId", session.getContextTemplateId().toString()).put("version", session.getContextTemplateVersion()),
                uuid(session.getUserId()), uuid(session.getWorkspaceId()), "", json.createArrayNode());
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
            for (JsonNode candidate : array(connection.getManualModels() == null ? "[]" : connection.getManualModels())) {
                found |= candidate.isTextual() && model.equals(candidate.asText());
            }
            if (!found) {
                throw invalid("Model is not registered under this Connection");
            }
        }
    }
    public ObjectNode builtinRef(String type, int version) {
        types.require(type, version);
        return json.createObjectNode().put("layer", "instance").put("templateId", builtinId(type, version).toString()).put("version", 2);
    }
    @Transactional
    public int changeConnectionDefault(ProviderConnection connection, JsonNode ref) {
        String layer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        UUID user = layer.equals("user") ? owner : null;
        UUID workspace = layer.equals("workspace") ? owner : null;
        List<ConfigEntity> overrides = bindingRows(connection);
        Set<String> scopes = new TreeSet<>();
        scopes.add(layer + ":" + (owner == null ? "instance" : owner));
        for (ConfigEntity row : overrides) {
            scopes.add(scopeKey(row));
        }
        for (String scope : scopes) {
            String[] parts = scope.split(":", 2);
            if ("instance".equals(parts[0])) {
                lockScope("instance", null, null);
                continue;
            }
            UUID scopeOwner = UUID.fromString(parts[1]);
            lockScope(parts[0], parts[0].equals("user") ? scopeOwner : null,
                    parts[0].equals("workspace") ? scopeOwner : null);
        }
        ObjectNode defaults = object(raw(layer, user, workspace).getOrDefault("connectionDefaultTemplates", "{}"));
        if (ref != null) {
            compatible(connection, resolveRef(ref, user, workspace, "", json.createArrayNode()));
            defaults.set(connection.getId().toString(), ref);
        } else {
            defaults.remove(connection.getId().toString());
        }
        save(layer, user, workspace, "connectionDefaultTemplates", write(defaults), TenantContext.getUserId());
        int removed = 0;
        for (ConfigEntity row : overrides) {
            em.refresh(row);
            UUID rowUser = row.getUserId();
            UUID rowWorkspace = "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null;
            ObjectNode bindings = object(row.getConfigValue());
            if (!bindings.path(connection.getId().toString()).isObject()) {
                continue;
            }
            ObjectNode models = (ObjectNode) bindings.path(connection.getId().toString());
            List<String> delete = new ArrayList<>();
            models.properties().forEach(entry -> {
                try {
                    compatible(connection, resolveRef(entry.getValue(), rowUser, rowWorkspace, "", json.createArrayNode()));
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
            save(row.getLayer(), rowUser, rowWorkspace, "providerModelBindings", write(bindings),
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
        String layer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        for (JsonNode template : array(raw(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null)
                .getOrDefault("templates", "[]"))) {
            if (template.path("status").asText().equals("published") && template.path("apiTypeId").asText().equals(type)
                    && template.path("apiTypeVersion").asInt() == version) {
                candidates.add(json.createObjectNode().put("layer", layer).put("templateId", template.path("id").asText())
                        .put("version", template.path("version").asInt()));
            }
        }
        int count = 0;
        int ownerLayerCount = 0;
        for (ConfigEntity row : bindingRows(connection)) {
            UUID rowUser = row.getUserId();
            UUID rowWorkspace = "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null;
            boolean userRow = "user".equals(row.getLayer());
            for (JsonNode ref : object(row.getConfigValue()).path(connection.getId().toString())) {
                JsonNode template = resolveRef(ref, rowUser, rowWorkspace, "", json.createArrayNode());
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
    private List<ConfigEntity> bindingRows(ProviderConnection connection) {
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
    private List<ConfigEntity> bindingRowsIn(String layer, UUID owner, String connectionId) {
        return configs.findByLayerAndDomain(layer, DOMAIN).stream()
                .filter(row -> row.getConfigKey().equals("providerModelBindings"))
                .filter(row -> matchesOwnerScope(row, layer, owner))
                .filter(row -> {
                    JsonNode bound = object(row.getConfigValue()).path(connectionId);
                    return bound.isObject() && !bound.isEmpty();
                })
                .toList();
    }
    private boolean matchesOwnerScope(ConfigEntity row, String layer, UUID owner) {
        if ("instance".equals(layer)) {
            return row.getUserId() == null && row.getWorkspaceId() == null;
        }
        if ("workspace".equals(layer)) {
            return row.getUserId() == null && owner != null && owner.equals(row.getWorkspaceId());
        }
        return true;
    }
    private String scopeKey(ConfigEntity row) {
        return switch (row.getLayer()) {
            case "instance" -> "instance:instance";
            case "workspace" -> "workspace:" + row.getWorkspaceId();
            default -> "user:" + row.getUserId();
        };
    }
    private ObjectNode ownerDefaultTemplates(ProviderConnection connection) {
        String layer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        return object(raw(layer, layer.equals("user") ? owner : null,
                layer.equals("workspace") ? owner : null).getOrDefault("connectionDefaultTemplates", "{}"));
    }
    private String ownerLayer(ProviderConnection connection) {
        return connection.getOwnerType().toLowerCase(java.util.Locale.ROOT);
    }
    private UUID ownerUuid(ProviderConnection connection) {
        return ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                ? null : UUID.fromString(connection.getOwnerId());
    }
    public Map<String, Object> deleteImpact(ProviderConnection connection) {
        List<ConfigEntity> overrides = bindingRows(connection);
        boolean defaultTemplateRef = ownerDefaultTemplates(connection)
                .has(connection.getId().toString());
        long sessionCount = sessionReferenceCount(connection.getId().toString());
        return Map.of("connectionId", connection.getId().toString(),
                "providerId", connection.getProviderId(),
                "connectionKey", connection.getConnectionKey(),
                "bindingCount", overrides.stream()
                        .mapToInt(r -> object(r.getConfigValue()).path(connection.getId().toString()).size()).sum(),
                "bindingUserScopes", (int) overrides.stream().filter(r -> "user".equals(r.getLayer())).count(),
                "defaultTemplateRef", defaultTemplateRef,
                "sessionCount", sessionCount,
                "blocked", sessionCount > 0);
    }
    public record CleanupCounts(int removedBindings, boolean removedDefaultTemplate, int bindingScopes) {}
    public CleanupCounts cleanupReferences(ProviderConnection connection) {
        String connectionId = connection.getId().toString();
        List<ConfigEntity> overrides = bindingRows(connection);
        Set<String> scopes = new TreeSet<>();
        UUID connectionOwner = ownerUuid(connection);
        scopes.add(ownerLayer(connection) + ":" + (connectionOwner == null ? "instance" : connectionOwner));
        for (ConfigEntity row : overrides) {
            scopes.add(scopeKey(row));
        }
        for (String scope : scopes) {
            String[] parts = scope.split(":", 2);
            if ("instance".equals(parts[0])) {
                lockScope("instance", null, null);
                continue;
            }
            UUID scopeOwner = UUID.fromString(parts[1]);
            lockScope(parts[0], parts[0].equals("user") ? scopeOwner : null,
                    parts[0].equals("workspace") ? scopeOwner : null);
        }
        int removedBindings = 0;
        for (ConfigEntity row : overrides) {
            em.refresh(row);
            ObjectNode bindings = object(row.getConfigValue());
            JsonNode bound = bindings.path(connectionId);
            if (!bound.isObject() || bound.isEmpty()) {
                continue;
            }
            removedBindings += bound.size();
            bindings.remove(connectionId);
            save(row.getLayer(), row.getUserId(), "workspace".equals(row.getLayer()) ? row.getWorkspaceId() : null,
                    "providerModelBindings", write(bindings), TenantContext.getUserId());
        }
        boolean removedDefaultTemplate = false;
        String layer = ownerLayer(connection);
        UUID owner = ownerUuid(connection);
        ObjectNode defaults = ownerDefaultTemplates(connection);
        if (defaults.has(connectionId)) {
            defaults.remove(connectionId);
            save(layer, layer.equals("user") ? owner : null, layer.equals("workspace") ? owner : null,
                    "connectionDefaultTemplates", write(defaults), TenantContext.getUserId());
            removedDefaultTemplate = true;
        }
        return new CleanupCounts(removedBindings, removedDefaultTemplate, overrides.size());
    }
    private UUID builtinId(String type, int version) {
        return UUID.nameUUIDFromBytes((DOMAIN + ":" + type + "@" + version).getBytes(StandardCharsets.UTF_8));
    }
    private static final Set<String> BUILTIN_DISPLAY_FIELDS = Set.of("name", "description", "components");
    private JsonNode builtinComparable(JsonNode value) {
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
    private boolean sameBuiltinRevision(JsonNode builtin, JsonNode value) {
        return builtin.path("id").asText().equals(value.path("id").asText())
                && builtin.path("version").asInt() == value.path("version").asInt()
                && builtinComparable(builtin).equals(builtinComparable(value));
    }
    private boolean samePublishedRevision(JsonNode old, JsonNode value) {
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
    private String canonicalJson(String text) {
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
    private static final String BUILTIN_NAME_SUFFIX = " · Built-in";
    private static final Map<String, String> BUILTIN_DISPLAY_NAMES = Map.of(
            "openai-chat-completions", "OpenAI Chat Completions",
            "anthropic-messages", "Anthropic Messages",
            "openai-responses", "OpenAI Responses",
            "dashscope-multimodal-embedding", "DashScope Multimodal Embedding");
    private static String builtinDisplayName(String apiTypeId) {
        return BUILTIN_DISPLAY_NAMES.getOrDefault(apiTypeId, apiTypeId);
    }
    private String legacyBody(String shape, String operation) {
        if ("embedding".equals(operation)) {
            return embeddingBody();
        } else if (ApiTypeShapes.RESPONSES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"input\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"instructions\":\"${xh.agent_instructions}\",\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"system\":\"${xh.agent_instructions}\",\"messages\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"max_tokens\":4096,\"stream\":true}";
        } else if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        }
        throw new IllegalStateException("No built-in request body for API Type shape: " + shape);
    }
    private String contextBody(String shape, String operation) {
        if ("embedding".equals(operation)) {
            return embeddingBody();
        } else if (ApiTypeShapes.RESPONSES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"input\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"instructions\":\"${xh.agent_instructions}\\n\\n${xh.skill_catalog}\\n\\n${xh.agent_memory}\",\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        } else if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"system\":\"${xh.agent_instructions}\\n\\n${xh.skill_catalog}\\n\\n${xh.agent_memory}\",\"messages\":[\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"max_tokens\":4096,\"stream\":true}";
        } else if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
            return "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\\n\\n${xh.skill_catalog}\\n\\n${xh.agent_memory}\"},\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"tools\":[\"${xh.tools}\"],\"stream\":true}";
        }
        throw new IllegalStateException("No built-in request body for API Type shape: " + shape);
    }
    private String embeddingBody() {
        return "{\"model\":\"${xh.model}\",\"input\":{\"contents\":[{\"text\":\"${xh.user_input}\"}]},\"parameters\":{\"dimension\":1024}}";
    }
    private ObjectNode builtin(String id, int apiTypeVersion, int revision, String name, String body) {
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
    private ArrayNode builtinContextComponents() {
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
    private void addComponent(ArrayNode components, String type, ObjectNode config) {
        ObjectNode component = components.addObject();
        component.put("instanceId", UUID.nameUUIDFromBytes(("context:" + type).getBytes(StandardCharsets.UTF_8)).toString());
        component.put("type", type);
        component.put("enabled", true);
        component.set("config", config);
    }
    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JacksonException e) {
            throw invalid("Invalid config JSON");
        }
    }
    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw invalid("Identifier must be a UUID");
        }
    }
    private static String auditHash(String value) {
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
    private ObjectNode object(String value) {
        JsonNode parsed = parse(value);
        if (parsed == null || !parsed.isObject()) {
            throw invalid("Binding maps must be objects");
        }
        return (ObjectNode) parsed;
    }
    private ArrayNode array(String value) {
        JsonNode parsed = parse(value);
        if (parsed == null || !parsed.isArray()) {
            throw invalid("templates must be an array");
        }
        return (ArrayNode) parsed;
    }
    private String write(JsonNode value) {
        try {
            return json.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unable to serialize API Request Template config", e);
        }
    }
}
