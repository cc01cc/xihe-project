package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Objects;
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

    PrincipalCreationSupport(AgentPrincipalService s) {
        this.s = s;
    }

    public AgentPrincipal createPrincipalFromTemplate(String actorUserId, String name, String templateId,
                                                      String defaultModelProvider,
                                                      String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                                                      String origin, String presetId,
                                                      List<UUID> roleIds) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        UUID workspaceContext = currentWorkspaceContext();
        // PLAN-0750 M1 (G1/G2): the gate reports the atom it authorized with, so the durable audit
        // names the real source instead of a hard-coded workspace-administration action.
        String authorizationAction = requireCreationAction(actorId, workspaceContext);
        AgentTemplateService.ResolvedTemplate resolved = s.agentTemplateService.resolveForCreation(
                actorUserId, null, templateId);
        String resolvedTemplateId = s.lifecycle.optionalText(resolved.snapshot(), "templateId");
        // PLAN-0625 task-92 (D25-09): the builtin preset template is what makes a row a preset guard
        // (origin + preset_id), and the template's own hooks document is the DEFAULT subscription.
        boolean builtinPreset = "instance".equals(resolved.sourceLayer())
                && AgentPrincipal.BUILTIN_GUARD_PRESET_TEMPLATE_ID.equals(resolvedTemplateId);
        // task-173 (V170, user ruling 40C; Lead ruling on the contradictory case): the USER door
        // refuses the builtin preset outright. V170 pins "origin = SYSTEM_PRESET => ownership =
        // INSTANCE" as a one-way CHECK, so a user-door row built from that template is necessarily an
        // INSTANCE asset — i.e. a row its own creator could never edit again. Writing it and then
        // answering 409/403 on the next edit would be the "200 now, forbidden later" shape the ruling
        // forbids, so the refusal happens BEFORE any write, with its own code and no row created. The
        // instance door (createInstancePrincipal) builds preset guards, as it always has.
        if (builtinPreset) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRESET_INSTANCE_ONLY",
                    "The builtin guard preset can only be instantiated through"
                            + " /api/v1/instance/agent-principals (its rows are instance-owned)");
        }
        JsonNode templateHooks = resolved.snapshot().path("hooks");
        JsonNode effectiveHooks = hooks != null ? hooks
                : (templateHooks.isMissingNode() || templateHooks.isNull()) ? null : templateHooks.deepCopy();
        return createPrincipal(actorUserId, name, resolvedTemplateId, resolved.snapshot(),
                defaultModelProvider, defaultModelName, allowedModels, effectiveHooks,
                origin == null || origin.isBlank() ? AgentPrincipal.ORIGIN_USER : origin,
                presetId, roleIds, authorizationAction, AgentPrincipal.OWNERSHIP_USER);
    }

    public AgentPrincipal createInstancePrincipal(String actorUserId, String name, String templateId,
                                                  String defaultModelProvider, String defaultModelName,
                                                  JsonNode allowedModels, JsonNode hooks, List<UUID> roleIds) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        // N1 at instance scope (null workspace selects exactly the instance-scope grant rows).
        s.lifecycle.requireUserAction(actorId, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, "*", null);
        AgentTemplateService.ResolvedTemplate resolved = s.agentTemplateService.resolveForCreation(
                actorUserId, null, templateId);
        String resolvedTemplateId = s.lifecycle.optionalText(resolved.snapshot(), "templateId");
        boolean builtinPreset = "instance".equals(resolved.sourceLayer())
                && AgentPrincipal.BUILTIN_GUARD_PRESET_TEMPLATE_ID.equals(resolvedTemplateId);
        JsonNode templateHooks = resolved.snapshot().path("hooks");
        JsonNode effectiveHooks = hooks != null ? hooks
                : (templateHooks.isMissingNode() || templateHooks.isNull()) ? null : templateHooks.deepCopy();
        return createPrincipal(actorUserId, name, resolvedTemplateId, resolved.snapshot(),
                defaultModelProvider, defaultModelName, allowedModels, effectiveHooks,
                builtinPreset ? AgentPrincipal.ORIGIN_SYSTEM_PRESET : AgentPrincipal.ORIGIN_USER,
                builtinPreset ? resolvedTemplateId : null, roleIds,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
                // task-173 (V170): THIS door is what makes a platform agent. Without this argument the
                // row would be indistinguishable from a user's own agent again (D-1540 ②).
                AgentPrincipal.OWNERSHIP_INSTANCE);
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
        // task-173 (V170): every pre-existing caller is the user door (or a server-internal create), so
        // the legacy signature keeps meaning "USER-owned". The instance door has to name INSTANCE
        // explicitly — that is the point of D-1540 ②: a forgotten assignment must be a compile-time
        // decision, never a silent default (V170's column has no DEFAULT for the same reason).
        return createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider,
                defaultModelName, allowedModels, hooks, origin, presetId, roleIds, authorizationAction,
                AgentPrincipal.OWNERSHIP_USER);
    }

    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId,
                                          JsonNode templateSnapshot,
                                          String defaultModelProvider, String defaultModelName,
                                          JsonNode allowedModels, JsonNode hooks,
                                          String origin, String presetId, List<UUID> roleIds,
                                          String authorizationAction, String ownership) {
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
        principal.setDefaultModelProvider(defaultModelProvider);
        principal.setDefaultModelName(defaultModelName);
        principal.setAllowedModels(modelIntent);
        // PLAN-0625 M2: the runtime subscription surface (templates stay the declaration source).
        principal.setHooks(checkedHooks);
        // PLAN-0625 task-92: template provenance — the builtin preset template makes the row a
        // preset guard (SYSTEM_PRESET + preset_id); everything else stays a USER principal.
        principal.setOrigin(origin == null || origin.isBlank() ? AgentPrincipal.ORIGIN_USER : origin);
        principal.setPresetId(presetId);
        // task-173 (V170 / D-1540 ②): the ownership is passed in, never defaulted. A preset principal is
        // always an instance asset (V170's ck_agent_principals_ownership_preset CHECK enforces the same
        // rule in the database); everything else follows the door that created it.
        if (!AgentPrincipal.OWNERSHIP_USER.equals(ownership)
                && !AgentPrincipal.OWNERSHIP_INSTANCE.equals(ownership)) {
            throw new IllegalStateException(
                    "ownership must be USER or INSTANCE, got: " + ownership);
        }
        // Fail closed on the cross axis before the database has to: V170's
        // ck_agent_principals_ownership_preset refuses SYSTEM_PRESET on a USER-owned row, and a raw
        // constraint violation would surface as a 500. No caller can legitimately reach this (the user
        // door refuses the builtin preset outright; the instance door passes INSTANCE), so it is a
        // programming error, not a wire error.
        if (AgentPrincipal.OWNERSHIP_USER.equals(ownership)
                && AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new IllegalStateException(
                    "a preset guard (origin=SYSTEM_PRESET) must be INSTANCE-owned");
        }
        principal.setOwnership(ownership);
        AgentPrincipal savedPrincipal = s.agentPrincipalRepository.saveAndFlush(principal);

        // PLAN-0629 (user ruling 2026-11-04, option A): the frozen ceiling is retired. Permissions of
        // an agent principal come from bound roles only — "the creator's rights at creation time" is
        // exactly the ownership coupling the ruling removed. The old `createAgentPrincipalGrant`
        // snapshot write is intentionally gone; rows already in the database are left untouched
        // (deprecated, kept for rollback) and evaluation falls back to them only while a subject has
        // no `source='assigned'` rows yet.
        //
        // Accepted risk, on purpose: if the creator is demoted later, roles they granted keep working.
        // That is the point of the ruling — a role is an independent object; to revoke, edit the role
        // or unbind it. Do not "fix" this by re-checking the creator later: that would reintroduce
        // the ownership coupling. The one-time authority check happened above (the action atom that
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
