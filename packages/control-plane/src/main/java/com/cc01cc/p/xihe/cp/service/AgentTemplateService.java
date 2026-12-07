package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.config.ConfigDomainSchema;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.core.JacksonException;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentTemplateService {

    private static final Logger logger = LoggerFactory.getLogger(AgentTemplateService.class);
    private static final String DOMAIN = "agent-config";
    /**
     * task-1924: the four system guard template ids. Ownership of system assets follows the
     * template id, not a free-form label, so an admin cannot mint a guard by writing
     * {@code category=system} into an ordinary template.
     */
    private static final Set<String> SYSTEM_GUARD_TEMPLATE_IDS = Set.of(
            "00000000-0000-4000-8000-0000000000c1",
            "00000000-0000-4000-8000-0000000000c2",
            "00000000-0000-4000-8000-0000000000c3",
            "00000000-0000-4000-8000-0000000000c4");
    /**
     * task-873: the pre-MVP config vocabulary. Every one of these names is retired; a submission
     * that still carries one is refused with 400 instead of being silently accepted or rejected by
     * the schema as an unknown key.
     */
    private static final String RETIRED_ROLES_KEY = "roles";
    private static final String RETIRED_TEMPLATE_PRESET_KEY = "roleId";
    /** PLAN-0496 T3.2: per-preset credential atom cap (beyond this, use credential:*). */
    private static final int MAX_CREDENTIAL_ATOMS_PER_PRESET = 64;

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
    private final ConfigService configService;
    private final ConfigDomainSchema schemaValidator;
    private final UserRepository userRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMembershipService memberships;
    private final AuthorizationGrantRepository grantRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;
    private final AuditLogger auditLogger;
    private final CredentialService credentialService;
    private final AuthzContext authzContext;
    private final RequesterAuthority requesterAuthority;

    public AgentTemplateService(AgentTemplateRepository templateRepository,
                                AgentTemplatePresetRepository presetRepository,
                                AgentTemplateCrudService templateCrud,
                                AgentPrincipalRepository agentPrincipalRepository,
                                ConfigService configService,
                                ConfigDomainSchema schemaValidator,
                                UserRepository userRepository,
                                WorkspaceRepository workspaceRepository,
                                WorkspaceMembershipService memberships,
                                AuthorizationGrantRepository grantRepository,
                                GrantIntersectionEvaluator evaluator,
                                ObjectMapper objectMapper,
                                AuditLogger auditLogger,
                                CredentialService credentialService,
                                AuthzContext authzContext,
                                RequesterAuthority requesterAuthority) {
        this.templateRepository = templateRepository;
        this.presetRepository = presetRepository;
        this.templateCrud = templateCrud;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.configService = configService;
        this.schemaValidator = schemaValidator;
        this.userRepository = userRepository;
        this.workspaceRepository = workspaceRepository;
        this.memberships = memberships;
        this.grantRepository = grantRepository;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
        this.auditLogger = auditLogger;
        this.credentialService = credentialService;
        this.authzContext = authzContext;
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
        return new TemplateListView(scope.name(), scope.id(), rows);
    }

    /**
     * task-207 / D-1587: what one {@code agent-config} write did. {@code changedKeys} is the
     * pre-existing return value; {@code removedCount}/{@code removedIds} name the list items the
     * caller omitted and therefore erased. <b>Ids only — prompts never leave the service.</b>
     */
    public record WriteReport(int changedKeys, int removedCount, List<String> removedIds) {}

    @Transactional
    public int putConfigLayer(String actorUserId, String layer, UUID userId, UUID workspaceId,
                              Map<String, String> entries) {
        return putConfigLayerReport(actorUserId, layer, userId, workspaceId, entries).changedKeys();
    }

    /**
     * task-207 / D-1587: the same write, plus a receipt for whole-list replacement.
     *
     * <p>{@code presets} and {@code templates} are whole-list keys: a write replaces the list it
     * names, so every id the caller left out disappears from that layer with no other trace (the
     * {@code config_audit} row for this domain stores only {@code present:<sha256>}). The receipt
     * exists so a caller can say "this removes N" instead of quoting prose nobody sees — the same
     * shape {@code ConfigService.ClearedKey} and {@code ConfigService#cleanupProfiles} already use.</p>
     *
     * <p>It is a receipt, never a gate: nothing here refuses a write. The read happens before the
     * write, while the advisory lock is taken by the write, so a concurrent writer can make the
     * reported count stale; that is acceptable for a report and would not be for an authorization.</p>
     */
    @Transactional
    public WriteReport putConfigLayerReport(String actorUserId, String layer, UUID userId,
                                            UUID workspaceId, Map<String, String> entries) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        User actor = loadActor(actorId);
        requireLayerWrite(actor, layer, userId, workspaceId);
        rejectRetiredKeys(entries);

        Map<String, String> before = configService.layerEntries(layer, DOMAIN, userId, workspaceId);
        Map<String, String> merged = new LinkedHashMap<>(before);
        merged.putAll(entries);
        ConfigScope scope = new ConfigScope(layer, userId, workspaceId);
        ObjectNode parsed = parseLayer(scope, merged);
        validatePresetIds(parsed, layer);
        validateLayerTemplates(parsed, layer);
        requirePresetPermissionsWithinUserGrants(actorId, workspaceId, parsed);

        Map<String, String> changed = changedEntries(before, entries);
        if (!changed.isEmpty()) {
            configService.putLayer(layer, DOMAIN, changed, actorId.toString(), userId, workspaceId);
        }
        // task-1914: the table is the only store new readers see. The legacy document keys above
        // are kept for the existing config route's audit/import compatibility, but every accepted
        // write is mirrored into the table in the same transaction so the two cannot diverge.
        upsertTemplatesFromLayer(layer, scope.userId(), scope.workspaceId(), parsed);
        auditConfigChange(actorId, layer, userId, workspaceId, before, merged, changed.keySet());
        List<String> removedIds = removedListIds(before, entries);
        if (!removedIds.isEmpty()) {
            logger.warn("Agent template write replaces a whole list and drops {} item(s): "
                    + "layer={}, removedIds={}", removedIds.size(), layer, removedIds);
        }
        return new WriteReport(changed.size(), removedIds.size(), removedIds);
    }

    @Transactional
    public ConfigService.ImportReport importConfig(String actorUserId, String jsoncContent) {
        Map<String, String> importedEntries = configService.importDomainEntries(jsoncContent, DOMAIN)
                .orElse(null);
        if (importedEntries == null) {
            return configService.importJsonc(jsoncContent, "instance", null, null);
        }
        rejectRetiredKeys(importedEntries);

        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        User actor = loadActor(actorId);
        requireLayerWrite(actor, "instance", null, null);
        Map<String, String> before = configService.layerEntries("instance", DOMAIN, null, null);
        Map<String, String> merged = new LinkedHashMap<>(before);
        merged.putAll(importedEntries);
        ConfigScope scope = new ConfigScope("instance", null, null);
        ObjectNode parsed = parseLayer(scope, merged);
        validatePresetIds(parsed, "instance");
        validateLayerTemplates(parsed, "instance");
        requirePresetPermissionsWithinUserGrants(actorId, null, parsed);

        Map<String, String> changed = changedEntries(before, importedEntries);
        ConfigService.ImportReport report = configService.importJsonc(
                jsoncContent, "instance", null, null, actorId.toString());
        auditConfigChange(actorId, "instance", null, null, before, merged, changed.keySet());
        return report;
    }

    private User loadActor(UUID actorId) {
        return userRepository.findById(actorId)
                .orElseThrow(() -> new ConfigService.ConfigAccessException("Template writer is unavailable"));
    }

    /**
     * PLAN-0651 M3 T3.1 (A18/A19): the instance template layer is the N2 atom,
     * {@code READ_INSTANCE_CONTENT}, evaluated at instance scope.
     */
    private boolean canReadInstanceContent(UUID actorId) {
        return requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT, null);
    }

    /**
     * PLAN-0651 M3 T3.1 (A20): instance-layer template writes are the N3 atom,
     * {@code WRITE_INSTANCE_CONTENT}, evaluated at instance scope. The existing
     * {@code CREATE_TEMPLATE} check at the end of {@link #requireLayerWrite} is untouched (D51-18).
     */
    private boolean canWriteInstanceContent(UUID actorId) {
        return requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT, null);
    }

    private void requireLayerWrite(User actor, String layer, UUID userId, UUID workspaceId) {
        UUID actorId = actor.getId();
        String actionResource = "*";
        switch (layer) {
            case "instance" -> {
                if (!canWriteInstanceContent(actorId) || userId != null || workspaceId != null) {
                    throw new ConfigService.ConfigAccessException("Instance template write is not allowed");
                }
            }
            case "user" -> {
                if (!actorId.equals(userId) || workspaceId != null) {
                    throw new ConfigService.ConfigAccessException("User template write must target the caller");
                }
            }
            case "workspace" -> {
                if (userId != null || workspaceId == null) {
                    throw new ConfigService.ConfigAccessException("Workspace template scope is invalid");
                }
                requireReadableWorkspace(actorId, workspaceId);
                actionResource = workspaceId.toString();
                requireUserAction(actorId, workspaceId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                        actionResource);
            }
            case "workspace-default" -> {
                // PLAN-0766: the route is gated by the MANAGE_WORKSPACE_DEFAULT_CONFIG atom; the
                // layer itself is one deployment-wide row set (both scope ids stay null).
                if (userId != null || workspaceId != null) {
                    throw new ConfigService.ConfigAccessException(
                            "Workspace-default template scope is invalid");
                }
            }
            default -> throw new ConfigService.ConfigAccessException("Template layer is not writable");
        }
        // task-1914: a workspace-default template is the same shared deployment-wide asset as the
        // config layer, so it keeps that layer's dedicated atom. Requiring CREATE_TEMPLATE here would
        // make the dedicated atom unreachable and let a USER-scope template writer edit the default
        // set every workspace inherits.
        if ("workspace-default".equals(layer)) {
            requireUserAction(actorId, null,
                    ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG, "*");
        } else {
            requireUserAction(actorId, workspaceId, ToolFaceRegistry.ACTION_CREATE_TEMPLATE, actionResource);
        }
    }

    /** The same write gate, expressed as a scope. Kept thin so both routes share one policy. */
    

    

    

    /**
     * task-1914: a template's declared atoms are the ceiling a created principal inherits. They must
     * stay inside the writer's own grants, or a template would become a privilege-escalation path
     * around role binding. Evaluation is per atom, on the writer's user grants, at the scope's
     * workspace when the scope is a workspace.
     */
    

    

    

    

    private void requireUserAction(UUID actorId, UUID workspaceId, String actionClass, String resource) {
        try {
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions = evaluator.union(
                    grantRepository.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, actorId));
            PolicyRequest request = new PolicyRequest("config.agent-config.write", List.of(actionClass),
                    List.of(resource), ToolShape.STRUCTURED, actorId.toString(),
                    workspaceId == null ? null : workspaceId.toString(), null, null, null);
            if (!evaluator.allows(request, List.of(permissions))) {
                throw new ConfigService.ConfigAccessException("Template write grant is required");
            }
        } catch (ConfigService.ConfigAccessException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.error("Agent template grant evaluation failed closed: actor={}, action={}, errorType={}",
                    actorId, actionClass, e.getClass().getSimpleName());
            throw new ConfigService.ConfigAccessException("Template write grant could not be verified");
        }
    }

    /**
     * task-873: refuse the retired config vocabulary before the schema sees it. {@code roles} and
     * {@code roleId} are the old spelling of the same concept; accepting them would keep a second
     * wire vocabulary alive after the MVP rename.
     */
    private void rejectRetiredKeys(Map<String, String> entries) {
        if (entries.containsKey(RETIRED_ROLES_KEY)) {
            throw new IllegalArgumentException(
                    "Agent template config uses the retired key 'roles'; use 'presets'");
        }
        String templates = entries.get("templates");
        if (templates == null || templates.isBlank()) {
            return;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(templates);
        } catch (JacksonException e) {
            return;
        }
        if (parsed == null || !parsed.isArray()) {
            return;
        }
        for (JsonNode template : parsed) {
            if (template.has(RETIRED_TEMPLATE_PRESET_KEY)) {
                throw new IllegalArgumentException(
                        "Agent template entry uses the retired key 'roleId'; use 'presetId'");
            }
        }
    }

    private void requirePresetPermissionsWithinUserGrants(UUID actorId, UUID workspaceId, ObjectNode config) {
        Set<GrantIntersectionEvaluator.PermissionAtom> actorPermissions;
        try {
            actorPermissions = evaluator.union(
                    grantRepository.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, actorId));
        } catch (RuntimeException e) {
            logger.error("Agent template writer grants failed closed: actor={}, errorType={}",
                    actorId, e.getClass().getSimpleName());
            throw new ConfigService.ConfigAccessException("Template writer permissions could not be verified");
        }
        ArrayNode presets = (ArrayNode) config.get("presets");
        for (JsonNode preset : presets) {
            JsonNode presetPermissions = preset.get("permissions");
            if (presetPermissions == null || !presetPermissions.isArray()) {
                throw new IllegalArgumentException("Preset permissions must be an atom array");
            }
            for (JsonNode atom : presetPermissions) {
                JsonNode resourceNode = atom.get("resource");
                if (resourceNode != null && resourceNode.isTextual() && resourceNode.asText().isBlank()) {
                    throw new IllegalArgumentException("Permission resource must not be blank");
                }
            }
            Set<GrantIntersectionEvaluator.PermissionAtom> requested = evaluator.parse(presetPermissions);
            requireCredentialAtomsValid(actorId, workspaceId, requested);
            for (GrantIntersectionEvaluator.PermissionAtom permission : requested) {
                if (ToolFaceRegistry.isCredentialActionClass(permission.actionClass())) {
                    // PLAN-0496 T3.2: credential atoms use the naming-rule ceiling (the
                    // evaluation-request path requires a concrete id and cannot carry '*').
                    if (!coveredBy(permission, actorPermissions)) {
                        logger.warn("Denied Agent preset credential atom beyond writer grants: actor={}, presetId={}",
                                actorId, text(preset, "id"));
                        throw new ConfigService.ConfigAccessException(
                                "Preset permissions must be within the template writer's current grants");
                    }
                    continue;
                }
                PolicyRequest request = new PolicyRequest("config.agent-config.preset", List.of(permission.actionClass()),
                        List.of(permission.resource()), ToolShape.STRUCTURED, actorId.toString(),
                        workspaceId == null ? null : workspaceId.toString(), null, null, null);
                if (!evaluator.allows(request, List.of(actorPermissions))) {
                    logger.warn("Denied Agent preset permission beyond writer grants: actor={}, presetId={}",
                            actorId, text(preset, "id"));
                    throw new ConfigService.ConfigAccessException(
                            "Preset permissions must be within the template writer's current grants");
                }
            }
        }
    }

    /**
     * PLAN-0496 T3.2: credential atoms — canonical resource format, reference existence
     * (0495 {@code existsForOwner}, dangling rejected) and the per-preset atom cap.
     */
    private void requireCredentialAtomsValid(UUID actorId, UUID workspaceId,
            Set<GrantIntersectionEvaluator.PermissionAtom> requested) {
        List<GrantIntersectionEvaluator.PermissionAtom> credentialAtoms = requested.stream()
                .filter(permission -> ToolFaceRegistry.isCredentialActionClass(permission.actionClass()))
                .toList();
        if (credentialAtoms.size() > MAX_CREDENTIAL_ATOMS_PER_PRESET) {
            throw new IllegalArgumentException("A preset may carry at most " + MAX_CREDENTIAL_ATOMS_PER_PRESET
                    + " credential atoms; use credential:* for wide access");
        }
        for (GrantIntersectionEvaluator.PermissionAtom permission : credentialAtoms) {
            if (!ToolFaceRegistry.isCanonicalCredentialResource(permission.resource())) {
                throw new IllegalArgumentException(
                        "credential resource must be credential:* or credential:<uuid>: " + permission.resource());
            }
            if (ToolFaceRegistry.isConcreteCredentialResource(permission.resource())) {
                String credentialId = permission.resource()
                        .substring(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX.length());
                boolean exists = credentialService.existsForOwner("USER", actorId.toString(), credentialId)
                        || (workspaceId != null && credentialService.existsForOwner(
                                "WORKSPACE", workspaceId.toString(), credentialId));
                if (!exists) {
                    throw new ConfigService.ConfigAccessException(
                            "Credential reference does not exist for the writer: " + permission.resource());
                }
            }
        }
    }

    private static boolean coveredBy(GrantIntersectionEvaluator.PermissionAtom candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return ceiling.stream().anyMatch(atom -> atom.actionClass().equals(candidate.actionClass())
                && ToolFaceRegistry.resourceCovers(candidate.actionClass(), atom.resource(),
                        candidate.resource()));
    }

    private void validatePresetIds(ObjectNode config, String layer) {
        Set<String> presetIds = new HashSet<>();
        for (JsonNode preset : (ArrayNode) config.get("presets")) {
            String presetId = text(preset, "id");
            if (presetId == null || !presetIds.add(presetId)) {
                logger.error("Duplicate or missing Agent template preset ID: layer={}", layer);
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Stored Agent template preset IDs are not unique");
            }
        }
    }

    private Map<String, String> changedEntries(Map<String, String> before, Map<String, String> requested) {
        Map<String, String> changed = new LinkedHashMap<>();
        requested.forEach((key, value) -> {
            if (!Objects.equals(before.get(key), value)) {
                changed.put(key, value);
            }
        });
        return changed;
    }

    /** task-207: the whole-list keys of this domain — a write replaces the list it names. */
    private static final List<String> TEMPLATE_LIST_KEYS = List.of("presets", "templates");

    /**
     * task-207: the ids this write is about to erase — {@code before(key) − proposed(key)} for each
     * whole-list key the caller actually sent. A key missing from {@code proposed} was not replaced,
     * so its items cannot disappear through this write.
     */
    private List<String> removedListIds(Map<String, String> before, Map<String, String> proposed) {
        List<String> removed = new ArrayList<>();
        for (String key : TEMPLATE_LIST_KEYS) {
            if (!proposed.containsKey(key)) {
                continue;
            }
            LinkedHashSet<String> oldIds = listIds(before.get(key));
            if (oldIds.isEmpty()) {
                continue;
            }
            oldIds.removeAll(listIds(proposed.get(key)));
            removed.addAll(oldIds);
        }
        return List.copyOf(removed);
    }

    /**
     * task-207: lenient id reader. A value that is not a JSON array of objects with textual ids
     * contributes nothing — {@link #parseLayer} stays the single place that turns malformed stored
     * JSON into a 409, and a receipt must never turn an error into silence.
     */
    private LinkedHashSet<String> listIds(String raw) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return ids;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            logger.debug("Agent template removal scan skipped an unparsable stored value: "
                    + "errorType={}", e.getClass().getSimpleName());
            return ids;
        }
        if (node == null || !node.isArray()) {
            return ids;
        }
        for (JsonNode item : node) {
            JsonNode id = item.get("id");
            if (id != null && id.isTextual() && !id.asText().isBlank()) {
                ids.add(id.asText());
            }
        }
        return ids;
    }

    private void auditConfigChange(UUID actorId, String layer, UUID userId, UUID workspaceId,
                                   Map<String, String> before, Map<String, String> after,
                                   Set<String> changedKeys) {
        ArrayNode keys = objectMapper.createArrayNode();
        changedKeys.stream().sorted().forEach(keys::add);
        ObjectNode details = objectMapper.createObjectNode();
        details.put("authorizationAction", ToolFaceRegistry.ACTION_CREATE_TEMPLATE);
        details.put("layer", layer);
        details.set("changedKeys", keys);
        details.set("permissionDiff", presetPermissionDiff(before, after, layer, userId, workspaceId));
        String scopeId = switch (layer) {
            case "instance" -> "instance";
            case "workspace-default" -> "workspace-default";
            case "user" -> userId.toString();
            case "workspace" -> workspaceId.toString();
            default -> throw new IllegalArgumentException("Unknown config layer: " + layer);
        };
        auditLogger.recordDurableChange(actorId.toString(),
                workspaceId == null ? null : workspaceId.toString(),
                "agent_template_config_updated", "agent_template_config", scopeId, details.toString());

        Map<String, JsonNode> oldTemplates = templateIndex(before, layer, userId, workspaceId);
        Map<String, JsonNode> newTemplates = templateIndex(after, layer, userId, workspaceId);
        for (Map.Entry<String, JsonNode> entry : newTemplates.entrySet()) {
            JsonNode oldTemplate = oldTemplates.get(entry.getKey());
            if (oldTemplate != null && oldTemplate.equals(entry.getValue())) {
                continue;
            }
            String action = oldTemplate == null ? "agent_template_created" : "agent_template_updated";
            JsonNode preset = findPreset(after, layer, userId, workspaceId, text(entry.getValue(), "presetId"));
            ObjectNode templateDetails = objectMapper.createObjectNode();
            templateDetails.put("authorizationAction", ToolFaceRegistry.ACTION_CREATE_TEMPLATE);
            templateDetails.put("layer", layer);
            templateDetails.set("changedKeys", keys.deepCopy());
            templateDetails.put("templateId", entry.getKey());
            templateDetails.put("presetId", text(entry.getValue(), "presetId"));
            if (preset != null) {
                templateDetails.set("permissionDiff", preset.path("permissions").deepCopy());
            }
            auditLogger.recordDurableChange(actorId.toString(),
                    workspaceId == null ? null : workspaceId.toString(),
                    action, "agent_template", entry.getKey(), templateDetails.toString());
        }
        for (String templateId : oldTemplates.keySet()) {
            if (!newTemplates.containsKey(templateId)) {
                ObjectNode deleted = objectMapper.createObjectNode();
                deleted.put("authorizationAction", ToolFaceRegistry.ACTION_CREATE_TEMPLATE);
                deleted.put("layer", layer);
                deleted.set("changedKeys", keys.deepCopy());
                deleted.put("templateId", templateId);
                auditLogger.recordDurableChange(actorId.toString(),
                        workspaceId == null ? null : workspaceId.toString(),
                        "agent_template_deleted", "agent_template", templateId, deleted.toString());
            }
        }
    }

    private ArrayNode presetPermissionDiff(Map<String, String> before, Map<String, String> after,
                                           String layer, UUID userId, UUID workspaceId) {
        Map<String, JsonNode> oldPresets = presetIndex(before, layer, userId, workspaceId);
        Map<String, JsonNode> newPresets = presetIndex(after, layer, userId, workspaceId);
        Set<String> presetIds = new HashSet<>(oldPresets.keySet());
        presetIds.addAll(newPresets.keySet());
        ArrayNode differences = objectMapper.createArrayNode();
        presetIds.stream().sorted().forEach(presetId -> {
            JsonNode oldPreset = oldPresets.get(presetId);
            JsonNode newPreset = newPresets.get(presetId);
            JsonNode oldPermissions = oldPreset == null ? null : oldPreset.get("permissions");
            JsonNode newPermissions = newPreset == null ? null : newPreset.get("permissions");
            if (!Objects.equals(oldPermissions, newPermissions)) {
                ObjectNode diff = differences.addObject();
                diff.put("presetId", presetId);
                if (oldPermissions == null) {
                    diff.putNull("before");
                } else {
                    diff.set("before", oldPermissions.deepCopy());
                }
                if (newPermissions == null) {
                    diff.putNull("after");
                } else {
                    diff.set("after", newPermissions.deepCopy());
                }
            }
        });
        return differences;
    }

    private Map<String, JsonNode> presetIndex(Map<String, String> entries, String layer,
                                              UUID userId, UUID workspaceId) {
        try {
            ObjectNode config = parseLayer(new ConfigScope(layer, userId, workspaceId), entries);
            Map<String, JsonNode> result = new LinkedHashMap<>();
            for (JsonNode preset : (ArrayNode) config.get("presets")) {
                result.put(text(preset, "id"), preset);
            }
            return result;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private Map<String, JsonNode> templateIndex(Map<String, String> entries, String layer,
                                                UUID userId, UUID workspaceId) {
        try {
            ObjectNode config = parseLayer(new ConfigScope(layer, userId, workspaceId), entries);
            ArrayNode templates = validateLayerTemplates(config, layer);
            Map<String, JsonNode> result = new LinkedHashMap<>();
            for (JsonNode template : templates) {
                result.put(text(template, "id"), template);
            }
            return result;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private JsonNode findPreset(Map<String, String> entries, String layer,
                                UUID userId, UUID workspaceId, String presetId) {
        if (presetId == null) {
            return null;
        }
        try {
            ObjectNode config = parseLayer(new ConfigScope(layer, userId, workspaceId), entries);
            for (JsonNode preset : (ArrayNode) config.get("presets")) {
                if (presetId.equals(text(preset, "id"))) {
                    return preset;
                }
            }
        } catch (RuntimeException e) {
            logger.error("Unable to resolve Agent template preset for audit: layer={}, presetId={}, errorType={}",
                    layer, presetId, e.getClass().getSimpleName());
        }
        return null;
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

    /** Raw single-layer load with the same fail-closed schema validation as resolveForCreation. */
    private ObjectNode loadLayerConfig(ConfigScope scope) {
        Map<String, String> entries = configService.layerEntries(
                scope.layer(), DOMAIN, scope.userId(), scope.workspaceId());
        if (entries.isEmpty()) {
            return null;
        }
        return parseLayer(scope, entries);
    }

    /** Validates the layer's templates[] entries without merging or picking another layer. */
    private ArrayNode validateLayerTemplates(ObjectNode config, String layer) {
        ArrayNode templates = (ArrayNode) config.get("templates");
        ArrayNode presets = (ArrayNode) config.get("presets");
        Set<String> seenTemplateIds = new HashSet<>();
        for (JsonNode template : templates) {
            String templateId = text(template, "id");
            if (!seenTemplateIds.add(templateId)) {
                logger.error("Duplicate Agent template ID in config scope: layer={}", layer);
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Stored Agent template IDs are not unique");
            }
            String presetId = text(template, "presetId");
            parseUuid(presetId, "INVALID_TEMPLATE_PRESET_ID");
            int presetMatches = 0;
            for (JsonNode preset : presets) {
                if (presetId.equals(text(preset, "id"))) {
                    presetMatches++;
                }
            }
            if (presetMatches == 0) {
                logger.error("Missing Agent template preset reference: layer={}, presetId={}", layer, presetId);
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Template preset reference is missing from its config layer");
            }
            if (presetMatches > 1) {
                logger.error("Duplicate Agent template preset ID in config scope: layer={}, presetId={}",
                        layer, presetId);
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Template preset ID is not unique in its config layer");
            }
            JsonNode hooks = template.get("hooks");
            if (hooks != null && !hooks.isNull()) {
                HookAdvisorRegistry.validateSubscriptions(hooks);
            }
            if (text(template, "category") != null && !SYSTEM_GUARD_TEMPLATE_IDS.contains(templateId)) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Only a seeded system template may declare a category");
            }
            if (text(template, "template_kind") != null && !SYSTEM_GUARD_TEMPLATE_IDS.contains(templateId)) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Only a seeded system template may declare template_kind");
            }
            JsonNode defaultGrants = template.get("default_grants");
            if (defaultGrants != null) {
                requireGrantArray(defaultGrants);
            }
            JsonNode subscriptions = template.get("trigger_subscriptions");
            if (subscriptions != null) {
                validateTriggerSubscriptions(subscriptions);
            }
        }
        return templates.deepCopy();
    }

    private void requireGrantArray(JsonNode grants) {
        if (!grants.isArray()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                    "default_grants must be an array of {actionClass, resource?}");
        }
        for (JsonNode atom : grants) {
            if (!atom.isObject()) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "each default_grants entry must be an object");
            }
            String actionClass = text(atom, "actionClass");
            if (actionClass == null || actionClass.isBlank()) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "default_grants[].actionClass must be a non-empty string");
            }
            String resource = text(atom, "resource");
            if (resource != null && resource.isBlank()) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "default_grants[].resource must be non-blank when present");
            }
        }
    }

    /**
     * task-1924: validation only. `trigger_subscriptions` is the readable projection of the
     * template's hooks; the execution source stays the frozen hooks document plus the durable
     * subscription table. Each projection entry must name one closed event and an action pair the
     * 1911 matrix allows, otherwise a template could advertise a subscription it can never project.
     */
    private void validateTriggerSubscriptions(JsonNode subscriptions) {
        if (!subscriptions.isArray()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                    "trigger_subscriptions must be an array");
        }
        for (JsonNode entry : subscriptions) {
            if (!entry.isObject()) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "each trigger_subscriptions entry must be an object");
            }
            String eventName = text(entry, "eventType");
            String handlerName = text(entry, "handlerKind");
            String actionName = text(entry, "actionKind");
            String advisorKind = text(entry, "advisorKind");
            try {
                TriggerTypes.EventType eventType = TriggerTypes.EventType.fromWire(eventName);
                TriggerTypes.HandlerKind handlerKind = TriggerTypes.HandlerKind.fromWire(handlerName);
                TriggerTypes.ActionKind actionKind = TriggerTypes.ActionKind.fromWire(actionName);
                requireMatrixCompatible(eventType, handlerKind, actionKind);
                if (advisorKind != null && (advisorKind.isBlank() || advisorKind.length() > 64)) {
                    throw new IllegalArgumentException("advisorKind must be non-blank and <=64 chars");
                }
            } catch (IllegalArgumentException | NullPointerException invalid) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "trigger_subscriptions entry is not a valid closed-vocabulary subscription",
                        invalid);
            }
        }
    }

    private static void requireMatrixCompatible(TriggerTypes.EventType eventType,
                                                TriggerTypes.HandlerKind handlerKind,
                                                TriggerTypes.ActionKind actionKind) {
        if (handlerKind != TriggerTypes.requiredHandler(actionKind)
                || !TriggerTypes.actionAllowed(actionKind, eventType)) {
            throw new IllegalArgumentException(
                    "handlerKind/actionKind is not allowed for " + eventType.wireName());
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
     * task-1914: mirror one accepted legacy document write into the table, in the same transaction.
     * Presets are upserted first so the template's FK-equivalent reference always resolves. Rows the
     * caller removed from the document are archived rather than deleted (a principal may already
     * hold a frozen snapshot that names them).
     */
    private void upsertTemplatesFromLayer(String layer, UUID userId, UUID workspaceId, ObjectNode config) {
        String scope = layer;
        UUID scopeId = "user".equals(layer) ? userId : "workspace".equals(layer) ? workspaceId : null;
        Set<UUID> liveIds = new HashSet<>();
        ArrayNode presetsNode = (ArrayNode) config.get("presets");
        for (JsonNode preset : presetsNode) {
            UUID presetId = parseUuid(text(preset, "id"), "INVALID_TEMPLATE_PRESET_ID");
            AgentTemplatePreset row = (scopeId == null
                    ? presetRepository.findByScopeAndScopeIdIsNullAndPresetId(scope, presetId)
                    : presetRepository.findByScopeAndScopeIdAndPresetId(scope, scopeId, presetId))
                    .orElseGet(AgentTemplatePreset::new);
            row.setScope(scope);
            row.setScopeId(scopeId);
            row.setPresetId(presetId);
            row.setName(text(preset, "name"));
            JsonNode permissions = preset.get("permissions");
            row.setPermissions(permissions == null ? objectMapper.createArrayNode() : permissions.deepCopy());
            presetRepository.save(row);
        }
        for (JsonNode template : ((ArrayNode) config.get("templates"))) {
            UUID templateId = parseUuid(text(template, "id"), "INVALID_TEMPLATE_ID");
            UUID presetId = parseUuid(text(template, "presetId"), "INVALID_TEMPLATE_PRESET_ID");
            if ((scopeId == null
                    ? presetRepository.findByScopeAndScopeIdIsNullAndPresetId(scope, presetId)
                    : presetRepository.findByScopeAndScopeIdAndPresetId(scope, scopeId, presetId))
                    .isEmpty()) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Template preset reference is missing from its scope");
            }
            AgentTemplate row = templateRepository.findById(templateId).orElseGet(AgentTemplate::new);
            row.setId(templateId);
            row.setScope(scope);
            row.setScopeId(scopeId);
            row.setName(text(template, "name"));
            row.setDescription(text(template, "description"));
            row.setSystemPrompt(text(template, "systemPrompt"));
            row.setToolMode(text(template, "toolMode"));
            row.setPresetId(presetId);
            ObjectNode modelIntent = objectMapper.createObjectNode();
            String provider = text(template, "provider");
            String model = text(template, "model");
            if (provider != null) {
                modelIntent.put("provider", provider);
            }
            if (model != null) {
                modelIntent.put("model", model);
            }
            row.setModelIntent(modelIntent.isEmpty() ? null : modelIntent);
            if (SYSTEM_GUARD_TEMPLATE_IDS.contains(templateId.toString())) {
                row.setCategory(AgentTemplate.CATEGORY_SYSTEM);
                row.setTemplateKind(text(template, "template_kind"));
                row.setEnabled(template.path("enabled").asBoolean(false));
                JsonNode grants = template.get("default_grants");
                row.setDefaultGrants(grants == null ? objectMapper.createArrayNode() : grants.deepCopy());
                JsonNode subscriptions = template.get("trigger_subscriptions");
                row.setTriggerSubscriptions(subscriptions == null ? null : subscriptions.deepCopy());
            }
            JsonNode hooks = template.get("hooks");
            row.setHooks(hooks == null || hooks.isNull() ? null : hooks.deepCopy());
            row.setStatus(AgentTemplate.STATUS_ACTIVE);
            templateRepository.save(row);
            liveIds.add(templateId);
        }
        for (AgentTemplate existing : listTemplates(new AgentTemplateScope(scope, scopeId))) {
            if (!liveIds.contains(existing.getId()) && AgentTemplate.STATUS_ACTIVE.equals(existing.getStatus())) {
                existing.setStatus(AgentTemplate.STATUS_ARCHIVED);
                templateRepository.save(existing);
            }
        }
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

    private ObjectNode parseLayer(ConfigScope scope, Map<String, String> entries) {
        ObjectNode config = objectMapper.createObjectNode();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String raw = entry.getValue();
            String trimmed = raw == null ? "" : raw.trim();
            try {
                JsonNode value = trimmed.startsWith("{") || trimmed.startsWith("[")
                        ? objectMapper.readTree(trimmed) : objectMapper.getNodeFactory().textNode(raw);
                config.set(entry.getKey(), value);
            } catch (JacksonException e) {
                logger.error("Invalid stored Agent template config JSON: layer={}, key={}, errorType={}",
                        scope.layer(), entry.getKey(), e.getClass().getSimpleName());
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                        "Stored Agent template configuration is invalid", e);
            }
        }
        if (!config.has("presets")) {
            config.putArray("presets");
        }
        if (!config.has("templates")) {
            config.putArray("templates");
        }
        List<String> errors = schemaValidator.validate(DOMAIN, config);
        if (!errors.isEmpty()) {
            logger.error("Stored Agent template config failed schema validation: layer={}, errorCount={}",
                    scope.layer(), errors.size());
            // PLAN-0496 T3.2: surface the first schema errors so format rejections are explicit.
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                    "Stored Agent template configuration is invalid: "
                            + String.join("; ", errors.subList(0, Math.min(3, errors.size()))));
        }
        return config;
    }

    private String findTemplate(ObjectNode config, String templateId, String layer) {
        ArrayNode templates = (ArrayNode) config.get("templates");
        String matchedId = null;
        for (JsonNode template : templates) {
            String id = text(template, "id");
            if (templateId.equals(id)) {
                if (matchedId != null) {
                    logger.error("Duplicate Agent template ID in config scope: layer={}", layer);
                    throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                            "Stored Agent template IDs are not unique");
                }
                matchedId = id;
            }
        }
        return matchedId;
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

    private record ConfigScope(String layer, UUID userId, UUID workspaceId) {}
}


