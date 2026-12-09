package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ApiRequestValidator;
import com.cc01cc.p.xihe.cp.provider.ApiTypeShapes;
import com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.repository.ProviderConnectionRepository;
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

/** API body revisions and binding maps using the existing scope config store. */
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
    /**
     * BL-284: supplies the component manifest merged into the frozen admission snapshot. Resolved
     * lazily through a provider because ConfigService (needed by ContextTemplateService) already
     * depends back on this service — a direct field would close a Spring dependency cycle.
     */
    private final org.springframework.beans.factory.ObjectProvider<ContextTemplateService> contextTemplates;
    private final RequesterAuthority requesterAuthority;
    private final InstanceIdentityService instanceIdentity;

    public ApiRequestTemplateService(ConfigJpaRepository configs, ConfigAuditRepository audits, ProviderConnectionRepository connections,
                                     EntityManager em, ObjectMapper json, ApiInputTypeService types,
                                     ApiRequestValidator validator, org.springframework.beans.factory.ObjectProvider<WorkspaceService> workspaces, DbLockTimeout timeout,
                                     org.springframework.beans.factory.ObjectProvider<ContextTemplateService> contextTemplates,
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
        this.contextTemplates = contextTemplates;
        this.requesterAuthority = requesterAuthority;
        this.instanceIdentity = instanceIdentity;
    }

    public static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    public static CpApiException conflict(String code, String message) {
        return new CpApiException(HttpStatus.CONFLICT, code, message);
    }

    /**
     * PLAN-0651 M3 T3.1 (A23): the instance-layer read surface is the N2 atom,
     * {@code READ_INSTANCE_CONTENT}, evaluated at instance scope.
     */
    private boolean canReadInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
    }

    /**
     * PLAN-0651 M3 T3.1 (A23): the instance-layer write surface is the N3 atom,
     * {@code WRITE_INSTANCE_CONTENT}, evaluated at instance scope.
     */
    private boolean canWriteInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT);
    }

    /**
     * PLAN-0651 M3 T3.1 (A23): the cross-user / cross-workspace support bypass keeps the
     * privileged-operator meaning: either instance-content atom qualifies, so the built-in
     * ADMIN/SUPER_ADMIN roles keep today's reach while a custom role can be granted it explicitly.
     */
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
                    // PLAN-0559: workspace-layer writes require EDITOR or OWNER.
                    String role = TenantContext.getWorkspaceRole();
                    if (!canManageAnyTemplateLayer() && !(workspace.toString().equals(TenantContext.getWorkspaceId())
                            && WorkspaceRole.canWrite(role))) {
                        throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace editor permission required");
                    }
                }
            }
            // task-1408: workspace-default is the deployment-level custom-template layer. Reads
            // are available to any authenticated caller; writes reuse the existing
            // MANAGE_WORKSPACE_DEFAULT_CONFIG atom (the controller route also carries it).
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
        // task-1408 ruling: built-ins are code-owned projections and stay instance-only.
        // workspace-default returns only its own stored custom templates (never a second copy
        // of the same built-in set).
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
                // PLAN-0632 G-0: a built-in id now carries more than one immutable revision, so the
                // "already present?" test must be per (id, version). Dedupe by id alone would hide the
                // newer seed from the editor as soon as any client round-trips an older revision.
                //
                // task-944: built-ins are code-owned projections. A stored copy with the same
                // (id, version) is replaced by the code revision, so a seed rename/description
                // change reaches an existing database without a migration and without a stale
                // display name in front of the user.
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

    /**
     * task-309: same write, tagged with the door whose atom gate authorized it. This domain writes the
     * same {@code config_audit} table as the main path with the same digest shape ({@link #auditHash}),
     * so it must carry the same source tag — otherwise "covered" would be true only for the domains
     * that happen to route through {@code ConfigService}.
     */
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
            // task-1079: the templates key is rewritten filtered (built-ins are code-owned and must
            // not be persisted); every other key is stored exactly as the caller sent it.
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
        // task-425 B: both binding faces reach the row through this lock (PATCH pre-checks with it,
        // the creation path calls it inside the funnel), so the shape guard lives here ONCE instead
        // of a second copy per face. A raw UUID.fromString failure surfaced either as the generic
        // "Request validation failed" (PATCH) or as the leaked Java text "Invalid UUID string: …"
        // (creation) — neither tells the caller which field is wrong.
        UUID connectionId = requireConnectionId(id);
        ProviderConnection connection = connections.findByIdForUpdate(connectionId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "PROVIDER_CONNECTION_NOT_FOUND", "Connection not found"));
        em.refresh(connection);
        return connection;
    }

    /** task-425 B: a readable, field-named refusal for a missing or malformed connection id. */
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
        // A transaction advisory lock also serializes the first insert of an absent config row.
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

    /** task-309: same write, tagged with the door whose atom gate authorized it (null = no gate). */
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

    /**
     * Validates the whole-table template payload a writer sent and returns the rows that may be
     * persisted, i.e. the payload with built-in rows removed.
     *
     * <p>task-1079 requirement 3: built-ins are code-owned. {@link #readLayer} merges them into the
     * read face, so any client that round-trips "read → edit → whole-table PUT" (the UI included)
     * sends them back. Storing what the client echoed would either duplicate the seed or, worse,
     * trip the "published revisions cannot be deleted" branch every time the seed moved. The write
     * half therefore persists user-authored rows only; built-ins are re-projected on every read.
     * An identical built-in row in the payload is tolerated (that is the round-trip case) rather
     * than rejected — see the {@code sameBuiltinRevision} gate below.</p>
     *
     * <p>The {@code seen} set still records built-in (id, version) pairs so the deletion branch can
     * tell "the client stopped echoing a seed row" from "the client deleted a published revision".
     * A stored shadow of a built-in revision (written before task-1079) also counts as seen: after
     * this card the seed is the only copy, and dropping the shadow is cleanup, not a deletion.</p>
     */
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
                // Built-in revisions stay byte-frozen for writers (task-944 requirement 3: the
                // built-in row is read-only; renaming it is a seed change, not a user edit).
                //
                // task-1079: one built-in id now carries revision 1 AND revision 2, so an id-only
                // comparison flagged the *other* revision as a tampered copy and made every
                // instance-layer round-trip 409 even when the client changed no byte. Membership is
                // (id, version); equality reuses sameBuiltinRevision, which also folds the
                // code-owned display fields (name/description) and canonicalises bodySource.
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
                // task-1079 requirement 3, second half: an unchanged built-in echo is code-owned
                // data, not the caller's content. Skip the whole validation stage — the seed was
                // validated when it was authored, and an embedding seed is library-only precisely
                // because it must not pass the chat validator (see contextBody). Validating a
                // non-chat built-in echo here would reject every round-trip of the embedding
                // seed with 400 instead of 409. Nothing is persisted: readLayer re-projects it.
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
        // A built-in the client did not echo was not deleted: the seed is re-projected on read.
        // Its stored shadow (pre-task-1079 databases) is dropped by the filter above, so recording
        // the identity here keeps the deletion branch from misreading the cleanup as a delete.
        seen.addAll(storedBuiltins.keySet());
        for (Map.Entry<String, JsonNode> old : previous.entrySet()) {
            if (old.getValue().path("status").asText().equals("published") && !seen.contains(old.getKey())) {
                throw conflict("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", "Published revisions cannot be deleted");
            }
        }
        return persisted;
    }

    /**
     * task-2199 / WUI-014: chat keeps the existing shape validator. The publish validator is
     * chat-only today, so a non-chat template would otherwise never be publishable even though
     * the template library intentionally supports every API Type. Until the validator grows
     * operation-specific shapes, a non-chat body must still be one strict JSON object.
     */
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
        // task-343 / D-1140: the storage layer of a model override is the "to" layer of the
        // binding - the consumer's own user row, or the Connection owner's layer. Defaults already
        // derive their layer from the Connection owner (below), so overrides follow the same rule
        // instead of being rejected outright outside the user layer. D-922 keeps an INSTANCE
        // connection consumable by every bound consumer; resolve() therefore falls back to the
        // owner layer after the consuming user's own row (task-343 read half).
        String layerOwnerId = layer.equals("user") ? String.valueOf(user)
                : layer.equals("workspace") ? String.valueOf(workspace)
                : instanceIdentity.ownerId();
        if (!layer.equals("user")) {
            overrides.propertyNames().forEach(id -> {
                ProviderConnection connection = connections.findById(UUID.fromString(id)).orElseThrow();
                if (!connection.getOwnerType().equalsIgnoreCase(layer)
                        || !connection.getOwnerId().equals(layerOwnerId)) {
                    // Cross-owner writes stay rejected: from this layer's point of view the
                    // Connection is not in scope, so it reads as "not found" (D-922 keeps the
                    // INSTANCE rows visible to consumers, not writable from a foreign layer).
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
        // D-922: an INSTANCE connection is consumable by any bound consumer; listing and writes
        // are gated separately by the instance:admin capability.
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
            // task-343 / D-1140: overrides may also live in the Connection owner's layer (an
            // INSTANCE connection's model bindings belong to the instance). The consuming user's
            // own row above still wins, so existing user-layer data keeps its exact meaning; a
            // USER-owned connection resolves through that row already and skips this step.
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
        mergeContextComponents(template, user, workspace);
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

    /**
     * BL-284: the admission snapshot freezes BOTH halves of the context:
     * <ul>
     *   <li>{@code bodySource} — the wire template, owned by the API request template;</li>
     *   <li>{@code components} — the component manifest, owned by the context template
     *       ({@code context-templates} domain, resolved workspace → user → instance → built-in).</li>
     * </ul>
     *
     * <p>The merge happens <b>here, at admission</b>, and the result is stored on the ChatRun, so the
     * same run always sees the same context (the fingerprint would be meaningless if the read side
     * stitched it together later).</p>
     *
     * <p><b>Merge rule (Lead ruling 2026-11-05, BL-284 follow-up):</b> the merged manifest is the
     * <b>union of component types</b>. When both sides declare the same type, the <b>API request
     * template's component wins</b> — it is the more specific artifact for that connection/session,
     * while the context template is the default provider. A duplicate of the same type <b>inside one
     * manifest</b> is illegal input and still fails with
     * {@code 409 CONTEXT_TEMPLATE_COMPONENTS_CONFLICT}.</p>
     */
    void mergeContextComponents(ObjectNode template, UUID user, UUID workspace) {
        ContextTemplateService.TemplateBinding contextBinding = contextTemplates.getObject().defaultBinding(user, workspace);
        JsonNode contextComponents = contextBinding.snapshot().path("template").path("components");
        if (!contextComponents.isArray() || contextComponents.isEmpty()) {
            return;
        }
        JsonNode existing = template.path("components");
        if (!existing.isArray() || existing.isEmpty()) {
            template.set("components", contextComponents.deepCopy());
            return;
        }
        template.set("components", mergeManifests(existing, contextComponents));
    }

    /**
     * Union by component type; the API request template wins on a shared type. Order is stable:
     * the context template's order first (shared types replaced in place), then API-only types in
     * their own order — so two equal inputs always produce the same snapshot.
     */
    private ArrayNode mergeManifests(JsonNode apiManifest, JsonNode contextManifest) {
        Map<String, JsonNode> apiByType = indexByType(apiManifest, "apiRequestTemplate");
        Map<String, JsonNode> contextByType = indexByType(contextManifest, "contextTemplate");
        ArrayNode merged = json.createArrayNode();
        for (JsonNode contextComponent : contextManifest) {
            String type = contextComponent.path("type").asText("");
            JsonNode chosen = apiByType.getOrDefault(type, contextComponent);
            merged.add(chosen.deepCopy());
        }
        for (Map.Entry<String, JsonNode> entry : apiByType.entrySet()) {
            if (!contextByType.containsKey(entry.getKey())) {
                merged.add(entry.getValue().deepCopy());
            }
        }
        return merged;
    }

    /** Rejects a manifest that declares the same component type twice (illegal input, not a conflict). */
    private Map<String, JsonNode> indexByType(JsonNode manifest, String side) {
        Map<String, JsonNode> byType = new LinkedHashMap<>();
        for (JsonNode component : manifest) {
            String type = component.path("type").asText("");
            JsonNode previous = byType.put(type, component);
            if (previous != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "CONTEXT_TEMPLATE_COMPONENTS_CONFLICT",
                        "Duplicate component type in " + side + ": " + type);
            }
        }
        return byType;
    }

    /**
     * PLAN-0642 D42-05 / design §4.3: the model/connection bundle became <b>optional</b>.
     *
     * <ul>
     *   <li><b>Mandatory</b>: the context-template triple (the run's template + skills snapshot must
     *       be pinned). Missing ⇒ 409 {@code API_TYPE_REBIND_REQUIRED} with {@code reason=partial_binding}.</li>
     *   <li><b>Bound</b>: all four model/connection columns present ⇒ today's revision check stays
     *       fail-closed ({@code reason=connection_revision_changed}).</li>
     *   <li><b>Partially set</b> ⇒ 409 {@code API_TYPE_REBIND_REQUIRED} ({@code reason=partial_binding});
     *       a half-written bundle can never silently mean "unbound".</li>
     *   <li><b>Unbound</b>: the four columns are all empty ⇒ the model identity is resolved at run
     *       time by {@link com.cc01cc.p.xihe.cp.chat.ChatModelResolutionService}; admission only pins
     *       the stored context-template ref ({@code source=pinned}).</li>
     * </ul>
     */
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
        // task-2197: a half-written model bundle is treated as unbound for admission. The missing
        // connection is surfaced by the target Run's own connection admission, not as a 409 here.
        return pinnedSnapshot(session);
    }

    /** D42-05: the explicit model/connection bundle is complete only when all four columns are set. */
    public static boolean isModelBindingComplete(Session session) {
        return hasText(session.getModelProvider()) && hasText(session.getModelName())
                && hasText(session.getProviderConnectionId()) && session.getConnectionRevision() != null;
    }

    /** D42-05: any-but-not-all four columns is a half-written bundle, never "unbound". */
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

    /**
     * The unbound-Session snapshot: the context-template ref is already pinned on the Session, so
     * resolve it directly (no connection is needed to read the stored pin) and merge the context
     * components exactly like the bound path does.
     */
    private ObjectNode pinnedSnapshot(Session session) {
        UUID user = UUID.fromString(session.getUserId());
        UUID workspace = UUID.fromString(session.getWorkspaceId());
        ObjectNode ref = sessionTemplateRef(session);
        ObjectNode template = resolveRef(ref, user, workspace, "", json.createArrayNode());
        mergeContextComponents(template, user, workspace);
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

    /**
     * Session admission gate. task-965 widened the template <b>library</b> to every operation, but
     * "can exist / can be copied" must never be read as "can be used by a Session": an embedding
     * connection or template is still refused here with {@code API_TYPE_OPERATION_MISMATCH}.
     */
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
        // D-922 (task-152 F1): the shared INSTANCE connection is only a last-resort fallback -
        // it is considered when no USER/WORKSPACE chat candidate exists for this provider.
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

    /**
     * The default pin for a connection that never chose a template: the CURRENT built-in revision,
     * i.e. revision 2 since PLAN-0632 Gate G-0 (it carries the {@code ${xh.skill_catalog}} /
     * {@code ${xh.agent_memory}} blocks). Revision 1 stays published and resolvable for Sessions and
     * connections that already pinned it — a published revision is never rewritten in place, so an
     * existing pin does not silently gain the new slots; only newly created Sessions get them.
     */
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
        // Connection row is already locked by the mutation owner.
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
            // task-354: the owner layer binds its own connections since task-343; report it instead of
            // folding it into the user bucket (the field is free text, so no contract change).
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

    // ------------------------------------------------------------------
    // PLAN-0505: connection delete reference impact and cascade cleanup
    // ------------------------------------------------------------------

    /**
     * PLAN-0505 review fix (#6) + task-354: the single definition of "config rows whose
     * {@code providerModelBindings} hold a non-empty entry for this connection", shared by the
     * delete preview, the delete cascade and the two type-change impact readers so predicate,
     * lock set, removal set and audit counts cannot drift apart.
     *
     * <p>Until task-343 this only had to scan {@code layer="user"}: the instance and workspace
     * layers could not bind a connection at all (the write guard answered 400). The guard now
     * follows the connection owner layer (D-1140), so the owner layer row is a real binding scope
     * and must be scanned here too — otherwise a delete silently leaves a dangling connection id
     * behind and a type change under-reports its impact.
     */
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

    /** Rows in ONE layer whose {@code providerModelBindings} hold a non-empty entry for this connection. */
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
        // user rows: every user is a candidate scope (a user may bind another user's visible connection, I2)
        return true;
    }

    /** Lock-set key of one binding row (instance / workspace / user scope). */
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
        // D-922: INSTANCE rows carry the deployment instance id in owner_id; the instance config
        // layer has no per-owner id, so it resolves as (layer=instance, user=null, workspace=null).
        return ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                ? null : UUID.fromString(connection.getOwnerId());
    }

    /**
     * PLAN-0505 delete-impact preview (T2.1): counts of the config references
     * that a connection delete would cascade away. Read-only — no locks, no
     * writes; other users' binding contents are never exposed, only counts.
     */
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

    /** Counts for the audit record of one delete cleanup run. */
    public record CleanupCounts(int removedBindings, boolean removedDefaultTemplate, int bindingScopes) {}

    /**
     * PLAN-0505 cascade cleanup (T2.2) + task-354: removes this connection's entries from
     * every user layer {@code providerModelBindings} row (cross-user, I2) and from the
     * connection owner layer row (instance / workspace, the layer task-343 let bind), the
     * owner layer {@code connectionDefaultTemplates} entry, and returns the
     * counts for the audit record. Runs inside the caller's delete transaction;
     * the caller holds the connection row lock. Scopes are locked in lexical
     * order (I5, TreeSet precedent of {@code changeConnectionDefault}).
     * {@code templates} is never touched (I1).
     */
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

    /**
     * task-944: display-only fields of a built-in revision. The request shape and body stay frozen;
     * the human-readable name/description belong to the code seed, so renaming the seed must not
     * turn every later save on an existing database into a 409.
     */
    private static final Set<String> BUILTIN_DISPLAY_FIELDS = Set.of("name", "description");

    /** A stored copy rebuilt without display-only fields, with the body canonicalised as JSON. */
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

    /** {@code true} when {@code value} is the same built-in revision (display fields ignored). */
    private boolean sameBuiltinRevision(JsonNode builtin, JsonNode value) {
        return builtin.path("id").asText().equals(value.path("id").asText())
                && builtin.path("version").asInt() == value.path("version").asInt()
                && builtinComparable(builtin).equals(builtinComparable(value));
    }

    /**
     * A published revision is immutable, except that a stored built-in copy may carry the display
     * fields of an older seed: those are code-owned, so a rename is not a revision change.
     */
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

    /** Whitespace-insensitive JSON text; unparsable text falls back to the raw string. */
    private String canonicalJson(String text) {
        try {
            return write(json.readTree(text));
        } catch (JacksonException | IllegalArgumentException unparsable) {
            return text;
        }
    }

    /**
     * PLAN-0632 Gate G-0: one built-in seed per (apiType, revision). Revision 1 is FROZEN
     * byte-for-byte — it is what every Session/connection pinned before G-0 resolves to, so changing
     * it in place would silently rewrite a published revision (and break
     * {@code API_REQUEST_TEMPLATE_REVISION_IMMUTABLE} equality checks against stored copies).
     * Revision 2 is the current seed and carries the two context-block slots for chat types. Existing
     * pins therefore keep working unchanged and simply do not carry the new blocks — upgrading does
     * NOT retro-fit a slot into an already published template.
     *
     * <p>task-965: the template domain is no longer chat-only. Every entry of the API Type registry
     * gets a built-in seed, so an {@code embedding} template exists in the instance library and is
     * visible/copyable. "Can exist" is deliberately not the same as "can be used by a Session":
     * {@link #requireChat(ProviderConnection)} still hard-rejects non-chat connections.</p>
     */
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

    /**
     * task-944: human-readable names for the built-in seeds. The previous value was
     * {@code "<apiTypeId> default v2"}, i.e. the wire identifier spliced into a user-facing label.
     *
     * <p>The labels match the English API-Type names the UI already shows
     * ({@code packages/ui/src/lib/apiTypeLabels.ts} + the {@code settings.apiType*} keys), so the
     * seed stays readable in both locales until the template panel localizes built-in rows — the
     * zh side of that display name is a UI change outside this card's write scope (see the
     * task-944 receipt blockers).</p>
     *
     * <p>The name deliberately carries <b>no</b> revision token. Both consumers append the version
     * themselves — the template list renders {@code name} + {@code v{version}}
     * ({@code ContextTemplatesPanel.vue:378-381}) and {@code templateLabel} (DSD-1508 ③) appends
     * {@code vN} unless the name already ends with one — so a name that also said "v2" would read
     * "… Built-in v2 v2". Revisions of one built-in id share the display name and are told apart by
     * the version chip; the list already collapses to the newest revision per id.
     */
    private static final String BUILTIN_NAME_SUFFIX = " · Built-in";

    private static final Map<String, String> BUILTIN_DISPLAY_NAMES = Map.of(
            "openai-chat-completions", "OpenAI Chat Completions",
            "anthropic-messages", "Anthropic Messages",
            "openai-responses", "OpenAI Responses",
            "dashscope-multimodal-embedding", "DashScope Multimodal Embedding");

    private static String builtinDisplayName(String apiTypeId) {
        return BUILTIN_DISPLAY_NAMES.getOrDefault(apiTypeId, apiTypeId);
    }

    /**
     * Revision 1 (frozen): the pre-G-0 seed, no context-block slots.
     *
     * <p>Selection is by the registry's declared {@code shape}, never by apiType id: replacing an
     * id (task-1199 replaced the Responses id with {@code openai-responses}) must not change the
     * seed body. An unknown shape fails closed rather than silently borrowing another family's
     * container — that is exactly the drift {@code ApiRequestTemplateShapeContractTest} pins.</p>
     */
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

    /**
     * Revision 2 (current seed): the same shapes with {@code ${xh.skill_catalog}} and
     * {@code ${xh.agent_memory}} appended to the instruction block.
     *
     * They are JOINED into the existing instruction string rather than emitted as their own messages
     * on purpose: both slots render empty until PLAN-0628/0629 land, and a provider message whose
     * content is the empty string is rejected by some upstreams, while trailing newlines are harmless.
     */
    private String contextBody(String shape, String operation) {
        if ("embedding".equals(operation)) {
            // Embedding requests have no conversation/context blocks: both revisions intentionally
            // share the same wire shape (the seed exists for the library, not for Session admission).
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

    /**
     * embedding wire shape of {@code dashscope-multimodal-embedding}:
     * {@code model, input.contents[{text}], parameters.dimension}.
     */
    private String embeddingBody() {
        return "{\"model\":\"${xh.model}\",\"input\":{\"contents\":[{\"text\":\"${xh.user_input}\"}]},\"parameters\":{\"dimension\":1024}}";
    }

    private ObjectNode builtin(String id, int apiTypeVersion, int revision, String name, String body) {
        return json.createObjectNode().put("id", builtinId(id, apiTypeVersion).toString()).put("version", revision)
                .put("name", name)
                .put("description", "Built-in API Request Template (read-only). Copy it to create your own editable template.")
                .put("apiTypeId", id).put("apiTypeVersion", apiTypeVersion).put("bodySource", body).put("status", "published");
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



