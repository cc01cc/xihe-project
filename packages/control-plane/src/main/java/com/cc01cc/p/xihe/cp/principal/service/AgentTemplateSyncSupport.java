package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Template sync diff/apply machinery: load, ceiling review, field application, audit. */
final class AgentTemplateSyncSupport {
    private static final Logger logger = LoggerFactory.getLogger(AgentTemplateService.class);
    private final AgentTemplateService owner;
    private final AgentTemplateRepository templateRepository;
    private final AgentTemplatePresetRepository presetRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final WorkspaceMembershipService memberships;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final ApplicationEventPublisher events;

    AgentTemplateSyncSupport(AgentTemplateService owner,
                             AgentTemplateRepository templateRepository,
                             AgentTemplatePresetRepository presetRepository,
                             AgentPrincipalRepository agentPrincipalRepository, UserRepository userRepository,
                             WorkspaceAgentRepository workspaceAgentRepository,
                             WorkspaceMembershipService memberships, GrantIntersectionEvaluator evaluator,
                             ObjectMapper objectMapper, RequesterAuthority requesterAuthority,
                             AuditLogger audit, ApplicationEventPublisher events) {
        this.owner = owner;
        this.templateRepository = templateRepository;
        this.presetRepository = presetRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.memberships = memberships;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.events = events;
    }
    AgentTemplateService.TemplateSyncDiff previewSync(String actorUserId, UUID templateId, UUID principalId) {
        UUID actorId = AgentTemplateService.parseUuid(actorUserId, "INVALID_ACTOR");
        requireUser(actorId);
        AgentTemplate template = loadSyncTemplate(actorId, templateId);
        AgentPrincipal principal = loadSyncPrincipal(principalId);
        requirePrincipalManage(actorId, principal);
        return buildSyncDiff(actorId, template, principal);
    }
    AgentTemplateService.TemplateSyncResult applySync(String actorUserId, UUID templateId, UUID principalId,
                                        String confirmToken) {
        if (confirmToken == null || confirmToken.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "AGENT_TEMPLATE_SYNC_CONFIRMATION_REQUIRED",
                    "A confirmation token from the preview response is required");
        }
        UUID actorId = AgentTemplateService.parseUuid(actorUserId, "INVALID_ACTOR");
        AgentTemplateService.TemplateSyncDiff diff = previewSync(actorUserId, templateId, principalId);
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
        for (AgentTemplateService.TemplateSyncField field : diff.fields()) {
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
        return new AgentTemplateService.TemplateSyncResult(template.getId(), principalId, template.getVersion(),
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
                if (!owner.canReadInstanceContent(actorId)) {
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
    private AgentTemplateService.TemplateSyncDiff buildSyncDiff(UUID actorId, AgentTemplate template,
                                           AgentPrincipal principal) {
        ObjectNode snapshot = snapshotOf(principal);
        AgentTemplatePreset preset = loadPreset(template);
        List<AgentTemplateService.TemplateSyncField> fields = new ArrayList<>();
        fields.add(field("templateId", AgentTemplateService.textNode(principal.getTemplateId()),
                AgentTemplateService.textNode(template.getId().toString()), true, ""));
        fields.add(field("templateVersion", AgentTemplateService.nodeOrNull(snapshot, "version"),
                AgentTemplateService.numberNode(template.getVersion()), true, ""));
        fields.add(field("templateName", AgentTemplateService.nodeOrNull(snapshot, "templateName"),
                AgentTemplateService.textNode(template.getName()), true, ""));
        fields.add(field("description", AgentTemplateService.nodeOrNull(snapshot, "description"),
                AgentTemplateService.textNode(template.getDescription()), true, ""));
        if (template.getPersona() != null) {
            fields.add(field("persona", AgentTemplateService.nodeOrNull(snapshot, "persona"),
                    AgentTemplateService.textNode(template.getPersona()), true, ""));
        }
        fields.add(field("systemPrompt", AgentTemplateService.nodeOrNull(snapshot, "systemPrompt"),
                AgentTemplateService.textNode(template.getSystemPrompt()), true, ""));
        String provider = AgentTemplateService.modelIntentText(template, "provider");
        String model = AgentTemplateService.modelIntentText(template, "model");
        if (provider != null && model != null) {
            fields.add(field("modelProvider", AgentTemplateService.textNode(principal.getDefaultModelProvider()),
                    AgentTemplateService.textNode(provider), true, ""));
            fields.add(field("modelName", AgentTemplateService.textNode(principal.getDefaultModelName()),
                    AgentTemplateService.textNode(model), true, ""));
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
            fields.add(field("allowedTools", AgentTemplateService.nodeOrNull(snapshot, "allowedTools"),
                    template.getAllowedTools(), true, ""));
        }
        if (template.getAllowedSkills() != null) {
            fields.add(field("allowedSkills", AgentTemplateService.nodeOrNull(snapshot, "allowedSkills"),
                    template.getAllowedSkills(), true, ""));
        }
        AgentTemplateService.TemplateSyncField permissions = field("permissions", AgentTemplateService.nodeOrNull(snapshot, "permissions"),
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
        boolean touchesTools = AgentTemplateService.changed(fields, "allowedTools");
        boolean touchesSkills = AgentTemplateService.changed(fields, "allowedSkills");
        boolean touchesModel = AgentTemplateService.changed(fields, "modelProvider") || AgentTemplateService.changed(fields, "modelName");
        String token = syncToken(template, principal, fields, blocked);
        return new AgentTemplateService.TemplateSyncDiff(template.getId(), principal.getId(), template.getVersion(),
                blocked.isEmpty(), token, touchesPermissions, touchesTools, touchesSkills,
                touchesModel, List.copyOf(blocked), List.copyOf(fields));
    }
    private void applySyncField(AgentPrincipal principal, ObjectNode snapshot,
                                AgentTemplateService.TemplateSyncField field, UUID actorId) {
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
                AgentTemplateService.setOrNull(snapshot, "hooks", hooks);
            }
            case "contextPolicy" -> {
                JsonNode policy = field.after().isNull() ? null : field.after().deepCopy();
                principal.setContextPolicy(policy);
                AgentTemplateService.setOrNull(snapshot, "contextPolicy", policy);
            }
            case "delegationPolicy" -> {
                JsonNode policy = field.after().isNull() ? null : field.after().deepCopy();
                principal.setDelegationPolicy(policy);
                AgentTemplateService.setOrNull(snapshot, "delegationPolicy", policy);
            }
            case "allowedTools" -> AgentTemplateService.setOrNull(snapshot, "allowedTools", field.after());
            case "allowedSkills" -> AgentTemplateService.setOrNull(snapshot, "allowedSkills", field.after());
            default -> {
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
            if (provider.equals(AgentTemplateService.textOrNull(entry.get("provider")))
                    && model.equals(AgentTemplateService.textOrNull(entry.get("model")))) {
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
                                    List<AgentTemplateService.TemplateSyncField> fields, List<String> blocked) {
        ObjectNode proof = JsonNodeFactory.instance.objectNode();
        proof.put("templateId", template.getId().toString());
        proof.put("templateVersion", template.getVersion());
        proof.put("principalId", principal.getId().toString());
        proof.put("currentTemplateId", principal.getTemplateId());
        proof.set("currentSnapshot", principal.getTemplateSnapshot());
        ArrayNode fieldNodes = proof.putArray("fields");
        for (AgentTemplateService.TemplateSyncField field : fields) {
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
    private static AgentTemplateService.TemplateSyncField field(String name, JsonNode before, JsonNode after,
                                           boolean applies, String note) {
        JsonNode normalizedBefore = before == null ? JsonNodeFactory.instance.nullNode() : before;
        JsonNode normalizedAfter = after == null ? JsonNodeFactory.instance.nullNode() : after;
        return new AgentTemplateService.TemplateSyncField(name, normalizedBefore, normalizedAfter,
                !Objects.equals(normalizedBefore, normalizedAfter), applies, note);
    }
}
