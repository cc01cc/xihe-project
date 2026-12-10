package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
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
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final WorkspaceMembershipService memberships;
    private final AuthorizationGrantRepository grantRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final ApplicationEventPublisher events;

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

    /**
     * PLAN-0374 T3.1a read route: returns the raw templates[] entries of exactly one
     * caller-readable config layer. Layer visibility reuses the resolveForCreation
     * layer loading and permission semantics (instance=ADMIN, user=self,
     * workspace=member); no merged-effective or cross-layer view is produced.
     */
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
        // The wire field is workspaceId, not a generic scope id: only the workspace layer
        // has a workspace to report. A user-scoped read must not echo the user id there.
        UUID wireWorkspaceId = AgentTemplateScope.WORKSPACE.equals(scope.name()) ? scope.id() : null;
        return new TemplateListView(scope.name(), wireWorkspaceId, rows);
    }

    /**
     * task-1926: a template-to-Agent sync starts with a read-only field diff. Nothing is written
     * here; the returned token binds a later apply to exactly this template version and this
     * Agent snapshot, so a confirmation cannot be replayed against a changed row.
     */
    @Transactional(readOnly = true)
    public TemplateSyncDiff previewSync(String actorUserId, UUID templateId, UUID principalId) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        requireUser(actorId);
        AgentTemplate template = loadSyncTemplate(actorId, templateId);
        AgentPrincipal principal = loadSyncPrincipal(principalId);
        requirePrincipalManage(actorId, principal);
        return buildSyncDiff(actorId, template, principal);
    }

    /**
     * task-1926: the explicit confirmation write. Permissions are never copied from the template:
     * the Agent's frozen snapshot stays the authority, so this path cannot become a second grant
     * source. Tool/skill/model fields are applied only when they stay inside the Agent's current
     * ceiling.
     */
    @Transactional
    public TemplateSyncResult applySync(String actorUserId, UUID templateId, UUID principalId,
                                        String confirmToken) {
        if (confirmToken == null || confirmToken.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "AGENT_TEMPLATE_SYNC_CONFIRMATION_REQUIRED",
                    "A confirmation token from the preview response is required");
        }
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        TemplateSyncDiff diff = previewSync(actorUserId, templateId, principalId);
        if (!diff.blockedFields().isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "AGENT_TEMPLATE_SYNC_PRIVILEGE_ESCALATION",
                    "The template exceeds the Agent ceiling: "
                            + String.join(", ", diff.blockedFields()));
        }
        if (!confirmToken.equals(diff.confirmToken())) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_SYNC_STALE",
                    "The template or Agent changed after the diff was shown; preview again");
        }

        AgentTemplate template = loadSyncTemplate(actorId, templateId);
        AgentPrincipal principal = loadSyncPrincipal(principalId);
        ObjectNode snapshot = snapshotOf(principal);
        List<String> applied = new ArrayList<>();
        List<String> preserved = new ArrayList<>();
        boolean hooksChanged = false;
        for (TemplateSyncField field : diff.fields()) {
            if (!field.changed()) {
                continue;
            }
            if (!field.applies()) {
                preserved.add(field.field());
                continue;
            }
            applySyncField(principal, snapshot, field, actorId);
            applied.add(field.field());
            hooksChanged = hooksChanged || "hooks".equals(field.field());
        }
        principal.setTemplateId(template.getId().toString());
        snapshot.put("templateId", template.getId().toString());
        snapshot.put("templateName", template.getName());
        snapshot.put("version", template.getVersion());
        principal.setTemplateSnapshot(snapshot);
        agentPrincipalRepository.saveAndFlush(principal);
        if (hooksChanged) {
            events.publishEvent(new AgentPrincipalService.AdviceProjectionRequested(principalId));
        }
        recordSyncAudit(actorId, template, principalId, applied, preserved);
        return new TemplateSyncResult(template.getId(), principalId, template.getVersion(),
                List.copyOf(applied), List.copyOf(preserved), Instant.now());
    }

    private AgentTemplate loadSyncTemplate(UUID actorId, UUID templateId) {
        AgentTemplate template = templateRepository.findById(templateId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_TEMPLATE_NOT_FOUND", "Agent template not found"));
        if (!AgentTemplate.STATUS_ACTIVE.equals(template.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_ARCHIVED",
                    "Archived template versions cannot be synced");
        }
        if (template.isSystem()) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "AGENT_TEMPLATE_SYNC_SYSTEM_TEMPLATE",
                    "System guard templates are not user-syncable");
        }
        requireTemplateReadable(actorId, template);
        return template;
    }

    private AgentPrincipal loadSyncPrincipal(UUID principalId) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (principal.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_DISABLED",
                    "A disabled Agent principal cannot be synced");
        }
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "AGENT_TEMPLATE_SYNC_GUARD_IMMUTABLE",
                    "A preset guard's configuration is fixed by its own template");
        }
        return principal;
    }

    private void requireUser(UUID actorId) {
        userRepository.findById(actorId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "USER_NOT_FOUND", "User not found"));
    }

    private void requireTemplateReadable(UUID actorId, AgentTemplate template) {
        switch (template.getScope()) {
            case AgentTemplate.SCOPE_INSTANCE -> {
                if (!canReadInstanceContent(actorId)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Instance Agent templates are readable by ADMIN only");
                }
            }
            case AgentTemplate.SCOPE_USER -> {
                if (!actorId.equals(template.getScopeId())) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "User template read must target the caller");
                }
            }
            case AgentTemplate.SCOPE_WORKSPACE_DEFAULT -> {
                // Shared deployment-wide asset: any authenticated caller can read it.
            }
            case AgentTemplate.SCOPE_WORKSPACE -> {
                if (template.getScopeId() == null
                        || !memberships.isMember(template.getScopeId(), actorId)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_ACCESS_DENIED",
                            "Workspace membership is required");
                }
            }
            default -> throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Unknown template scope");
        }
    }

    private void requirePrincipalManage(UUID actorId, AgentPrincipal principal) {
        if (requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, null)) {
            return;
        }
        if (principal.getAgentOwnerUserId() != null
                && principal.getAgentOwnerUserId().equals(actorId)) {
            return;
        }
        for (WorkspaceAgent binding : workspaceAgentRepository.findByIdPrincipalId(principal.getId())) {
            if (requesterAuthority.holdsActionAtom(actorId,
                    ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                    binding.getId().getWorkspaceId())) {
                return;
            }
        }
        throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MANAGE_FORBIDDEN",
                "Only its owner, a holder of MANAGE_AGENT_PRINCIPALS, or an administrator "
                        + "of a workspace that binds this Agent may sync it");
    }

    private TemplateSyncDiff buildSyncDiff(UUID actorId, AgentTemplate template,
                                           AgentPrincipal principal) {
        ObjectNode snapshot = snapshotOf(principal);
        AgentTemplatePreset preset = loadPreset(template);
        List<TemplateSyncField> fields = new ArrayList<>();
        fields.add(field("templateId", textNode(principal.getTemplateId()),
                textNode(template.getId().toString()), true, ""));
        fields.add(field("templateVersion", nodeOrNull(snapshot, "version"),
                numberNode(template.getVersion()), true, ""));
        fields.add(field("templateName", nodeOrNull(snapshot, "templateName"),
                textNode(template.getName()), true, ""));
        fields.add(field("description", nodeOrNull(snapshot, "description"),
                textNode(template.getDescription()), true, ""));
        if (template.getPersona() != null) {
            fields.add(field("persona", nodeOrNull(snapshot, "persona"),
                    textNode(template.getPersona()), true, ""));
        }
        fields.add(field("systemPrompt", nodeOrNull(snapshot, "systemPrompt"),
                textNode(template.getSystemPrompt()), true, ""));

        String provider = modelIntentText(template, "provider");
        String model = modelIntentText(template, "model");
        if (provider != null && model != null) {
            fields.add(field("modelProvider", textNode(principal.getDefaultModelProvider()),
                    textNode(provider), true, ""));
            fields.add(field("modelName", textNode(principal.getDefaultModelName()),
                    textNode(model), true, ""));
        }
        if (template.getHooks() != null) {
            JsonNode hooks = HookAdvisorRegistry.validateSubscriptions(template.getHooks());
            fields.add(field("hooks", principal.getHooks(), hooks, true, ""));
        }
        if (template.getContextPolicy() != null) {
            JsonNode policy = ContextPolicyValidator.validate(template.getContextPolicy());
            fields.add(field("contextPolicy", principal.getContextPolicy(), policy, true, ""));
        }
        if (template.getDelegationPolicy() != null) {
            JsonNode policy = DelegationPolicyValidator.validate(template.getDelegationPolicy());
            fields.add(field("delegationPolicy", principal.getDelegationPolicy(), policy, true, ""));
        }
        if (template.getAllowedTools() != null) {
            fields.add(field("allowedTools", nodeOrNull(snapshot, "allowedTools"),
                    template.getAllowedTools(), true, ""));
        }
        if (template.getAllowedSkills() != null) {
            fields.add(field("allowedSkills", nodeOrNull(snapshot, "allowedSkills"),
                    template.getAllowedSkills(), true, ""));
        }
        TemplateSyncField permissions = field("permissions", nodeOrNull(snapshot, "permissions"),
                preset.getPermissions(), false,
                "The Agent snapshot permissions remain the authority; sync never rewrites them");
        fields.add(permissions);

        List<String> blocked = new ArrayList<>();
        if (permissions.changed() && !permissionsCovered(permissions.after(),
                permissions.before())) {
            blocked.add("permissions");
        }
        if (provider != null && model != null && !modelAllowed(principal.getAllowedModels(),
                provider, model)) {
            blocked.add("modelProvider");
        }
        if (template.getAllowedTools() != null
                && !subset(template.getAllowedTools(), snapshot.get("allowedTools"))) {
            blocked.add("allowedTools");
        }
        if (template.getAllowedSkills() != null
                && !subset(template.getAllowedSkills(), snapshot.get("allowedSkills"))) {
            blocked.add("allowedSkills");
        }
        boolean touchesPermissions = permissions.changed();
        boolean touchesTools = changed(fields, "allowedTools");
        boolean touchesSkills = changed(fields, "allowedSkills");
        boolean touchesModel = changed(fields, "modelProvider") || changed(fields, "modelName");
        String token = syncToken(template, principal, fields, blocked);
        return new TemplateSyncDiff(template.getId(), principal.getId(), template.getVersion(),
                blocked.isEmpty(), token, touchesPermissions, touchesTools, touchesSkills,
                touchesModel, List.copyOf(blocked), List.copyOf(fields));
    }

    private void applySyncField(AgentPrincipal principal, ObjectNode snapshot,
                                TemplateSyncField field, UUID actorId) {
        switch (field.field()) {
            case "templateId" -> principal.setTemplateId(field.after().asText());
            case "templateVersion" -> snapshot.put("version", field.after().asInt());
            case "templateName" -> snapshot.put("templateName", field.after().asText());
            case "description" -> snapshot.put("description", field.after().asText());
            case "persona" -> snapshot.put("persona", field.after().asText());
            case "systemPrompt" -> {
                String prompt = field.after().asText();
                snapshot.put("systemPrompt", prompt);
                appendPersonaRevision(snapshot, prompt, actorId);
            }
            case "modelProvider" -> {
                principal.setDefaultModelProvider(field.after().asText());
                snapshot.put("provider", field.after().asText());
            }
            case "modelName" -> {
                principal.setDefaultModelName(field.after().asText());
                snapshot.put("model", field.after().asText());
            }
            case "hooks" -> {
                JsonNode hooks = field.after().isNull() ? null : field.after().deepCopy();
                principal.setHooks(hooks);
                setOrNull(snapshot, "hooks", hooks);
            }
            case "contextPolicy" -> {
                JsonNode policy = field.after().isNull() ? null : field.after().deepCopy();
                principal.setContextPolicy(policy);
                setOrNull(snapshot, "contextPolicy", policy);
            }
            case "delegationPolicy" -> {
                JsonNode policy = field.after().isNull() ? null : field.after().deepCopy();
                principal.setDelegationPolicy(policy);
                setOrNull(snapshot, "delegationPolicy", policy);
            }
            case "allowedTools" -> setOrNull(snapshot, "allowedTools", field.after());
            case "allowedSkills" -> setOrNull(snapshot, "allowedSkills", field.after());
            default -> {
                // Protected fields (permissions) are never applied.
            }
        }
    }

    private void appendPersonaRevision(ObjectNode snapshot, String systemPrompt, UUID actorId) {
        JsonNode existing = snapshot.get("personaRevisions");
        if (existing == null || !existing.isArray()) {
            return;
        }
        int nextRevision = snapshot.path("personaRevision").asInt(1) + 1;
        ObjectNode revision = ((ArrayNode) existing).addObject();
        revision.put("revision", nextRevision);
        revision.put("systemPrompt", systemPrompt);
        revision.put("createdAt", Instant.now().toString());
        revision.put("createdBy", actorId.toString());
        snapshot.put("personaRevision", nextRevision);
    }

    private void recordSyncAudit(UUID actorId, AgentTemplate template, UUID principalId,
                                 List<String> applied, List<String> preserved) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("templateId", template.getId().toString());
        detail.put("templateVersion", template.getVersion());
        ArrayNode appliedNode = detail.putArray("appliedFields");
        applied.forEach(appliedNode::add);
        ArrayNode preservedNode = detail.putArray("preservedFields");
        preserved.forEach(preservedNode::add);
        if (AgentTemplate.SCOPE_INSTANCE.equals(template.getScope())
                || AgentTemplate.SCOPE_WORKSPACE_DEFAULT.equals(template.getScope())) {
            audit.recordInstanceDurableChange(actorId.toString(), "agent_template_synced",
                    "agent_principal", principalId.toString(), detail.toString());
        } else if (AgentTemplate.SCOPE_WORKSPACE.equals(template.getScope())
                && template.getScopeId() != null) {
            audit.recordDurableChange(actorId.toString(), template.getScopeId().toString(),
                    "agent_template_synced", "agent_principal", principalId.toString(),
                    detail.toString());
        } else {
            audit.recordDurableChange(actorId.toString(), null, "agent_template_synced",
                    "agent_principal", principalId.toString(), detail.toString());
        }
    }

    private AgentTemplatePreset loadPreset(AgentTemplate template) {
        return (template.getScopeId() == null
                ? presetRepository.findByScopeAndScopeIdIsNullAndPresetId(
                        template.getScope(), template.getPresetId())
                : presetRepository.findByScopeAndScopeIdAndPresetId(
                        template.getScope(), template.getScopeId(), template.getPresetId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                        "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Template preset reference is missing from its scope"));
    }

    private ObjectNode snapshotOf(AgentPrincipal principal) {
        JsonNode snapshot = principal.getTemplateSnapshot();
        return snapshot != null && snapshot.isObject()
                ? ((ObjectNode) snapshot).deepCopy() : objectMapper.createObjectNode();
    }

    private boolean permissionsCovered(JsonNode proposed, JsonNode ceiling) {
        Set<GrantIntersectionEvaluator.PermissionAtom> requested = evaluator.parse(
                proposed != null && proposed.isArray() ? proposed : JsonNodeFactory.instance.arrayNode());
        Set<GrantIntersectionEvaluator.PermissionAtom> held = evaluator.parse(
                ceiling != null && ceiling.isArray() ? ceiling : JsonNodeFactory.instance.arrayNode());
        for (GrantIntersectionEvaluator.PermissionAtom atom : requested) {
            boolean covered = held.stream().anyMatch(candidate ->
                    candidate.actionClass().equals(atom.actionClass())
                            && ToolFaceRegistry.resourceCovers(atom.actionClass(),
                            candidate.resource(), atom.resource()));
            if (!covered) {
                return false;
            }
        }
        return true;
    }

    private static boolean modelAllowed(JsonNode allowedModels, String provider, String model) {
        if (allowedModels == null || allowedModels.isNull()) {
            return true;
        }
        if (!allowedModels.isArray()) {
            return false;
        }
        for (JsonNode entry : allowedModels) {
            if (provider.equals(textOrNull(entry.get("provider")))
                    && model.equals(textOrNull(entry.get("model")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean subset(JsonNode proposed, JsonNode ceiling) {
        if (proposed == null || proposed.isNull()) {
            return true;
        }
        if (!proposed.isArray()) {
            return false;
        }
        if (ceiling == null || ceiling.isNull()) {
            return true;
        }
        if (!ceiling.isArray()) {
            return false;
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (JsonNode entry : ceiling) {
            allowed.add(entry.toString());
        }
        for (JsonNode entry : proposed) {
            if (!allowed.contains(entry.toString())) {
                return false;
            }
        }
        return true;
    }

    private static String syncToken(AgentTemplate template, AgentPrincipal principal,
                                    List<TemplateSyncField> fields, List<String> blocked) {
        ObjectNode proof = JsonNodeFactory.instance.objectNode();
        proof.put("templateId", template.getId().toString());
        proof.put("templateVersion", template.getVersion());
        proof.put("principalId", principal.getId().toString());
        proof.put("currentTemplateId", principal.getTemplateId());
        proof.set("currentSnapshot", principal.getTemplateSnapshot());
        ArrayNode fieldNodes = proof.putArray("fields");
        for (TemplateSyncField field : fields) {
            ObjectNode row = fieldNodes.addObject();
            row.put("field", field.field());
            row.set("before", field.before());
            row.set("after", field.after());
            row.put("applies", field.applies());
        }
        ArrayNode blockedNode = proof.putArray("blockedFields");
        blocked.forEach(blockedNode::add);
        return sha256Hex(proof);
    }

    private static String sha256Hex(JsonNode value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is a required JVM algorithm", e);
        }
    }

    private static TemplateSyncField field(String name, JsonNode before, JsonNode after,
                                           boolean applies, String note) {
        JsonNode normalizedBefore = before == null ? JsonNodeFactory.instance.nullNode() : before;
        JsonNode normalizedAfter = after == null ? JsonNodeFactory.instance.nullNode() : after;
        return new TemplateSyncField(name, normalizedBefore, normalizedAfter,
                !Objects.equals(normalizedBefore, normalizedAfter), applies, note);
    }

    private static boolean changed(List<TemplateSyncField> fields, String name) {
        return fields.stream().anyMatch(field -> field.field().equals(name) && field.changed());
    }

    private static JsonNode nodeOrNull(JsonNode parent, String field) {
        if (parent == null || !parent.isObject()) {
            return JsonNodeFactory.instance.nullNode();
        }
        JsonNode value = parent.get(field);
        return value == null ? JsonNodeFactory.instance.nullNode() : value;
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    private static String modelIntentText(AgentTemplate template, String field) {
        JsonNode intent = template.getModelIntent();
        return intent != null && intent.isObject() ? textOrNull(intent.get(field)) : null;
    }

    private static JsonNode textNode(String value) {
        return value == null ? JsonNodeFactory.instance.nullNode()
                : JsonNodeFactory.instance.textNode(value);
    }

    private static JsonNode numberNode(int value) {
        return JsonNodeFactory.instance.numberNode(value);
    }

    private static void setOrNull(ObjectNode target, String field, JsonNode value) {
        if (value == null || value.isNull()) {
            target.putNull(field);
        } else {
            target.set(field, value.deepCopy());
        }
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

    /** The wire row keeps the historical templates[] shape (id/name/presetId/...) and adds the table fields. */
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


