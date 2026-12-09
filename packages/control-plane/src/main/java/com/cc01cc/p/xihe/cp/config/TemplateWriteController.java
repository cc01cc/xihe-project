package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Template write surface; the two services own validation, built-ins and immutable revisions. */
@RestController
@PolicyChecked(atom = "action:write")
public class TemplateWriteController {
    private static final Set<String> LAYERS =
            Set.of("instance", "user", "workspace-default", "workspace");
    private static final Set<String> CONTEXT_BINDING_KEYS =
            Set.of("defaultTemplate", "userDefault", "providerModelDefaults");
    private static final Set<String> REQUEST_TEMPLATE_STATUSES = Set.of("draft", "published");

    private final ContextTemplateService contextTemplates;
    private final ApiRequestTemplateService requestTemplates;
    private final ProviderConnectionService connections;
    private final WorkspaceService workspaces;
    private final RequesterAuthority requesterAuthority;
    private final ObjectMapper json;
    public TemplateWriteController(ContextTemplateService contextTemplates,
                                   ApiRequestTemplateService requestTemplates,
                                   ProviderConnectionService connections,
                                   WorkspaceService workspaces,
                                   RequesterAuthority requesterAuthority,
                                   ObjectMapper json) {
        this.contextTemplates = contextTemplates;
        this.requestTemplates = requestTemplates;
        this.connections = connections;
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
        this.json = json;
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/context-templates/{layer}")
    public ResponseEntity<?> createContextTemplate(
            @PathVariable String layer,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) ContextTemplateWriteRequest request) {
        try {
            Scope scope = scope(layer, workspaceId);
            requireContextWrite(scope);
            ObjectNode template = contextTemplate(request, UUID.randomUUID(), 1);
            ObjectNode config = contextConfig(scope);
            ArrayNode templates = templates(config);
            templates.add(template);
            config.set("templates", templates);
            contextTemplates.putLayer(scope.layer, stringify(config), scope.actor.toString(),
                    scope.user, scope.workspace);
            return ResponseEntity.status(HttpStatus.CREATED).body(template);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_TEMPLATE", error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/context-templates/{layer}/{templateId}/revisions")
    public ResponseEntity<?> appendContextTemplateRevision(
            @PathVariable String layer,
            @PathVariable String templateId,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) ContextTemplateWriteRequest request) {
        try {
            Scope scope = scope(layer, workspaceId);
            requireContextWrite(scope);
            UUID id = uuid(templateId, "templateId");
            if (ContextTemplateService.BUILTIN_TEMPLATE_ID.equals(id)) {
                throw new CpApiException(HttpStatus.CONFLICT, "CONTEXT_TEMPLATE_REVISION_IMMUTABLE",
                        "Built-in context templates are read-only; copy it to create an editable template");
            }
            ObjectNode config = contextConfig(scope);
            ArrayNode templates = templates(config);
            int latest = latestVersion(templates, id.toString());
            if (latest == 0) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "CONTEXT_TEMPLATE_NOT_FOUND",
                        "The context template family does not exist in the requested layer");
            }
            ObjectNode template = contextTemplate(request, id, latest + 1);
            templates.add(template);
            config.set("templates", templates);
            contextTemplates.putLayer(scope.layer, stringify(config), scope.actor.toString(),
                    scope.user, scope.workspace);
            return ResponseEntity.status(HttpStatus.CREATED).body(template);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_TEMPLATE", error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/context-templates/{layer}/bindings")
    public ResponseEntity<?> setContextTemplateBindings(
            @PathVariable String layer,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) JsonNode body) {
        try {
            Scope scope = scope(layer, workspaceId);
            if (!Set.of("instance", "user").contains(scope.layer)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                        "Context template defaults are only writable at instance or user layers");
            }
            requireContextWrite(scope);
            if (body == null || !body.isObject() || body.isEmpty()) {
                throw invalidContext("At least one binding field is required");
            }
            body.propertyNames().forEach(key -> {
                if (!CONTEXT_BINDING_KEYS.contains(key)) {
                    throw invalidContext("Unknown context template binding key: " + key);
                }
            });
            ObjectNode config = contextConfig(scope);
            for (String key : CONTEXT_BINDING_KEYS) {
                if (!body.has(key)) {
                    continue;
                }
                JsonNode value = body.get(key);
                if (value == null || value.isNull()) {
                    config.remove(key);
                } else {
                    config.set(key, value.deepCopy());
                }
            }
            contextTemplates.putLayer(scope.layer, stringify(config), scope.actor.toString(),
                    scope.user, scope.workspace);
            return ResponseEntity.ok(Map.of("status", "ok", "keys", 1));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_TEMPLATE", error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/api-request-templates/{layer}")
    public ResponseEntity<?> createApiRequestTemplate(
            @PathVariable String layer,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) ApiRequestTemplateWriteRequest request) {
        try {
            Scope scope = scope(layer, workspaceId);
            ObjectNode template = requestTemplate(request, UUID.randomUUID(), 1);
            ObjectNode config = requestConfig(scope);
            ArrayNode templates = templates(config);
            templates.add(template);
            config.set("templates", templates);
            requestTemplates.putLayer(scope.layer, Map.of("templates", write(templates)),
                    scope.actor.toString(), scope.user, scope.workspace);
            return ResponseEntity.status(HttpStatus.CREATED).body(template);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/api-request-templates/{layer}/{templateId}/revisions")
    public ResponseEntity<?> appendApiRequestTemplateRevision(
            @PathVariable String layer,
            @PathVariable String templateId,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) ApiRequestTemplateWriteRequest request) {
        try {
            Scope scope = scope(layer, workspaceId);
            UUID id = uuid(templateId, "templateId");
            if (isBuiltinRequestTemplate(id)) {
                throw new CpApiException(HttpStatus.CONFLICT, "API_REQUEST_TEMPLATE_REVISION_IMMUTABLE",
                        "Built-in request templates are read-only; copy it to create an editable template");
            }
            ObjectNode config = requestConfig(scope);
            ArrayNode templates = templates(config);
            int latest = latestVersion(templates, id.toString());
            if (latest == 0) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "API_REQUEST_TEMPLATE_NOT_FOUND",
                        "The API request template family does not exist in the requested layer");
            }
            ObjectNode template = requestTemplate(request, id, latest + 1);
            templates.add(template);
            config.set("templates", templates);
            requestTemplates.putLayer(scope.layer, Map.of("templates", write(templates)),
                    scope.actor.toString(), scope.user, scope.workspace);
            return ResponseEntity.status(HttpStatus.CREATED).body(template);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/api-request-templates/{layer}/connections/{connectionId}/binding")
    public ResponseEntity<?> setApiRequestTemplateBinding(
            @PathVariable String layer,
            @PathVariable String connectionId,
            @RequestParam(value = "workspaceId", required = false) String workspaceId,
            @RequestBody(required = false) ApiRequestTemplateBindingWriteRequest request) {
        try {
            Scope scope = scope(layer, workspaceId);
            if ("workspace-default".equals(scope.layer)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                        "Connection bindings are not writable at workspace-default");
            }
            if (request == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "templateRef is required (null clears the binding)");
            }
            if (request.model() != null && request.model().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "model must be non-blank when present");
            }
            UUID connectionUuid = uuid(connectionId, "connectionId");
            JsonNode ref = request.templateRef();
            if (ref != null && ref.isNull()) {
                ref = null;
            }
            if (ref != null && !ref.isObject()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "templateRef must be an object or null");
            }

            if (request.model() == null) {
                ProviderConnection connection = connections.requireVisible(connectionUuid.toString());
                String ownerLayer = connection.getOwnerType().toLowerCase(Locale.ROOT);
                if (!ownerLayer.equals(scope.layer)) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                            "Connection default bindings live in the connection owner layer");
                }
                requireContextWrite(scope);
                requestTemplates.changeConnectionDefault(connection, ref);
                return ResponseEntity.ok(Map.of("status", "ok", "keys", 1));
            }

            ObjectNode config = requestConfig(scope);
            ObjectNode bindings = object(config.path("providerModelBindings"));
            ObjectNode models = bindings.path(connectionUuid.toString()).isObject()
                    ? (ObjectNode) bindings.path(connectionUuid.toString()).deepCopy()
                    : json.createObjectNode();
            if (ref == null || ref.isNull()) {
                models.remove(request.model());
                if (models.isEmpty()) {
                    bindings.remove(connectionUuid.toString());
                } else {
                    bindings.set(connectionUuid.toString(), models);
                }
            } else {
                models.set(request.model(), ref.deepCopy());
                bindings.set(connectionUuid.toString(), models);
            }
            requestTemplates.putLayer(scope.layer,
                    Map.of("providerModelBindings", write(bindings)),
                    scope.actor.toString(), scope.user, scope.workspace);
            return ResponseEntity.ok(Map.of("status", "ok", "keys", 1));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.NOT_FOUND, "PROVIDER_CONNECTION_NOT_FOUND", error.getMessage());
        }
    }

    private ObjectNode contextConfig(Scope scope) {
        return parseEntries(contextTemplates.readLayer(scope.layer, scope.user, scope.workspace));
    }

    private ObjectNode requestConfig(Scope scope) {
        return parseEntries(requestTemplates.readLayer(scope.layer, scope.user, scope.workspace));
    }

    private ObjectNode contextTemplate(ContextTemplateWriteRequest request, UUID id, int version) {
        if (request == null) {
            throw invalidContext("Template body is required");
        }
        if (request.document() == null) {
            throw invalidContext("document is required");
        }
        if (request.components() == null || !request.components().isArray()) {
            throw invalidContext("components must be an array");
        }
        ObjectNode template = json.createObjectNode();
        template.put("id", id.toString());
        template.put("version", version);
        template.put("name", request.name());
        template.put("description", request.description() == null ? "" : request.description());
        template.put("document", request.document());
        template.set("components", request.components().deepCopy());
        return template;
    }

    private ObjectNode requestTemplate(ApiRequestTemplateWriteRequest request, UUID id, int version) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Template body is required");
        }
        if (request.name() == null || request.apiTypeId() == null || request.bodySource() == null
                || request.apiTypeVersion() == null || request.apiTypeVersion() < 1) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "name, apiTypeId, apiTypeVersion and bodySource are required");
        }
        if (!REQUEST_TEMPLATE_STATUSES.contains(request.status())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "status must be draft or published");
        }
        ObjectNode template = json.createObjectNode();
        template.put("id", id.toString());
        template.put("version", version);
        template.put("name", request.name());
        template.put("description", request.description() == null ? "" : request.description());
        template.put("apiTypeId", request.apiTypeId());
        template.put("apiTypeVersion", request.apiTypeVersion());
        template.put("bodySource", request.bodySource());
        template.put("status", request.status());
        return template;
    }

    private boolean isBuiltinRequestTemplate(UUID id) {
        for (JsonNode builtin : requestTemplates.builtins()) {
            if (id.toString().equalsIgnoreCase(builtin.path("id").asText())) {
                return true;
            }
        }
        return false;
    }

    private Scope scope(String layer, String workspaceId) {
        if (!LAYERS.contains(layer)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "layer must be one of instance, user, workspace-default, workspace");
        }
        UUID actor = currentActor();
        UUID user = "user".equals(layer) ? actor : null;
        UUID workspace = null;
        if ("workspace".equals(layer)) {
            String raw = workspaceId == null || workspaceId.isBlank()
                    ? TenantContext.getWorkspaceId()
                    : workspaceId;
            if (raw == null || raw.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                        "workspaceId is required for the workspace layer");
            }
            workspace = uuid(raw, "workspaceId");
        }
        return new Scope(layer, actor, user, workspace);
    }

    private void requireContextWrite(Scope scope) {
        switch (scope.layer) {
            case "instance" -> requireAtom(scope.actor, ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT);
            case "workspace-default" -> requireAtom(
                    scope.actor, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG);
            case "user" -> {
                // The user layer is the caller's own row; actor == user above.
            }
            case "workspace" -> {
                workspaces.requireAccessibleWorkspace(scope.workspace.toString(), scope.actor.toString());
                String atom = ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT;
                if (!requesterAuthority.holdsActionAtom(scope.actor, atom, scope.workspace)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Workspace template writes require WRITE_WORKSPACE_CONTENT");
                }
            }
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYER", "Unknown layer");
        }
    }

    private void requireAtom(UUID actor, String atom) {
        if (!requesterAuthority.holdsActionAtom(actor, atom, null)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Template writes require " + atom);
        }
    }

    private static UUID currentActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return uuid(actor, "userId");
    }

    private ObjectNode parseEntries(Map<String, String> entries) {
        ObjectNode root = json.createObjectNode();
        if (entries == null) {
            return root;
        }
        entries.forEach((key, value) -> {
            try {
                root.set(key, json.readTree(value));
            } catch (JacksonException error) {
                root.put(key, value);
            }
        });
        return root;
    }

    private Map<String, String> stringify(ObjectNode root) {
        Map<String, String> entries = new LinkedHashMap<>();
        root.properties().forEach(entry -> entries.put(entry.getKey(), write(entry.getValue())));
        return entries;
    }

    private String write(JsonNode value) {
        try {
            return json.writeValueAsString(value);
        } catch (JacksonException error) {
            throw new IllegalStateException("Unable to serialize template payload", error);
        }
    }

    private ArrayNode templates(ObjectNode config) {
        JsonNode value = config.get("templates");
        return value instanceof ArrayNode array ? array : json.createArrayNode();
    }

    private ObjectNode object(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return json.createObjectNode();
        }
        if (!value.isObject()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Binding maps must be objects");
        }
        return (ObjectNode) value.deepCopy();
    }

    private int latestVersion(ArrayNode templates, String templateId) {
        int latest = 0;
        for (JsonNode template : templates) {
            if (templateId.equalsIgnoreCase(template.path("id").asText())) {
                latest = Math.max(latest, template.path("version").asInt());
            }
        }
        return latest;
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID");
        }
    }

    private static CpApiException invalidContext(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CONTEXT_TEMPLATE", detail);
    }

    private record Scope(String layer, UUID actor, UUID user, UUID workspace) {}
    public record ContextTemplateWriteRequest(
            String name,
            String description,
            String document,
            JsonNode components) {}
    public record ApiRequestTemplateWriteRequest(
            String name,
            String description,
            String apiTypeId,
            Integer apiTypeVersion,
            String bodySource,
            String status) {}
    public record ApiRequestTemplateBindingWriteRequest(
            String model,
            @JsonProperty(value = "templateRef", required = true) JsonNode templateRef) {}
}
