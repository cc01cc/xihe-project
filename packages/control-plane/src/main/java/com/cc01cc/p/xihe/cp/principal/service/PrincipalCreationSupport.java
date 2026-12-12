package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

class PrincipalCreationSupport {
    private final AgentPrincipalService s;
    private final AgentOwnerResolver ownerResolver;
    private final CalendarIdentitySupport calendars;
    PrincipalCreationSupport(AgentPrincipalService s, AgentOwnerResolver ownerResolver,
                             CalendarIdentitySupport calendars) {
        this.s = s;
        this.ownerResolver = java.util.Objects.requireNonNull(ownerResolver,
                "AgentOwnerResolver is required");
        this.calendars = java.util.Objects.requireNonNull(calendars,
                "CalendarIdentitySupport is required");
    }
    public AgentPrincipal createPrincipalFromTemplate(String actorUserId, String name, String templateId,
                                                      String defaultModelProvider,
                                                      String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                                                      String origin, String presetId,
                                                      List<UUID> roleIds) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        AgentTemplateService.ResolvedTemplate resolved = s.agentTemplateService.resolveForCreation(
                actorUserId, null, templateId);
        String resolvedTemplateId = s.lifecycle.optionalText(resolved.snapshot(), "templateId");
        UUID workspaceContext = currentWorkspaceContext();
        String authorizationAction = requireCreationAction(actorId, workspaceContext);
        JsonNode templateHooks = resolved.snapshot().path("hooks");
        JsonNode effectiveHooks = hooks != null ? hooks
                : (templateHooks.isMissingNode() || templateHooks.isNull()) ? null : templateHooks.deepCopy();
        return createPrincipal(actorUserId, name, resolvedTemplateId, resolved.snapshot(),
                defaultModelProvider, defaultModelName, allowedModels, effectiveHooks,
                origin == null || origin.isBlank() ? AgentPrincipal.ORIGIN_USER : origin,
                presetId, roleIds, authorizationAction);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot) {
        return createPrincipal(actorUserId, name, templateId, templateSnapshot, null, null, null,
                null, AgentPrincipal.ORIGIN_USER, null, null);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot,
                                          String defaultModelProvider, String defaultModelName,
                                          JsonNode allowedModels, JsonNode hooks,
                                          String origin, String presetId, List<UUID> roleIds) {
        return createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider,
                defaultModelName, allowedModels, hooks, origin, presetId, roleIds,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot,
                                          String defaultModelProvider, String defaultModelName,
                                          JsonNode allowedModels, JsonNode hooks,
                                          String origin, String presetId, List<UUID> roleIds,
                                          String authorizationAction) {
        return createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider,
                defaultModelName, allowedModels, hooks, origin, presetId, roleIds, authorizationAction,
                null, null);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot,
                                          String defaultModelProvider, String defaultModelName,
                                          JsonNode allowedModels, JsonNode hooks,
                                          String origin, String presetId, List<UUID> roleIds,
                                          String authorizationAction,
                                          UUID clonedFromPrincipalId, UUID cloneRootPrincipalId) {
        s.binding.lockInstanceMutex();
        JsonNode checkedHooks = HookAdvisorRegistry.validateSubscriptions(hooks);
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        if (!s.authService.userExists(actorId)) {
            throw new CpApiException(
                    HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "Agent principal creator was not found");
        }
        if (name == null || name.isBlank() || templateSnapshot == null || !templateSnapshot.isObject()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_AGENT_PRINCIPAL",
                    "A name and server-resolved template snapshot are required");
        }
        NameFormat.require(name, "name");
        if (!java.util.Objects.equals(templateId, s.lifecycle.optionalText(templateSnapshot, "templateId"))) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TEMPLATE_SNAPSHOT",
                    "Template ID does not match the frozen snapshot");
        }
        JsonNode modelIntent = normalizeModelIntent(defaultModelProvider, defaultModelName, allowedModels);
        Set<GrantIntersectionEvaluator.PermissionAtom> templatePermissions =
                s.cap.parsePermissions(templateSnapshot.get("permissions"));
        Set<GrantIntersectionEvaluator.PermissionAtom> creatorPermissions = s.evaluator.union(
                s.grantRepository.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, actorId));
        List<String> uncoveredCredentialAtoms =
                s.cap.uncoveredCredentialAtoms(templatePermissions, creatorPermissions);
        if (!uncoveredCredentialAtoms.isEmpty()) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CREDENTIAL_ATOMS_NOT_COVERED",
                    "Credential atoms are not covered by the creator's permissions: "
                            + String.join(", ", uncoveredCredentialAtoms));
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> effectivePermissions =
                s.retainCovered(templatePermissions, creatorPermissions);
        ArrayNode grantPermissions = s.cap.toJson(effectivePermissions);
        s.binding.validateGrantableRoles(actorId, roleIds);
        AgentPrincipal principal = new AgentPrincipal();
        principal.setName(name.trim());
        principal.setTemplateId(templateId);
        principal.setTemplateSnapshot(templateSnapshot.deepCopy());
        principal.setCreatedByUserId(actorId.toString());
        principal.setClonedFromPrincipalId(clonedFromPrincipalId);
        principal.setCloneRootPrincipalId(cloneRootPrincipalId);
        principal.setAgentOwnerUserId(resolveAgentOwner(actorId));
        principal.setDefaultModelProvider(defaultModelProvider);
        principal.setDefaultModelName(defaultModelName);
        principal.setAllowedModels(modelIntent);
        principal.setHooks(checkedHooks);
        principal.setOrigin(origin == null || origin.isBlank() ? AgentPrincipal.ORIGIN_USER : origin);
        principal.setPresetId(presetId);
        boolean systemPreset = AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin());
        if (systemPreset != (presetId != null && !presetId.isBlank())) {
            throw new IllegalStateException(
                    "origin=SYSTEM_PRESET and preset_id must be set together");
        }
        AgentPrincipal savedPrincipal = s.agentPrincipalRepository.saveAndFlush(principal);
        calendars.ensurePrincipalDefault("agent", savedPrincipal.getId());
        materializeTemplateDefaultGrants(savedPrincipal, actorId);
        s.requestAdviceProjection(savedPrincipal.getId());
        s.binding.bindInstanceRoles(savedPrincipal.getId(), actorId, roleIds);
        ObjectNode detail = s.objectMapper.createObjectNode();
        detail.put("authorizationAction", authorizationAction == null || authorizationAction.isBlank()
                ? ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS : authorizationAction);
        if (templateId != null) {
            detail.put("templateId", templateId);
        }
        detail.set("permissions", grantPermissions.deepCopy());
        s.auditLogger.recordDurableChange(actorId.toString(), null,
                "agent_principal_created", "agent_principal", savedPrincipal.getId().toString(), detail.toString());
        return savedPrincipal;
    }
    String requireCreationAction(UUID actorId, UUID workspaceContext) {
        if (workspaceContext == null) {
            s.lifecycle.requireUserAction(actorId, ToolFaceRegistry.ACTION_CREATE_OWN_AGENT, "*", null);
            return ToolFaceRegistry.ACTION_CREATE_OWN_AGENT;
        }
        s.lifecycle.requireUserAction(actorId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                workspaceContext.toString(), workspaceContext);
        return ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS;
    }
    private void materializeTemplateDefaultGrants(AgentPrincipal principal, UUID actorId) {
        JsonNode snapshot = principal.getTemplateSnapshot();
        JsonNode declared = snapshot == null ? null : snapshot.get("default_grants");
        if (declared == null || !declared.isArray() || declared.isEmpty()) {
            return;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = s.cap.parsePermissions(declared);
        if (atoms.isEmpty()) {
            return;
        }
        UUID principalId = principal.getId();
        String templateId = s.lifecycle.optionalText(snapshot, "templateId");
        List<AuthorizationGrant> existing = s.grantRepository
                .findBySubjectTypeAndSubjectIdAndSource(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, GrantSources.TEMPLATE);
        Set<String> current = new LinkedHashSet<>();
        Set<AuthorizationGrant> stale = new LinkedHashSet<>();
        for (AuthorizationGrant row : existing) {
            String key = scopeKey(row) + "\u0000" + atomKey(row);
            if (!current.add(key)) {
                continue;
            }
            if (!"instance".equals(row.getScopeType()) || row.getScopeId() != null) {
                stale.add(row);
            }
        }
        Set<String> desired = new LinkedHashSet<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : atoms) {
            desired.add("instance\u0000\u0000" + atom.actionClass() + "\u0000" + atom.resource());
        }
        for (AuthorizationGrant row : existing) {
            String key = scopeKey(row) + "\u0000" + atomKey(row);
            if (!desired.contains(key)) {
                stale.add(row);
            }
        }
        int deleted = stale.size();
        if (deleted > 0) {
            s.grantRepository.deleteAll(stale);
            s.grantRepository.flush();
        }
        int created = 0;
        for (GrantIntersectionEvaluator.PermissionAtom atom : atoms) {
            String key = "instance\u0000\u0000" + atom.actionClass() + "\u0000" + atom.resource();
            if (current.contains(key)) {
                continue;
            }
            AuthorizationGrant grant = new AuthorizationGrant();
            grant.setId(UUID.randomUUID());
            grant.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
            grant.setSubjectId(principalId);
            grant.setGranterType(GrantPrincipalPathResolver.USER);
            grant.setGranterId(actorId);
            grant.setSource(GrantSources.TEMPLATE);
            grant.setRoleName(templateId);
            grant.setTemplateName(templateId);
            grant.setScopeType("instance");
            grant.setScopeId(null);
            grant.setReadState("read");
            grant.setPermissions(s.cap.toJson(java.util.Set.of(atom)));
            s.grantRepository.save(grant);
            created++;
        }
        if (created > 0 || deleted > 0) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("templateId", templateId);
            detail.put("source", GrantSources.TEMPLATE);
            detail.put("created", created);
            detail.put("deleted", deleted);
            detail.set("atoms", s.cap.toJson(atoms));
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_template_default_grants_materialized", "agent_principal",
                    principalId.toString(), detail.toString());
        }
    }
    private static String scopeKey(AuthorizationGrant row) {
        return row.getScopeType() + "\u0000" + (row.getScopeId() == null ? "" : row.getScopeId());
    }
    private static String atomKey(AuthorizationGrant row) {
        JsonNode permissions = row.getPermissions();
        if (permissions == null || !permissions.isArray() || permissions.isEmpty()) {
            return "";
        }
        JsonNode atom = permissions.get(0);
        String resource = atom.path("resource").isTextual() ? atom.path("resource").asText() : "*";
        return atom.path("actionClass").asText("") + "\u0000" + resource;
    }
    UUID currentWorkspaceContext() {
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        String source = TenantContext.getWorkspaceSource();
        if (source == null || "default".equals(source)) {
            return null;
        }
        return s.lifecycle.parseUuid(workspaceId, "INVALID_WORKSPACE_CONTEXT");
    }
    private UUID resolveAgentOwner(UUID actorId) {
        return ownerResolver.resolveForCreation(actorId, currentWorkspaceContext());
    }
    JsonNode normalizeModelIntent(String provider, String model, JsonNode allowedModels) {
        String normalizedProvider = provider == null || provider.isBlank() ? null : provider.trim();
        String normalizedModel = model == null || model.isBlank() ? null : model.trim();
        if ((normalizedProvider == null) != (normalizedModel == null)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_AGENT_PRINCIPAL",
                    "defaultModelProvider and defaultModelName must be set together");
        }
        if (allowedModels == null || allowedModels.isNull()) {
            return null;
        }
        if (!allowedModels.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_AGENT_PRINCIPAL",
                    "allowedModels must be an array of {provider, model}");
        }
        ArrayNode normalized = s.objectMapper.createArrayNode();
        for (JsonNode entry : allowedModels) {
            String entryProvider = s.lifecycle.optionalText(entry, "provider");
            String entryModel = s.lifecycle.optionalText(entry, "model");
            if (entryProvider == null || entryModel == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_AGENT_PRINCIPAL",
                        "Every allowedModels entry needs both provider and model");
            }
            ObjectNode node = s.objectMapper.createObjectNode();
            node.put("provider", entryProvider.trim());
            node.put("model", entryModel.trim());
            normalized.add(node);
        }
        return normalized.isEmpty() ? null : normalized;
    }
    public String resolveSystemInstructionsForRun(String principalId) {
        UUID id = s.lifecycle.parseUuid(principalId, "INVALID_AGENT_PRINCIPAL");
        AgentPrincipal principal = s.agentPrincipalRepository.findById(id)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        JsonNode snapshot = principal.getTemplateSnapshot();
        JsonNode instructions = snapshot == null ? null : snapshot.get("systemPrompt");
        return instructions != null && instructions.isTextual() && !instructions.asText().isBlank()
                ? instructions.asText() : null;
    }
}
