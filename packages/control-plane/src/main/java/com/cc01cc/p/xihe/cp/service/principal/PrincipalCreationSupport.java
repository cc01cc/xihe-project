package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.service.principal.AgentOwnerResolver;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * PrincipalCreationSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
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
        // task-1907/D25-09: the retired approval-guard preset no longer grants provenance through
        // this path. The template's own hooks document is still the DEFAULT subscription, but a row
        // is no longer a preset guard just because it resolved to the old builtin template id: that
        // template is deleted (V271), so the dead branch would only resurrect SYSTEM_PRESET
        // provenance for a template nobody can subscribe to. Origin and preset id come from the
        // caller; task-1924 seeds the four replacement system templates with their own provenance.
        UUID workspaceContext = currentWorkspaceContext();
        // PLAN-0750 M1 (G1/G2): the gate reports the atom it authorized with, so the durable audit
        // names the real source instead of a hard-coded workspace-administration action.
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

    /**
     * task-1914: clone provenance is carried as two nullable ids. They are written in the same
     * insert as the principal so a clone can never appear without the chain it came from.
     */
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot,
                                          String defaultModelProvider, String defaultModelName,
                                          JsonNode allowedModels, JsonNode hooks,
                                          String origin, String presetId, List<UUID> roleIds,
                                          String authorizationAction,
                                          UUID clonedFromPrincipalId, UUID cloneRootPrincipalId) {
        // D-180 锁序：instance mutex 是第一把锁（GrantPresetAdmin/BindingAdmin 同协议），之后才
        // ①锁角色行（validateGrantableRoles，稳定序）②写主体/绑定/用户。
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
        // 用户 2026-11-03 裁定：主体名只允许 字母/汉字/数字 且不得数字开头、不得含空格与符号。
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
        // PLAN-0496 #2: credential atoms are reported explicitly instead of being
        // silently narrowed (422 lists the uncovered ids); other atoms keep narrowing.
        List<String> uncoveredCredentialAtoms =
                s.cap.uncoveredCredentialAtoms(templatePermissions, creatorPermissions);
        if (!uncoveredCredentialAtoms.isEmpty()) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CREDENTIAL_ATOMS_NOT_COVERED",
                    "Credential atoms are not covered by the creator's permissions: "
                            + String.join(", ", uncoveredCredentialAtoms));
        }
        // LEGACY-ONLY（2026-11-04 裁定「role 行是唯一权威源」）：这里算出的 template 交集**不再落库**
        // —— createAgentPrincipalGrant 的 snapshot 写在 PLAN-0629 已删除，老库残留的
        // template/agent_default 行只在"主体还没有 source='assigned' 行"时作为回退被求值
        // （task-933 / R39 把物化行的写值从 preset 改为 assigned）。
        // 新增能力请走角色原子；反向契约见
        // AgentPrincipalCredentialBoundaryTest#legacySnapshotAtomDoesNotAuthorizeAWorkspaceCap。
        Set<GrantIntersectionEvaluator.PermissionAtom> effectivePermissions =
                s.retainCovered(templatePermissions, creatorPermissions);
        ArrayNode grantPermissions = s.cap.toJson(effectivePermissions);

        // PLAN-0629 task-12: the one-time grant check for exactly the roles the caller asked for.
        // It runs before any row is written, so a refusal leaves no half-created principal.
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
        // PLAN-0625 M2: the runtime subscription surface (templates stay the declaration source).
        principal.setHooks(checkedHooks);
        // PLAN-0625 task-92: template provenance — the builtin preset template makes the row a
        // preset guard (SYSTEM_PRESET + preset_id); everything else stays a USER principal.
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

        // PLAN-0629 (user ruling 2026-11-04, option A): the frozen ceiling is retired. Permissions of
        // an agent principal come from bound roles only — "the creator's rights at creation time" is
        // exactly the creator coupling the ruling removed. The old `createAgentPrincipalGrant`
        // snapshot write is intentionally gone; rows already in the database are left untouched
        // (deprecated, kept for rollback) and evaluation falls back to them only while a subject has
        // no `source='assigned'` rows yet.
        //
        // Accepted risk, on purpose: if the creator is demoted later, roles they granted keep working.
        // That is the point of the ruling — a role is an independent object; to revoke, edit the role
        // or unbind it. Do not "fix" this by re-checking the creator later: that would reintroduce
        // the creator coupling. The one-time authority check happened above (the action atom that
        // authorized this create), and it is the only creator-scoped check.
        s.binding.bindInstanceRoles(savedPrincipal.getId(), actorId, roleIds);

        ObjectNode detail = s.objectMapper.createObjectNode();
        // PLAN-0750 M1 (G1/G2): the audit names the atom that actually authorized this create.
        // Hard-coding the workspace action would record a user-level create as an administrator
        // action — a security-relevant misattribution, not a wording problem.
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

    /**
     * task-1924: a system guard template declares its capability in {@code default_grants}. The
     * declaration must reach the one evaluation store, or the field is dead metadata. It is
     * materialized as ordinary {@code source='template'} rows — an existing evaluation source, so
     * no second policy path is introduced.
     *
     * <p>Scope is instance-level: {@code findScopedGrants} always reads instance rows for any
     * workspace request, so one row is visible to every workspace this guard is later bound to
     * without a second write. The write is idempotent per atom and replaces only rows this path
     * owns ({@code source='template'}); assigned/credential/spawn rows are never touched.</p>
     *
     * <p>Fail closed on an invalid atom: a malformed seed must refuse the create, never silently
     * produce a guard without its declared capability.</p>
     */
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
                // duplicate rows of the same atom are not a state the writer produced; keep the
                // first, refuse to silently delete a row another writer owns.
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
