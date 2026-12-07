package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateCreateRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateUpdateRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateView;
import com.cc01cc.p.xihe.cp.agent.model.AgentSaveAsTemplateRequest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * task-1914: template row CRUD, split out of {@link AgentTemplateService} so the read/snapshot
 * service stays near its pre-existing size. The write gates live here, in one place; the read
 * path delegates only for snapshot construction.
 */
@Service
public class AgentTemplateCrudService {

    private static final Logger logger = LoggerFactory.getLogger(AgentTemplateCrudService.class);
    private final AgentTemplateRepository templates;
    private final AgentTemplatePresetRepository presets;
    private final AgentPrincipalRepository principals;
    private final UserRepository users;
    private final WorkspaceRepository workspaces;
    private final WorkspaceMembershipService memberships;
    private final AuthorizationGrantRepository grants;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final AuditLogger audit;
    private final CredentialService credentials;
    private final RequesterAuthority requesterAuthority;
    private final AgentTemplateRules rules;

    public AgentTemplateCrudService(AgentTemplateRepository templates,
                                    AgentTemplatePresetRepository presets,
                                    AgentPrincipalRepository principals,
                                    UserRepository users,
                                    WorkspaceRepository workspaces,
                                    WorkspaceMembershipService memberships,
                                    AuthorizationGrantRepository grants,
                                    GrantIntersectionEvaluator evaluator,
                                    ObjectMapper objectMapper,
                                    AuditLogger audit,
                                    CredentialService credentials,
                                    RequesterAuthority requesterAuthority,
                                    AgentTemplateRules rules) {
        this.templates = templates;
        this.presets = presets;
        this.principals = principals;
        this.users = users;
        this.workspaces = workspaces;
        this.memberships = memberships;
        this.grants = grants;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.credentials = credentials;
        this.requesterAuthority = requesterAuthority;
        this.rules = rules;
    }

    @Transactional(readOnly = true)
    public AgentTemplateView getForCaller(String actorUserId, UUID templateId) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        users.findById(actorId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        List<AgentTemplateScope> readable = new ArrayList<>();
        readable.add(AgentTemplateScope.workspaceDefault());
        readable.add(AgentTemplateScope.user(actorId));
        if (canReadInstanceContent(actorId)) {
            readable.add(AgentTemplateScope.instance());
        }
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId != null && !workspaceId.isBlank()) {
            readable.add(AgentTemplateScope.workspace(parseUuid(workspaceId, "INVALID_WORKSPACE")));
        }
        for (AgentTemplateScope scope : readable) {
            for (AgentTemplate row : findTemplates(scope, templateId)) {
                return AgentTemplateView.from(row);
            }
        }
        throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_TEMPLATE_NOT_FOUND", "Agent template not found");
    }

    @Transactional
    public AgentTemplateView create(String actorUserId, AgentTemplateCreateRequest request) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        User actor = loadActor(actorId);
        AgentTemplateScope scope = AgentTemplateScope.parse(request.scope(), request.scopeId());
        requireScopeWrite(actor, scope);
        if (request.name() == null || request.name().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TEMPLATE", "name is required");
        }
        if (request.systemPrompt() == null || request.systemPrompt().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TEMPLATE", "systemPrompt is required");
        }
        if (request.presetId() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TEMPLATE", "presetId is required");
        }
        AgentTemplate row = new AgentTemplate();
        row.setScope(scope.name());
        row.setScopeId(scope.id());
        row.setName(request.name().trim());
        row.setDescription(request.description() == null ? "" : request.description());
        row.setPersona(request.persona());
        row.setSystemPrompt(request.systemPrompt());
        row.setModelIntent(request.modelIntent());
        row.setToolMode(AgentTemplateRules.validToolMode(request.toolMode()));
        row.setAllowedTools(request.allowedTools());
        row.setAllowedSkills(request.allowedSkills());
        row.setHooks(HookAdvisorRegistry.validateSubscriptions(request.hooks()));
        row.setContextPolicy(request.contextPolicy());
        row.setDelegationPolicy(request.delegationPolicy());
        row.setDefaultGrants(request.defaultGrants() == null
                ? objectMapper.createArrayNode() : request.defaultGrants());
        rules.requireGrantArray(row.getDefaultGrants());
        row.setPresetId(request.presetId());
        row.setCreatedFrom("template-create");
        row.setCreatedBy(actorId);
        requirePresetInScope(scope, row.getPresetId());
        rules.requireAtomsWithinGrants(actorId, scope, row.getDefaultGrants());
        if (!templates.findActiveVersions(scope.name(), scope.id(), row.getName()).isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_NAME_EXISTS",
                    "An active template with this name already exists in the scope");
        }
        row.setVersion(templates.maxVersion(scope.name(), scope.id(), row.getName()) + 1);
        AgentTemplate saved = templates.saveAndFlush(row);
        AgentTemplateWriteSupport.recordAudit(audit, objectMapper, actorId,
                "agent_template_created", scope, saved, null, null);
        return AgentTemplateView.from(saved);
    }

    @Transactional
    public AgentTemplateView update(String actorUserId, UUID templateId, AgentTemplateUpdateRequest request) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        AgentTemplate row = loadWritable(actorUserId, templateId);
        AgentTemplateScope scope = new AgentTemplateScope(row.getScope(), row.getScopeId());
        AgentTemplate next = AgentTemplateWriteSupport.copy(row, actorId, "template-update");
        boolean changed = false;
        if (request.description() != null && !request.description().equals(row.getDescription())) {
            next.setDescription(request.description());
            changed = true;
        }
        if (request.persona() != null && !request.persona().equals(row.getPersona())) {
            next.setPersona(request.persona());
            changed = true;
        }
        if (request.systemPrompt() != null && !request.systemPrompt().equals(row.getSystemPrompt())) {
            next.setSystemPrompt(request.systemPrompt());
            changed = true;
        }
        if (request.modelIntent() != null && !Objects.equals(request.modelIntent(), row.getModelIntent())) {
            next.setModelIntent(request.modelIntent());
            changed = true;
        }
        if (request.toolMode() != null) {
            String toolMode = AgentTemplateRules.validToolMode(request.toolMode());
            if (!toolMode.equals(row.getToolMode())) {
                next.setToolMode(toolMode);
                changed = true;
            }
        }
        if (request.allowedTools() != null && !Objects.equals(request.allowedTools(), row.getAllowedTools())) {
            next.setAllowedTools(request.allowedTools());
            changed = true;
        }
        if (request.allowedSkills() != null && !Objects.equals(request.allowedSkills(), row.getAllowedSkills())) {
            next.setAllowedSkills(request.allowedSkills());
            changed = true;
        }
        if (request.hooks() != null) {
            JsonNode hooks = HookAdvisorRegistry.validateSubscriptions(request.hooks());
            if (!Objects.equals(hooks, row.getHooks())) {
                next.setHooks(hooks);
                changed = true;
            }
        }
        if (request.contextPolicy() != null
                && !Objects.equals(request.contextPolicy(), row.getContextPolicy())) {
            next.setContextPolicy(request.contextPolicy());
            changed = true;
        }
        if (request.delegationPolicy() != null
                && !Objects.equals(request.delegationPolicy(), row.getDelegationPolicy())) {
            next.setDelegationPolicy(request.delegationPolicy());
            changed = true;
        }
        if (request.defaultGrants() != null) {
            rules.requireGrantArray(request.defaultGrants());
            rules.requireAtomsWithinGrants(actorId, scope, request.defaultGrants());
            if (!Objects.equals(request.defaultGrants(), row.getDefaultGrants())) {
                next.setDefaultGrants(request.defaultGrants());
                changed = true;
            }
        }
        if (!changed) {
            return AgentTemplateView.from(row);
        }
        next.setVersion(templates.maxVersion(row.getScope(), row.getScopeId(), row.getName()) + 1);
        row.setStatus(AgentTemplate.STATUS_ARCHIVED);
        templates.saveAndFlush(row);
        AgentTemplate saved = templates.saveAndFlush(next);
        AgentTemplateWriteSupport.recordAudit(audit, objectMapper, actorId,
                "agent_template_versioned", scope, saved, row.getId(), null);
        return AgentTemplateView.from(saved);
    }

    @Transactional
    public AgentTemplateView bumpVersion(String actorUserId, UUID templateId) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        AgentTemplate current = loadWritable(actorUserId, templateId);
        AgentTemplateScope scope = new AgentTemplateScope(current.getScope(), current.getScopeId());
        AgentTemplate next = AgentTemplateWriteSupport.copy(current, actorId, "version-bump");
        next.setVersion(templates.maxVersion(current.getScope(), current.getScopeId(), current.getName()) + 1);
        current.setStatus(AgentTemplate.STATUS_ARCHIVED);
        templates.saveAndFlush(current);
        AgentTemplate saved = templates.saveAndFlush(next);
        AgentTemplateWriteSupport.recordAudit(audit, objectMapper, actorId,
                "agent_template_versioned", scope, saved, current.getId(), null);
        return AgentTemplateView.from(saved);
    }

    @Transactional
    public AgentTemplateView archive(String actorUserId, UUID templateId) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        AgentTemplate row = loadWritable(actorUserId, templateId, true);
        AgentTemplateScope scope = new AgentTemplateScope(row.getScope(), row.getScopeId());
        if (AgentTemplate.STATUS_ARCHIVED.equals(row.getStatus())) {
            return AgentTemplateView.from(row);
        }
        // task-1926: archiving a template that live principals still reference is allowed — their
        // frozen snapshot keeps working — but the count goes into the audit row so "why did this
        // disappear from the picker while N agents still run it" is answerable later.
        long referencedBy = principals.findByTemplateId(templateId.toString()).size();
        row.setStatus(AgentTemplate.STATUS_ARCHIVED);
        AgentTemplate saved = templates.saveAndFlush(row);
        AgentTemplateWriteSupport.recordAudit(audit, objectMapper, actorId,
                "agent_template_archived", scope, saved, null, referencedBy);
        return AgentTemplateView.from(saved);
    }

    /**
     * task-1914 `save-as-template`: only the configuration fields leave the principal. Memory,
     * calendar, notebook, token, run, session, audit and credentials are deliberately not read.
     */
    @Transactional
    public AgentTemplateView saveAsTemplate(String actorUserId, UUID principalId,
                                            AgentSaveAsTemplateRequest request) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        AgentPrincipal principal = principals.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                        "Agent principal not found"));
        String scopeName = request.scope() == null ? AgentTemplateScope.USER : request.scope();
        UUID scopeId = request.scopeId();
        if (scopeId == null && AgentTemplateScope.USER.equals(scopeName)) {
            scopeId = actorId;
        }
        AgentTemplateScope scope = AgentTemplateScope.parse(scopeName, scopeId);
        requireScopeWrite(loadActor(actorId), scope);
        JsonNode snapshot = principal.getTemplateSnapshot();
        if (snapshot == null || !snapshot.isObject()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_SNAPSHOT_MISSING",
                    "The principal has no frozen template snapshot");
        }
        String name = request.name() == null || request.name().isBlank()
                ? principal.getName() : request.name().trim();
        String presetIdText = snapshot.path("presetId").isTextual()
                ? snapshot.path("presetId").asText() : null;
        if (presetIdText == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_SNAPSHOT_MISSING",
                    "The principal snapshot has no preset");
        }
        UUID presetId = parseUuid(presetIdText, "INVALID_TEMPLATE_PRESET_ID");
        requirePresetInScope(scope, presetId);
        AgentTemplate row = new AgentTemplate();
        row.setScope(scope.name());
        row.setScopeId(scope.id());
        row.setName(name);
        row.setDescription(request.description() != null
                ? request.description()
                : snapshot.path("description").isTextual() ? snapshot.path("description").asText() : "");
        row.setSystemPrompt(snapshot.path("systemPrompt").isTextual()
                ? snapshot.path("systemPrompt").asText() : "");
        row.setToolMode(AgentTemplateRules.validToolMode(snapshot.path("toolMode").isTextual()
                ? snapshot.path("toolMode").asText() : null));
        ObjectNode modelIntent = objectMapper.createObjectNode();
        if (snapshot.path("provider").isTextual()) {
            modelIntent.put("provider", snapshot.path("provider").asText());
        }
        if (snapshot.path("model").isTextual()) {
            modelIntent.put("model", snapshot.path("model").asText());
        }
        row.setModelIntent(modelIntent.isEmpty() ? null : modelIntent);
        JsonNode permissions = snapshot.get("permissions");
        row.setDefaultGrants(permissions == null ? objectMapper.createArrayNode() : permissions.deepCopy());
        row.setPresetId(presetId);
        row.setCreatedFrom("save-as-template");
        row.setSourcePrincipalId(principalId);
        row.setCreatedBy(actorId);
        for (AgentTemplate active : templates.findActiveVersions(scope.name(), scope.id(), name)) {
            active.setStatus(AgentTemplate.STATUS_ARCHIVED);
            templates.save(active);
        }
        templates.flush();
        row.setVersion(templates.maxVersion(scope.name(), scope.id(), name) + 1);
        row.setStatus(AgentTemplate.STATUS_ACTIVE);
        rules.requireAtomsWithinGrants(actorId, scope, row.getDefaultGrants());
        AgentTemplate saved = templates.saveAndFlush(row);
        AgentTemplateWriteSupport.recordAudit(audit, objectMapper, actorId,
                "agent_template_saved_from_principal", scope, saved, null, null);
        return AgentTemplateView.from(saved);
    }

    private AgentTemplate loadWritable(String actorUserId, UUID templateId) {
        return loadWritable(actorUserId, templateId, false);
    }

    private AgentTemplate loadWritable(String actorUserId, UUID templateId, boolean allowArchived) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        AgentTemplate row = templates.findByIdForUpdate(templateId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "AGENT_TEMPLATE_NOT_FOUND",
                        "Agent template not found"));
        AgentTemplateScope scope = new AgentTemplateScope(row.getScope(), row.getScopeId());
        requireScopeWrite(loadActor(actorId), scope);
        if (row.isSystem() && !canWriteInstanceContent(actorId)) {
            throw new ConfigService.ConfigAccessException(
                    "System templates are writable by instance administrators only");
        }
        if (!allowArchived && AgentTemplate.STATUS_ARCHIVED.equals(row.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_ARCHIVED",
                    "Archived template versions are read-only");
        }
        return row;
    }

    private User loadActor(UUID actorId) {
        return users.findById(actorId)
                .orElseThrow(() -> new ConfigService.ConfigAccessException("Template writer is unavailable"));
    }

    private void requireScopeWrite(User actor, AgentTemplateScope scope) {
        UUID actorId = actor.getId();
        String resource = "*";
        switch (scope.name()) {
            case AgentTemplateScope.INSTANCE -> {
                if (!canWriteInstanceContent(actorId) || scope.id() != null) {
                    throw new ConfigService.ConfigAccessException("Instance template write is not allowed");
                }
            }
            case AgentTemplateScope.USER -> {
                if (!actorId.equals(scope.id())) {
                    throw new ConfigService.ConfigAccessException("User template write must target the caller");
                }
            }
            case AgentTemplateScope.WORKSPACE -> {
                if (scope.id() == null) {
                    throw new ConfigService.ConfigAccessException("Workspace template scope is invalid");
                }
                requireWorkspace(actorId, scope.id());
                resource = scope.id().toString();
                requireAction(actorId, scope.id(), ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, resource);
            }
            case AgentTemplateScope.WORKSPACE_DEFAULT -> {
                if (scope.id() != null) {
                    throw new ConfigService.ConfigAccessException("Workspace-default template scope is invalid");
                }
                requireAction(actorId, null,
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG, "*");
                return;
            }
            default -> throw new ConfigService.ConfigAccessException("Template scope is not writable");
        }
        requireAction(actorId, scope.id(), ToolFaceRegistry.ACTION_CREATE_TEMPLATE, resource);
    }

    private void requireAction(UUID actorId, UUID workspaceId, String atom, String resource) {
        try {
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions = evaluator.union(
                    grants.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, actorId));
            PolicyRequest request = new PolicyRequest("config.agent-config.write", List.of(atom),
                    List.of(resource), ToolShape.STRUCTURED, actorId.toString(),
                    workspaceId == null ? null : workspaceId.toString(), null, null, null);
            if (!evaluator.allows(request, List.of(permissions))) {
                throw new ConfigService.ConfigAccessException("Template write grant is required");
            }
        } catch (ConfigService.ConfigAccessException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.error("Agent template grant evaluation failed closed: actor={}, action={}, errorType={}",
                    actorId, atom, e.getClass().getSimpleName());
            throw new ConfigService.ConfigAccessException("Template write grant could not be verified");
        }
    }

    private boolean canReadInstanceContent(UUID actorId) {
        return requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT, null);
    }

    private boolean canWriteInstanceContent(UUID actorId) {
        return requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT, null);
    }

    private void requireWorkspace(UUID actorId, UUID workspaceId) {
        workspaces.findByIdAndDeletedAtIsNull(workspaceId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND", "Workspace not found"));
        if (!memberships.isMember(workspaceId, actorId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "WORKSPACE_ACCESS_DENIED", "Workspace membership is required");
        }
    }

    private void requirePresetInScope(AgentTemplateScope scope, UUID presetId) {
        if (scope.id() == null) {
            if (presets.findByScopeAndScopeIdIsNullAndPresetId(scope.name(), presetId).isEmpty()) {
                throw missingPreset();
            }
        } else if (presets.findByScopeAndScopeIdAndPresetId(scope.name(), scope.id(), presetId).isEmpty()) {
            throw missingPreset();
        }
    }

    private static CpApiException missingPreset() {
        return new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                "Template preset reference is missing from its scope");
    }







    private List<AgentTemplate> findTemplates(AgentTemplateScope scope, UUID templateId) {
        return scope.id() == null
                ? templates.findByScopeAndScopeIdIsNullAndId(scope.name(), templateId)
                        .map(List::of).orElse(List.of())
                : templates.findByScopeAndScopeIdAndId(scope.name(), scope.id(), templateId)
                        .map(List::of).orElse(List.of());
    }

    private static UUID parseUuid(String value, String errorCode) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, errorCode,
                    "A valid UUID is required", e);
        }
    }
}
