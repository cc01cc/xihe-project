package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    /**
     * PLAN-0416 T3.1/D1: the CP-owned default baseline for a principal created
     * without a template. The Agent keeps no process-level fallback
     * ({@code AGENT_INSTRUCTIONS} was removed), and the browser contract strips
     * {@code systemPrompt} to prove fail-closed, so a default principal with no
     * baseline would make every chat fail {@code BASELINE_UNAUTHORIZED}.
     */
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
    private final WorkspaceMembershipService memberships;
    private final AuthorizationGrantRepository grantRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final RequesterAuthority requesterAuthority;

    public AgentTemplateService(AgentTemplateRepository templateRepository,
                                AgentTemplatePresetRepository presetRepository,
                                AgentTemplateCrudService templateCrud,
                                AgentPrincipalRepository agentPrincipalRepository,
                                UserRepository userRepository,
                                WorkspaceRepository workspaceRepository,
                                WorkspaceMembershipService memberships,
                                AuthorizationGrantRepository grantRepository,
                                GrantIntersectionEvaluator evaluator,
                                ObjectMapper objectMapper,
                                RequesterAuthority requesterAuthority) {
        this.templateRepository = templateRepository;
        this.presetRepository = presetRepository;
        this.templateCrud = templateCrud;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.workspaceRepository = workspaceRepository;
        this.memberships = memberships;
        this.grantRepository = grantRepository;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
        this.requesterAuthority = requesterAuthority;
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
        // PLAN-0766: the shared default layer is readable by every authenticated caller.
        readableScopes.add(AgentTemplateScope.workspaceDefault());
        readableScopes.add(AgentTemplateScope.user(actorId));
        // PLAN-0610 W4a (round-3 P1-4): the instance layer is a capability, not a role name. The
        // legacy `users.role == ADMIN` read is gone; a SUPER_ADMIN holder satisfies instance:admin
        // too (its role seed carries every capability atom).
        if (canReadInstanceContent(actorId)) {
            readableScopes.add(AgentTemplateScope.instance());
        }

        List<ResolvedTemplate> matches = new ArrayList<>();
        for (AgentTemplateScope scope : readableScopes) {
            for (AgentTemplate template : findTemplates(scope, templateUuid)) {
                matches.add(new ResolvedTemplate(scope.name(), snapshotFromTemplate(template, actorId)));
            }
        }
        if (matches.isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_TEMPLATE_NOT_FOUND",
                    "No readable Agent template matches the selected ID");
        }
        if (matches.size() > 1) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_ID_AMBIGUOUS",
                    "The selected Agent template ID appears in multiple readable config layers");
        }
        return matches.get(0);
    }

    /**
     * PLAN-0374 T3.1a read route: returns the raw templates[] entries of exactly one
     * caller-readable config layer. Layer visibility reuses the resolveForCreation
     * layer loading and permission semantics (instance=ADMIN, user=self,
     * workspace=member); no merged-effective or cross-layer view is produced.
     */
    @Transactional(readOnly = true)
    public TemplateListView listForCaller(String actorUserId, String layer, UUID workspaceId) {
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
        for (AgentTemplate template : listTemplates(scope)) {
            rows.add(toListView(template, objectMapper));
        }
        // The wire field is workspaceId, not a generic scope id: only the workspace layer
        // has a workspace to report. A user-scoped read must not echo the user id there.
        UUID wireWorkspaceId = AgentTemplateScope.WORKSPACE.equals(scope.name()) ? scope.id() : null;
        return new TemplateListView(scope.name(), wireWorkspaceId, rows);
    }

    /**
     * PLAN-0651 M3 T3.1 (A18/A19): the instance template layer is the N2 atom,
     * {@code READ_INSTANCE_CONTENT}, evaluated at instance scope.
     */
    private boolean canReadInstanceContent(UUID actorId) {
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

    /**
     * task-1914: the storage read for one scope. The repository is the only place that knows
     * whether a scope is deployment-wide (null id) or user/workspace scoped; the service never
     * builds a merged cross-scope query.
     */
    private List<AgentTemplate> findTemplates(AgentTemplateScope scope, UUID templateId) {
        return scope.id() == null
                ? templateRepository.findByScopeAndScopeIdIsNullAndId(scope.name(), templateId)
                        .map(List::of).orElse(List.of())
                : templateRepository.findByScopeAndScopeIdAndId(scope.name(), scope.id(), templateId)
                        .map(List::of).orElse(List.of());
    }

    private List<AgentTemplate> listTemplates(AgentTemplateScope scope) {
        return scope.id() == null
                ? templateRepository.findByScopeAndScopeIdIsNullOrderByCreatedAtAsc(scope.name())
                : templateRepository.findByScopeAndScopeIdOrderByCreatedAtAsc(scope.name(), scope.id());
    }

    /** The wire row keeps the historical templates[] shape (id/name/presetId/...) and adds the table fields. */
    static ObjectNode toListView(AgentTemplate template, ObjectMapper objectMapper) {
        ObjectNode row = objectMapper.createObjectNode();
        row.put("id", template.getId().toString());
        row.put("name", template.getName());
        row.put("description", template.getDescription());
        row.put("systemPrompt", template.getSystemPrompt());
        row.put("toolMode", template.getToolMode());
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

    /** The frozen principal snapshot is derived from a table row, never from stored config JSON. */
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
        snapshot.put("presetId", template.getPresetId().toString());
        snapshot.put("presetName", preset.getName());
        snapshot.put("description", template.getDescription());
        String systemPrompt = template.getSystemPrompt();
        snapshot.put("systemPrompt", systemPrompt);
        snapshot.put("toolMode", template.getToolMode());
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
        // PLAN-0625 D25-09 (Gap H): hooks are part of the capability face, and the template is the
        // declaration source of the preset guard's subscriptions. Without this copy the snapshot
        // dropped them and `AgentPrincipalService.createPrincipalFromTemplate` read a missing node
        // for ever, so a guard created from the builtin template landed with `hooks = NULL`.
        JsonNode hooks = template.getHooks();
        if (hooks != null && !hooks.isNull()) {
            snapshot.set("hooks", hooks.deepCopy());
        }
        withInitialPersona(snapshot, systemPrompt, creatorId);
        return snapshot;
    }

    /**
     * task-1675: persona history lives beside the frozen template snapshot. It is intentionally a
     * JSON subtree, not a second table or an audit-only fact: every revision is readable and can be
     * restored while {@code templateId} remains frozen.
     */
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

    private UUID parseUuid(String value, String errorCode) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, errorCode, "A valid template/user UUID is required", e);
        }
    }

    public record ResolvedTemplate(String sourceLayer, JsonNode snapshot) {}
    public record TemplateListView(String layer, UUID workspaceId, ArrayNode templates) {}

}


