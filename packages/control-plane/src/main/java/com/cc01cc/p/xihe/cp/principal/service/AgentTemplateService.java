package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentTemplateService {
    private static final Logger logger = LoggerFactory.getLogger(AgentTemplateService.class);
    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are xihe Agent. Answer in Chinese by default. Use the provided tools whenever "
                    + "the user asks about workspace files, directories, or commands, then answer "
                    + "with the tool results.";
    private final AgentTemplateRepository templateRepository;
    private final AgentTemplatePresetRepository presetRepository;
    private final AgentTemplateCrudService templateCrud;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final WorkspaceMembershipService memberships;
    private final AuthorizationGrantRepository grantRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final ApplicationEventPublisher events;
    private final AgentTemplateSyncSupport syncSupport;
    public AgentTemplateService(AgentTemplateRepository templateRepository,
                                AgentTemplatePresetRepository presetRepository,
                                AgentTemplateCrudService templateCrud,
                                AgentPrincipalRepository agentPrincipalRepository,
                                UserRepository userRepository,
                                WorkspaceRepository workspaceRepository,
                                WorkspaceAgentRepository workspaceAgentRepository,
                                WorkspaceMembershipService memberships,
                                AuthorizationGrantRepository grantRepository,
                                GrantIntersectionEvaluator evaluator,
                                ObjectMapper objectMapper,
                                RequesterAuthority requesterAuthority,
                                AuditLogger audit,
                                ApplicationEventPublisher events) {
        this.templateRepository = templateRepository;
        this.presetRepository = presetRepository;
        this.templateCrud = templateCrud;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.workspaceRepository = workspaceRepository;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.memberships = memberships;
        this.grantRepository = grantRepository;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.events = events;
        this.syncSupport = new AgentTemplateSyncSupport(this,
                templateRepository,
                presetRepository,
                agentPrincipalRepository,
                userRepository,
                workspaceAgentRepository,
                memberships,
                evaluator,
                objectMapper,
                requesterAuthority,
                audit,
                events);
    }
    @Transactional(readOnly = true)
    public ResolvedTemplate resolveForCreation(String actorUserId, String workspaceId, String templateId) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        User actor = userRepository.findById(actorId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        UUID workspaceUuid = workspaceId == null || workspaceId.isBlank()
                ? null : parseUuid(workspaceId, "INVALID_WORKSPACE");
        requireReadableWorkspace(actorId, workspaceUuid);
        if (templateId == null || templateId.isBlank()) {
            return new ResolvedTemplate("default", defaultSnapshot(actorId));
        }
        UUID templateUuid = parseUuid(templateId, "INVALID_TEMPLATE_ID");
        List<AgentTemplateScope> readableScopes = new ArrayList<>();
        if (workspaceUuid != null) {
            readableScopes.add(AgentTemplateScope.workspace(workspaceUuid));
        }
        readableScopes.add(AgentTemplateScope.workspaceDefault());
        readableScopes.add(AgentTemplateScope.user(actorId));
        if (canReadInstanceContent(actorId)) {
            readableScopes.add(AgentTemplateScope.instance());
        }
        List<ResolvedTemplate> matches = new ArrayList<>();
        boolean archivedMatch = false;
        for (AgentTemplateScope scope : readableScopes) {
            for (AgentTemplate template : findTemplates(scope, templateUuid)) {
                if (AgentTemplate.STATUS_ACTIVE.equals(template.getStatus())) {
                    matches.add(new ResolvedTemplate(scope.name(),
                            snapshotFromTemplate(template, actorId)));
                } else {
                    archivedMatch = true;
                }
            }
        }
        if (matches.isEmpty()) {
            if (archivedMatch) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_ARCHIVED",
                        "Archived Agent templates cannot create new Agents");
            }
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_TEMPLATE_NOT_FOUND",
                    "No readable Agent template matches the selected ID");
        }
        if (matches.size() > 1) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_ID_AMBIGUOUS",
                    "The selected Agent template ID appears in multiple readable config layers");
        }
        return matches.get(0);
    }
    @Transactional(readOnly = true)
    public TemplateListView listForCaller(String actorUserId, String layer, UUID workspaceId,
                                          boolean includeArchived) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        userRepository.findById(actorId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        AgentTemplateScope scope;
        if (layer == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "layer must be one of instance, user, workspace");
        }
        switch (layer) {
            case "instance" -> {
                if (!canReadInstanceContent(actorId)) {
                    logger.warn("Denied non-ADMIN Agent template instance layer read: actor={}", actorId);
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Instance Agent templates are readable by ADMIN only");
                }
                scope = AgentTemplateScope.instance();
            }
            case "user" -> scope = AgentTemplateScope.user(actorId);
            case "workspace-default" -> scope = AgentTemplateScope.workspaceDefault();
            case "workspace" -> {
                if (workspaceId == null) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "workspaceId is required for the workspace layer");
                }
                requireReadableWorkspace(actorId, workspaceId);
                scope = AgentTemplateScope.workspace(workspaceId);
            }
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "layer must be one of instance, user, workspace");
        }
        ArrayNode rows = objectMapper.createArrayNode();
        for (AgentTemplate template : listTemplates(scope, includeArchived)) {
            rows.add(toListView(template, objectMapper));
        }
        UUID wireWorkspaceId = AgentTemplateScope.WORKSPACE.equals(scope.name()) ? scope.id() : null;
        return new TemplateListView(scope.name(), wireWorkspaceId, rows);
    }
    @Transactional(readOnly = true)
    public TemplateSyncDiff previewSync(String actorUserId, UUID templateId, UUID principalId) {
        return syncSupport.previewSync(actorUserId, templateId, principalId);
    }
    @Transactional
    public TemplateSyncResult applySync(String actorUserId, UUID templateId, UUID principalId,
                                        String confirmToken) {
        return syncSupport.applySync(actorUserId, templateId, principalId, confirmToken);
    }
    static boolean changed(List<TemplateSyncField> fields, String name) {
        return fields.stream().anyMatch(field -> field.field().equals(name) && field.changed());
    }
    static JsonNode nodeOrNull(JsonNode parent, String field) {
        if (parent == null || !parent.isObject()) {
            return JsonNodeFactory.instance.nullNode();
        }
        JsonNode value = parent.get(field);
        return value == null ? JsonNodeFactory.instance.nullNode() : value;
    }
    static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }
    static String modelIntentText(AgentTemplate template, String field) {
        JsonNode intent = template.getModelIntent();
        return intent != null && intent.isObject() ? textOrNull(intent.get(field)) : null;
    }
    static JsonNode textNode(String value) {
        return value == null ? JsonNodeFactory.instance.nullNode()
                : JsonNodeFactory.instance.textNode(value);
    }
    static JsonNode numberNode(int value) {
        return JsonNodeFactory.instance.numberNode(value);
    }
    static void setOrNull(ObjectNode target, String field, JsonNode value) {
        if (value == null || value.isNull()) {
            target.putNull(field);
        } else {
            target.set(field, value.deepCopy());
        }
    }
    boolean canReadInstanceContent(UUID actorId) {
        return requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT, null);
    }
    private void requireReadableWorkspace(UUID actorId, UUID workspaceUuid) {
        if (workspaceUuid == null) {
            return;
        }
        workspaceRepository.findByIdAndDeletedAtIsNull(workspaceUuid)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND", "Workspace not found"));
        if (!memberships.isMember(workspaceUuid, actorId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "WORKSPACE_ACCESS_DENIED", "Workspace membership is required");
        }
    }
    private JsonNode defaultSnapshot(UUID creatorId) {
        Set<GrantIntersectionEvaluator.PermissionAtom> userPermissions = evaluator.union(
                grantRepository.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, creatorId));
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putNull("templateId");
        snapshot.putNull("templateName");
        snapshot.putNull("presetId");
        snapshot.putNull("presetName");
        snapshot.put("systemPrompt", DEFAULT_SYSTEM_PROMPT);
        snapshot.set("permissions", toJson(userPermissions));
        withInitialPersona(snapshot, DEFAULT_SYSTEM_PROMPT, creatorId);
        return snapshot;
    }
    private List<AgentTemplate> findTemplates(AgentTemplateScope scope, UUID templateId) {
        return scope.id() == null
                ? templateRepository.findByScopeAndScopeIdIsNullAndId(scope.name(), templateId)
                        .map(List::of).orElse(List.of())
                : templateRepository.findByScopeAndScopeIdAndId(scope.name(), scope.id(), templateId)
                        .map(List::of).orElse(List.of());
    }
    private List<AgentTemplate> listTemplates(AgentTemplateScope scope, boolean includeArchived) {
        String active = AgentTemplate.STATUS_ACTIVE;
        if (!includeArchived) {
            return scope.id() == null
                    ? templateRepository.findByScopeAndScopeIdIsNullAndStatusOrderByCreatedAtAsc(
                            scope.name(), active)
                    : templateRepository.findByScopeAndScopeIdAndStatusOrderByCreatedAtAsc(
                            scope.name(), scope.id(), active);
        }
        return scope.id() == null
                ? templateRepository.findByScopeAndScopeIdIsNullOrderByCreatedAtAsc(scope.name())
                : templateRepository.findByScopeAndScopeIdOrderByCreatedAtAsc(scope.name(), scope.id());
    }
    static ObjectNode toListView(AgentTemplate template, ObjectMapper objectMapper) {
        ObjectNode row = objectMapper.createObjectNode();
        row.put("id", template.getId().toString());
        row.put("name", template.getName());
        row.put("description", template.getDescription());
        row.put("systemPrompt", template.getSystemPrompt());
        row.put("presetId", template.getPresetId().toString());
        row.put("scope", template.getScope());
        row.put("version", template.getVersion());
        row.put("status", template.getStatus());
        if (template.getCategory() != null) {
            row.put("category", template.getCategory());
        }
        if (template.getTemplateKind() != null) {
            row.put("template_kind", template.getTemplateKind());
        }
        if (template.isSystem()) {
            row.put("enabled", template.isEnabled());
            if (template.getDefaultGrants() != null) {
                row.set("default_grants", template.getDefaultGrants().deepCopy());
            }
            if (template.getTriggerSubscriptions() != null) {
                row.set("trigger_subscriptions", template.getTriggerSubscriptions().deepCopy());
            }
        }
        JsonNode modelIntent = template.getModelIntent();
        if (modelIntent != null && modelIntent.isObject()) {
            String provider = modelIntent.path("provider").isTextual()
                    ? modelIntent.path("provider").asText() : null;
            String model = modelIntent.path("model").isTextual()
                    ? modelIntent.path("model").asText() : null;
            if (provider != null) {
                row.put("provider", provider);
            }
            if (model != null) {
                row.put("model", model);
            }
        }
        if (template.getHooks() != null && !template.getHooks().isNull()) {
            row.set("hooks", template.getHooks().deepCopy());
        }
        return row;
    }
    private JsonNode snapshotFromTemplate(AgentTemplate template, UUID creatorId) {
        AgentTemplatePreset preset = (template.getScopeId() == null
                ? presetRepository.findByScopeAndScopeIdIsNullAndPresetId(template.getScope(), template.getPresetId())
                : presetRepository.findByScopeAndScopeIdAndPresetId(
                        template.getScope(), template.getScopeId(), template.getPresetId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Template preset reference is missing from its scope"));
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("templateId", template.getId().toString());
        snapshot.put("templateName", template.getName());
        snapshot.put("version", template.getVersion());
        snapshot.put("presetId", template.getPresetId().toString());
        snapshot.put("presetName", preset.getName());
        snapshot.put("description", template.getDescription());
        String systemPrompt = template.getSystemPrompt();
        snapshot.put("systemPrompt", systemPrompt);
        JsonNode modelIntent = template.getModelIntent();
        if (modelIntent != null && modelIntent.isObject()) {
            copyTextIfPresent(modelIntent, snapshot, "provider");
            copyTextIfPresent(modelIntent, snapshot, "model");
        }
        snapshot.set("permissions", preset.getPermissions().deepCopy());
        if (template.isSystem()) {
            snapshot.put("category", AgentTemplate.CATEGORY_SYSTEM);
            if (template.getTemplateKind() != null) {
                snapshot.put("template_kind", template.getTemplateKind());
            }
            snapshot.put("enabled", template.isEnabled());
            snapshot.set("default_grants", template.getDefaultGrants().deepCopy());
            if (template.getTriggerSubscriptions() != null) {
                snapshot.set("trigger_subscriptions", template.getTriggerSubscriptions().deepCopy());
            }
        }
        JsonNode hooks = template.getHooks();
        if (hooks != null && !hooks.isNull()) {
            snapshot.set("hooks", hooks.deepCopy());
        }
        withInitialPersona(snapshot, systemPrompt, creatorId);
        return snapshot;
    }
    static void withInitialPersona(ObjectNode snapshot, String systemPrompt, UUID createdBy) {
        String personaId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        snapshot.put("personaId", personaId);
        snapshot.put("personaRevision", 1);
        ArrayNode revisions = snapshot.putArray("personaRevisions");
        ObjectNode first = revisions.addObject();
        first.put("revision", 1);
        if (systemPrompt == null) {
            first.putNull("systemPrompt");
        } else {
            first.put("systemPrompt", systemPrompt);
        }
        first.put("createdAt", now.toString());
        first.put("createdBy", createdBy == null ? "" : createdBy.toString());
    }
    private ArrayNode toJson(Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        ArrayNode result = objectMapper.createArrayNode();
        permissions.stream()
                .sorted(java.util.Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .forEach(permission -> {
                    ObjectNode atom = objectMapper.createObjectNode();
                    atom.put("actionClass", permission.actionClass());
                    if (!"*".equals(permission.resource())) {
                        atom.put("resource", permission.resource());
                    }
                    result.add(atom);
                });
        return result;
    }
    private void copyTextIfPresent(JsonNode source, ObjectNode target, String field) {
        String value = text(source, field);
        if (value != null) {
            target.put(field, value);
        }
    }
    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
    static UUID parseUuid(String value, String errorCode) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, errorCode, "A valid template/user UUID is required", e);
        }
    }
    public record ResolvedTemplate(String sourceLayer, JsonNode snapshot) {}
    public record TemplateListView(String layer, UUID workspaceId, ArrayNode templates) {}
    public record TemplateSyncField(String field, JsonNode before, JsonNode after,
                                    boolean changed, boolean applies, String note) {}
    public record TemplateSyncDiff(UUID templateId, UUID principalId, int templateVersion,
                                   boolean canApply, String confirmToken,
                                   boolean touchesPermissions, boolean touchesTools,
                                   boolean touchesSkills, boolean touchesModel,
                                   List<String> blockedFields, List<TemplateSyncField> fields) {}
    public record TemplateSyncResult(UUID templateId, UUID principalId, int templateVersion,
                                     List<String> appliedFields, List<String> preservedFields,
                                     Instant appliedAt) {}
}
