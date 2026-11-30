package com.cc01cc.p.xihe.cp.service;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
/**
 * Lifecycle writes for stable Agent principals and Workspace-local permission caps.
 *
 * <p>PLAN-0470 #22: User/Workspace identity reads go through the Auth and
 * Workspace narrow entries; the agent-principal default grant write is owned
 * by Policy ({@link GrantDefaultService#createAgentPrincipalGrant}). Direct
 * User/Workspace/Grant-repository access (not the retired workspace_users table, dropped by V89) is limited to this
 * service's own AgentPrincipal/WorkspaceAgent tables plus the Policy grant
 * <em>reads</em> used for permission ceilings (reads stay until a dedicated
 * Policy query seam is approved).
 */
@Service
public class AgentPrincipalService {
    /**
     * PLAN-0629 (user ruling 2026-11-04): the default preset an agent principal is bound to when a
     * workspace binding is created without an explicit preset set. task-859 moved the value into
     * {@link SystemGrantPresetCatalog} (the seed catalog is the truth for default grants); this is
     * only the local name for that catalog constant.
     */
    static final String DEFAULT_AGENT_WORKSPACE_ROLE =
            SystemGrantPresetCatalog.DEFAULT_AGENT_WORKSPACE_PRESET;
    /** D-174 (AGENT_USER seed): the instance role a fresh principal is bound to (no frozen ceiling). */
    static final String DEFAULT_AGENT_INSTANCE_ROLE = "AGENT_USER";
    final AgentPrincipalRepository agentPrincipalRepository;
    final AuthorizationGrantRepository grantRepository;
    final AuthService authService;
    final WorkspaceService workspaceService;
    final GrantDefaultService grantDefaultService;
    final WorkspaceAgentRepository workspaceAgentRepository;
    final GrantIntersectionEvaluator evaluator;
    final AuditLogger auditLogger;
    final ObjectMapper objectMapper;
    final AgentTemplateService agentTemplateService;
    final AuthzContext authzContext;
    /** PLAN-0651 T1.4 (A21/A22): the instance-administrator bypass is an action atom (N1). */
    final RequesterAuthority requesterAuthority;
    /** D-180: the structural default workspace binding passes the grant-side subset guard. */
    final com.cc01cc.p.xihe.cp.policy.GrantabilityGuard grantability;
    /** D-180 锁序：instance mutex → role 行（稳定序）→ 主体/绑定/用户（GrantPresetAdmin 同协议）。 */
    final com.cc01cc.p.xihe.cp.repository.InstanceOwnerRepository owners;
    /** PLAN-0629: roles are the permission source, so bindings and materialization live here. */
    final GrantPresetBindingRepository roleBindingRepository;
    final GrantPresetRepository roleRepository;
    final GrantPresetAtomRepository rolePermissionRepository;
    final PresetGrantMaterializer roleMaterializer;
    /** PLAN-0773 M2-8b: the subject's org-unit governance grants join every evaluation read. */
    final com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants;
    final PrincipalCreationSupport creation;
    final PrincipalCapSupport cap;
    final PrincipalBindingSupport binding;
    final PrincipalLifecycleSupport lifecycle;
    final PrincipalSettingsSupport settings;
    final PrincipalReadSupport reads;
    public AgentPrincipalService(AgentPrincipalRepository agentPrincipalRepository,
                                 AuthorizationGrantRepository grantRepository,
                                 AuthService authService,
                                 WorkspaceService workspaceService,
                                 GrantDefaultService grantDefaultService,
                                 WorkspaceAgentRepository workspaceAgentRepository,
                                 GrantIntersectionEvaluator evaluator,
                                 AuditLogger auditLogger,
                                 ObjectMapper objectMapper,
                                 AgentTemplateService agentTemplateService,
                                 AuthzContext authzContext,
                                 GrantPresetBindingRepository roleBindingRepository,
                                 GrantPresetRepository roleRepository,
                                 GrantPresetAtomRepository rolePermissionRepository,
                                 PresetGrantMaterializer roleMaterializer,
                                 RequesterAuthority requesterAuthority,
                                 com.cc01cc.p.xihe.cp.policy.GrantabilityGuard grantability,
                                 com.cc01cc.p.xihe.cp.repository.InstanceOwnerRepository owners,
                                 com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants) {
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.grantRepository = grantRepository;
        this.authService = authService;
        this.workspaceService = workspaceService;
        this.grantDefaultService = grantDefaultService;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.evaluator = evaluator;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.agentTemplateService = agentTemplateService;
        this.authzContext = authzContext;
        this.roleBindingRepository = roleBindingRepository;
        this.roleRepository = roleRepository;
        this.rolePermissionRepository = rolePermissionRepository;
        this.roleMaterializer = roleMaterializer;
        this.orgUnitGrants = orgUnitGrants;
        this.requesterAuthority = requesterAuthority;
        this.grantability = grantability;
        this.owners = owners;
        this.creation = new PrincipalCreationSupport(this);
        this.cap = new PrincipalCapSupport(this);
        this.binding = new PrincipalBindingSupport(this);
        this.lifecycle = new PrincipalLifecycleSupport(this);
        this.settings = new PrincipalSettingsSupport(this);
        this.reads = new PrincipalReadSupport(this);
    }
/** task-1266: thin delegates to the split clusters; behavior and signatures are unchanged. */
    @Transactional
    public AgentPrincipal createPrincipalFromTemplate(String actorUserId, String name, String templateId, String defaultModelProvider, String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                String origin, String presetId, List<UUID> roleIds) {
        return this.creation.createPrincipalFromTemplate(actorUserId, name, templateId, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds);
    }
    @Transactional
    public AgentPrincipal createInstancePrincipal(String actorUserId, String name, String templateId, String defaultModelProvider, String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                List<UUID> roleIds) {
        return this.creation.createInstancePrincipal(actorUserId, name, templateId, defaultModelProvider, defaultModelName, allowedModels, hooks, roleIds);
    }
    @Transactional
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot);
    }
    @Transactional
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds);
    }
    @Transactional
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds, String authorizationAction) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds,
                    authorizationAction);
    }
    @Transactional
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds, String authorizationAction, String ownership) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds,
                    authorizationAction, ownership);
    }
    @Transactional(readOnly = true)
    public String resolveSystemInstructionsForRun(String principalId) { return this.creation.resolveSystemInstructionsForRun(principalId); }
    @Transactional(readOnly = true)
    public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) { return this.cap.resolveCapFor(principalId, workspaceId); }
    @Transactional(readOnly = true)
    public JsonNode resolveCapFor(String principalIdValue, String workspaceIdValue) { return this.cap.resolveCapFor(principalIdValue, workspaceIdValue); }
    @Transactional(readOnly = true)
    public DefaultModel defaultModel(UUID principalId, UUID workspaceId) { return this.cap.defaultModel(principalId, workspaceId); }
    @Transactional(readOnly = true)
    public JsonNode resolveSessionCap(String principalIdValue, String workspaceIdValue) { return this.cap.resolveSessionCap(principalIdValue, workspaceIdValue); }
    @Transactional(readOnly = true)
    public EffectiveCapResult resolveCapWithSourceFor(String actorIdValue, String principalIdValue, String workspaceIdValue) {
        return this.cap.resolveCapWithSourceFor(actorIdValue, principalIdValue, workspaceIdValue);
    }
    @Transactional
    public WorkspaceAgent setWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId, JsonNode requestedPermissions) {
        return this.binding.setWorkspaceCap(actorUserId, workspaceId, principalId, requestedPermissions);
    }
    @Transactional
    public WorkspaceAgent materializeDefaultWorkspaceAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        return this.binding.materializeDefaultWorkspaceAgent(actorUserId, workspaceId, principalId);
    }
    @Transactional
    public boolean unbindWorkspace(String actorUserId, UUID workspaceId, UUID principalId) { return this.binding.unbindWorkspace(actorUserId, workspaceId, principalId); }
    // task-1373: the workspace default-agent flag is gone (dropped by V193), so the set/clear/read
    // trio has no repository method and no product face left to delegate to.
    @Transactional(readOnly = true)
    public boolean isSessionAgentUsable(UUID workspaceId, UUID principalId) { return this.binding.isSessionAgentUsable(workspaceId, principalId); }
    @Transactional(readOnly = true)
    public void requireActiveWorkspaceBinding(String principalIdValue, String workspaceIdValue) {
        this.binding.requireActiveWorkspaceBinding(principalIdValue, workspaceIdValue);
    }
    @Transactional
    public boolean disablePrincipal(String actorUserId, UUID principalId) { return this.lifecycle.disablePrincipal(actorUserId, principalId); }
    @Transactional
    public boolean disableInstancePrincipal(String actorUserId, UUID principalId) { return this.lifecycle.disableInstancePrincipal(actorUserId, principalId); }
    @Transactional
    public boolean enablePrincipal(String actorUserId, UUID principalId) { return this.lifecycle.enablePrincipal(actorUserId, principalId); }
    @Transactional
    public boolean enableInstancePrincipal(String actorUserId, UUID principalId) { return this.lifecycle.enableInstancePrincipal(actorUserId, principalId); }
    @Transactional
    public JsonNode updatePrincipalHooks(String actorUserId, UUID principalId, JsonNode hooks) { return this.settings.updatePrincipalHooks(actorUserId, principalId, hooks); }
    @Transactional
    public PrincipalSettings applyPrincipalSettings(String actorUserId, UUID principalId, PrincipalSettingsPatch patch) {
        return applySettingsWithPersonaHistory(actorUserId, principalId, patch, false);
    }
    @Transactional
    public PrincipalSettings applyInstancePrincipalSettings(String actorUserId, UUID principalId, PrincipalSettingsPatch patch) {
        return applySettingsWithPersonaHistory(actorUserId, principalId, patch, true);
    }

    /** Read face for the persona history; visibility is the same principal read gate. */
    @Transactional(readOnly = true)
    public List<PersonaRevision> personaRevisions(String actorUserId, UUID principalId) {
        getPrincipal(actorUserId, principalId);
        return readPersonaRevisions(principalId);
    }

    /**
     * task-1675 instance-prefix read face. The user-prefix read gate deliberately refuses
     * INSTANCE-owned rows (task-173), so the platform detail panel needs its own door. The
     * service still enforces the lifecycle authority; the controller adds the same
     * {@code cap:instance:admin} + {@code MANAGE_AGENT_PRINCIPALS} gate as every other instance write.
     */
    @Transactional(readOnly = true)
    public List<PersonaRevision> instancePersonaRevisions(String actorUserId, UUID principalId) {
        UUID actorId = lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        lifecycle.requireUser(actorId);
        AgentPrincipal principal = requireInstancePrincipal(principalId);
        lifecycle.requireLifecycleAuthority(actorId, principal);
        return readPersonaRevisions(principal);
    }

    /** Restore appends a new revision; old revisions are never rewritten. */
    @Transactional
    public PrincipalSettings restorePersonaRevision(String actorUserId, UUID principalId, int revision) {
        // The user prefix must keep refusing INSTANCE-owned rows; applyPrincipalSettings owns that
        // door check. The instance prefix has its own method below.
        return restorePersonaRevision(actorUserId, principalId, revision, false);
    }

    /** task-1675 instance-prefix restore: same append-only rule, instance write door. */
    @Transactional
    public PrincipalSettings restoreInstancePersonaRevision(String actorUserId, UUID principalId,
                                                            int revision) {
        UUID actorId = lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        lifecycle.requireUser(actorId);
        AgentPrincipal principal = requireInstancePrincipal(principalId);
        lifecycle.requireLifecycleAuthority(actorId, principal);
        return restorePersonaRevision(actorUserId, principalId, revision, true);
    }

    /**
     * task-1675 seed hook: the bootstrap seeder owns no persona policy, but it must give the three
     * default subjects distinct initial revisions.
     */
    @Transactional
    public AgentPrincipal seedPersona(UUID principalId, String personaId, String systemPrompt) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        ObjectNode snapshot = snapshot(principal);
        snapshot.put("personaId", personaId);
        snapshot.put("personaRevision", 1);
        snapshot.put("systemPrompt", systemPrompt);
        ArrayNode revisions = snapshot.putArray("personaRevisions");
        ObjectNode first = revisions.addObject();
        first.put("revision", 1);
        first.put("systemPrompt", systemPrompt);
        first.put("createdAt", Instant.now().toString());
        first.put("createdBy", principal.getCreatedByUserId() == null
                ? "" : principal.getCreatedByUserId());
        principal.setTemplateSnapshot(snapshot);
        return agentPrincipalRepository.save(principal);
    }
    public JsonNode readDelegationPolicy(String principalIdValue) { return this.settings.readDelegationPolicy(principalIdValue); }
    public String readPrincipalName(String principalIdValue) { return this.settings.readPrincipalName(principalIdValue); }
    @Transactional(readOnly = true)
    public List<WorkspaceAgentView> listWorkspaceAgents(String actorUserId, UUID workspaceId) { return this.reads.listWorkspaceAgents(actorUserId, workspaceId); }
    @Transactional(readOnly = true)
    public List<BindableCandidate> listBindableCandidates(String actorUserId, UUID workspaceId) { return this.reads.listBindableCandidates(actorUserId, workspaceId); }
    @Transactional(readOnly = true)
    public List<AgentPrincipalView> listPrincipals(String actorUserId, String workspaceIdValue) { return this.reads.listPrincipals(actorUserId, workspaceIdValue); }
    @Transactional(readOnly = true)
    public AgentPrincipalView getPrincipal(String actorUserId, UUID principalId) { return this.reads.getPrincipal(actorUserId, principalId); }
    @Transactional(readOnly = true)
    public List<AgentPrincipalView> listInstancePrincipals() { return this.reads.listInstancePrincipals(); }
    @Transactional(readOnly = true)
    public boolean isOwnedBy(UUID principalId, UUID userId) { return this.reads.isOwnedBy(principalId, userId); }
    /** task-106: the durable-audit detail shape for default-flag changes (ids only, escaped). */
    static final java.util.Comparator<WorkspaceAgentView> WORKSPACE_AGENT_LIST_ORDER = java.util.Comparator
            .comparing((WorkspaceAgentView view) -> view.name() == null
                    ? "" : view.name().toLowerCase(java.util.Locale.ROOT))
            .thenComparing(view -> view.principalId().toString());
    /** Same ordering rule as {@link #WORKSPACE_AGENT_LIST_ORDER} — both lists render in one panel. */
    static final java.util.Comparator<BindableCandidate> BINDABLE_CANDIDATE_ORDER = java.util.Comparator
            .comparing((BindableCandidate candidate) -> candidate.name() == null
                    ? "" : candidate.name().toLowerCase(java.util.Locale.ROOT))
            .thenComparing(candidate -> candidate.principalId().toString());
    /** task-448: effective cap plus hit source and grant provenance (the single evaluation result). */
    record CapEvaluation(Set<GrantIntersectionEvaluator.PermissionAtom> effective,
                                 String bindingSource, List<UUID> principalGrantIds,
                                 List<UUID> bindingGrantIds, Map<String, String> grantSources,
                                 ActiveWorkspaceBinding binding) {}
    /** task-448: an atom set plus the grant-row ids that produced it (read-face provenance). */
    record AtomEvaluation(Set<GrantIntersectionEvaluator.PermissionAtom> atoms, List<UUID> grantIds,
                                  Map<String, String> grantSources) {}
    /**
     * task-87: grant id → source label, covering the same rows as {@link #grantIds} (scoped rows plus
     * the org-unit expansion). The map is the contract's {@code provenance.grantSources}; its key set
     * must equal the union of the two id lists, so both are derived from the SAME row lists.
     *
     * <p>A row whose {@code id} is null is skipped: {@code OrgUnitGrantExpander.toGrant} leaves the
     * id null on purpose (an id is filled by {@code @PrePersist}, so null witnesses "never persisted")
     * — and such a row cannot key a map at all. That is why {@code org_unit} stays an unreachable
     * label on the wire today (DEV-018); the vocabulary still carries it so a future persisted
     * org-unit row is not mislabelled.</p>
     *
     * <p>Package-private for the null-id regression test: the wire cannot produce such a row without
     * an org-unit binding, so the boundary is asserted directly on this seam.</p>
     */
    static Map<String, String> grantSources(List<AuthorizationGrant> rows,
                                            java.util.Collection<AuthorizationGrant> expanded) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (AuthorizationGrant grant : rows) {
            PrincipalCapSupport.putGrantSource(labels, grant);
        }
        for (AuthorizationGrant grant : expanded) {
            PrincipalCapSupport.putGrantSource(labels, grant);
        }
        return labels;
    }
    /** 2026-11-04 P0（task-24）：主体的默认模型身份；未设置时两个字段都为 null。 */
    public record DefaultModel(String provider, String model) {}
    /**
     * task-448: live-cap read-face result. {@code effectiveCap} is byte-identical to
     * {@link #resolveCapFor}; {@code bindingSource} is the hit source of the binding atoms
     * ({@code binding-snapshot} or {@code role-binding}); the grant-id lists are the provenance
     * (P1-1). Neither id list ever carries an org-unit synthetic entry: that row has no id yet
     * (filled by {@code @PrePersist}, DEV-018) and its existence is expressed only by the cap atom
     * it contributes. A disabled principal never reaches a 200 here (409 upstream), so
     * {@code disabled} is always false on the wire and kept only to document the state dimension.
     */
    public record EffectiveCapResult(UUID principalId, UUID workspaceId, JsonNode effectiveCap,
                                     String bindingSource, List<UUID> principalGrantIds,
                                     List<UUID> bindingGrantIds, Map<String, String> grantSources,
                                     boolean bound, boolean disabled) {}
    /** task-1015: durable-audit marker for the system-materialized workspace default roster. */
    static final String DEFAULT_MATERIALIZE_SOURCE = "default-materialize";
    /** task-974 / R35: the persona is a bounded plain-text document in the frozen snapshot. */
    static final int SYSTEM_PROMPT_MAX_LENGTH = 65_536;
    /**
     * One PATCH's parsed documents. The presence flags exist because a present-but-null document means
     * "clear the column" while an absent one means "leave it alone" — {@code JsonNode} alone cannot say both.
     */
    public record PrincipalSettingsPatch(JsonNode hooks, boolean hooksPresent,
                                         JsonNode contextPolicy, boolean contextPolicyPresent,
                                         JsonNode delegationPolicy, boolean delegationPolicyPresent,
                                         String defaultModelProvider, boolean defaultModelProviderPresent,
                                         String defaultModelName, boolean defaultModelNamePresent,
                                         JsonNode allowedModels, boolean allowedModelsPresent,
                                         // task-974 / R35: present+null clears the persona, absent keeps it.
                                         String systemPrompt, boolean systemPromptPresent) {
        /** Documents-only patch (the pre-task-413 shape): every model-intent key is absent. */
        public PrincipalSettingsPatch(JsonNode hooks, boolean hooksPresent,
                                      JsonNode contextPolicy, boolean contextPolicyPresent,
                                      JsonNode delegationPolicy, boolean delegationPolicyPresent) {
            this(hooks, hooksPresent, contextPolicy, contextPolicyPresent, delegationPolicy,
                    delegationPolicyPresent, null, false, null, false, null, false,
                    null, false);
        }
    }
    /**
     * The subject-level documents and model intent after a write, all read back from the persisted row
     * (task-413 added the triple so the edit face renders persisted state, including a kept half).
     */
    public record PrincipalSettings(JsonNode hooks, JsonNode contextPolicy, JsonNode delegationPolicy,
                                    String defaultModelProvider, String defaultModelName,
                                    JsonNode allowedModels, String systemPrompt) {}

    /** One readable persona revision. The text is returned; audit logs still carry only a hash. */
    public record PersonaRevision(int revision, String systemPrompt, String createdAt, String createdBy) {}

    private PrincipalSettings applySettingsWithPersonaHistory(String actorUserId, UUID principalId,
                                                              PrincipalSettingsPatch patch,
                                                              boolean instancePrefix) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        ObjectNode snapshot = snapshot(principal);
        boolean changed = false;
        int nextRevision = snapshot.path("personaRevision").asInt(1);
        String nextPrompt = null;
        if (patch.systemPromptPresent()) {
            nextPrompt = normalizePersonaPrompt(patch.systemPrompt());
            String current = optionalText(snapshot, "systemPrompt");
            changed = !Objects.equals(current, nextPrompt);
            ensureInitialPersonaRevision(snapshot, principal, current);
            principal.setTemplateSnapshot(snapshot);
        }
        PrincipalSettings result = instancePrefix
                ? this.settings.applyInstancePrincipalSettings(actorUserId, principalId, patch)
                : this.settings.applyPrincipalSettings(actorUserId, principalId, patch);
        if (!changed) {
            return result;
        }
        AgentPrincipal updated = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        ObjectNode updatedSnapshot = snapshot(updated);
        ensureInitialPersonaRevision(updatedSnapshot, updated, null);
        nextRevision = updatedSnapshot.path("personaRevision").asInt(1) + 1;
        ArrayNode revisions = updatedSnapshot.withArray("personaRevisions");
        ObjectNode revision = revisions.addObject();
        revision.put("revision", nextRevision);
        if (nextPrompt == null) {
            revision.putNull("systemPrompt");
        } else {
            revision.put("systemPrompt", nextPrompt);
        }
        revision.put("createdAt", Instant.now().toString());
        revision.put("createdBy", actorUserId == null ? "" : actorUserId);
        updatedSnapshot.put("personaRevision", nextRevision);
        updated.setTemplateSnapshot(updatedSnapshot);
        agentPrincipalRepository.save(updated);
        return result;
    }

    private PrincipalSettings restorePersonaRevision(String actorUserId, UUID principalId,
                                                     int revision, boolean instancePrefix) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        PersonaRevision target = readPersonaRevisions(principal).stream()
                .filter(item -> item.revision() == revision)
                .findFirst()
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "PERSONA_REVISION_NOT_FOUND", "Persona revision not found"));
        PrincipalSettingsPatch patch = new PrincipalSettingsPatch(
                null, false, null, false, null, false,
                null, false, null, false, null, false,
                target.systemPrompt(), true);
        return instancePrefix
                ? applyInstancePrincipalSettings(actorUserId, principalId, patch)
                : applyPrincipalSettings(actorUserId, principalId, patch);
    }

    private AgentPrincipal requireInstancePrincipal(UUID principalId) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        if (!principal.isInstanceOwned()) {
            throw principalNotFound();
        }
        return principal;
    }

    private List<PersonaRevision> readPersonaRevisions(UUID principalId) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPrincipalService::principalNotFound);
        return readPersonaRevisions(principal);
    }

    private List<PersonaRevision> readPersonaRevisions(AgentPrincipal principal) {
        ObjectNode snapshot = snapshot(principal);
        ensureInitialPersonaRevision(snapshot, principal,
                optionalText(snapshot, "systemPrompt"));
        JsonNode revisions = snapshot.path("personaRevisions");
        List<PersonaRevision> result = new java.util.ArrayList<>();
        if (revisions.isArray()) {
            for (JsonNode revision : revisions) {
                result.add(new PersonaRevision(
                        revision.path("revision").asInt(),
                        revision.has("systemPrompt") && revision.get("systemPrompt").isTextual()
                                ? revision.get("systemPrompt").asText() : null,
                        revision.path("createdAt").asText(""),
                        revision.path("createdBy").asText("")));
            }
        }
        result.sort(java.util.Comparator.comparingInt(PersonaRevision::revision).reversed());
        return List.copyOf(result);
    }

    private static ObjectNode snapshot(AgentPrincipal principal) {
        JsonNode raw = principal.getTemplateSnapshot();
        return raw != null && raw.isObject()
                ? ((ObjectNode) raw).deepCopy()
                : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    }

    private static void ensureInitialPersonaRevision(ObjectNode snapshot, AgentPrincipal principal,
                                                     String currentPrompt) {
        if (!snapshot.hasNonNull("personaId")) {
            snapshot.put("personaId", UUID.randomUUID().toString());
        }
        ArrayNode revisions = snapshot.withArray("personaRevisions");
        if (!revisions.isEmpty()) {
            if (!snapshot.has("personaRevision")) {
                snapshot.put("personaRevision",
                        revisions.get(revisions.size() - 1).path("revision").asInt(1));
            }
            return;
        }
        String prompt = currentPrompt == null
                ? optionalText(snapshot, "systemPrompt") : currentPrompt;
        snapshot.put("personaRevision", 1);
        ObjectNode first = revisions.addObject();
        first.put("revision", 1);
        if (prompt == null) {
            first.putNull("systemPrompt");
        } else {
            first.put("systemPrompt", prompt);
        }
        first.put("createdAt", principal.getCreatedAt() == null
                ? Instant.now().toString() : principal.getCreatedAt().toString());
        first.put("createdBy", principal.getCreatedByUserId() == null
                ? "" : principal.getCreatedByUserId());
    }

    private static String normalizePersonaPrompt(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String optionalText(JsonNode node, String field) {
        if (node == null || node.path(field).isMissingNode() || !node.path(field).isTextual()) {
            return null;
        }
        String value = node.path(field).asText();
        return value.isBlank() ? null : value;
    }

    private static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }
    /** D25-02/D25-08: preset guards (and any future hook-only preset) never get their cap rewritten. */
    Set<GrantIntersectionEvaluator.PermissionAtom> retainCovered(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        Set<GrantIntersectionEvaluator.PermissionAtom> result = new LinkedHashSet<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : candidate) {
            if (this.cap.isCoveredBy(atom, ceiling)) {
                result.add(atom);
            }
        }
        return Set.copyOf(result);
    }
    /** PLAN-0622 M1.2 wire projection of a principal (list route, not the workspace binding). */
    public record AgentPrincipalView(UUID principalId, String name, String templateId, String templateName,
                                     Instant createdAt, UUID ownerUserId,
                                     // task-173 (V170): USER or INSTANCE — the read face finally answers
                                     // "who owns this row" instead of leaving it to the request path.
                                     String ownership,
                                     String defaultModelProvider, String defaultModelName,
                                     // task-959 / R38 (user ruling 2026-11-24): Agent ↔ model is
                                     // many-to-one — one principal binds exactly one provider+model
                                     // intent, so the "allowed models whitelist" concept is retired.
                                     // KEPT READ-ONLY for compatibility (existing rows may be non-null);
                                     // the UI no longer renders or submits it. The column/field is
                                     // scheduled for deletion by a follow-up card — do not add new writers.
                                     JsonNode allowedModels, Instant disabledAt, JsonNode hooks,
                                     JsonNode contextPolicy,
                                     // task-974 / R35 (user ruling 2026-11-24): the editable persona
                                     // lives in template_snapshot.systemPrompt; the read face exposes
                                     // only that key, never the CP-owned snapshot keys beside it.
                                     String systemPrompt) {}
    public record WorkspaceAgentView(UUID principalId, String name, String templateId,
                                     String templateName, Instant createdAt, JsonNode permissions,
                                     boolean bound, boolean disabled, JsonNode hooks,
                                     JsonNode contextPolicy,
                                     // PLAN-0629: the workspace-scoped roles that authorize this row.
                                     java.util.List<UUID> roleIds,
                                     // D-1109: provenance of the frozen cap (null = no cap row).
                                     String capSource) {}
    /**
     * task-930: one bindable-candidate row ({@link #listBindableCandidates}).
     *
     * <p>{@code ownership} is the stored {@code agent_principals.ownership} value ({@code USER} /
     * {@code INSTANCE}) — the same vocabulary {@code GET /api/v1/agent-principals} uses. It is
     * deliberately <b>not</b> named {@code scope}: PLAN-0629 retired the workspace-agent {@code scope}
     * field because reach is produced by a preset binding, not by that column, and DEV-037 forbids
     * bare "scope" (it now means one of two different things). INSTANCE-owned rows cannot appear
     * here (the pool excludes them), so the value is {@code USER} by construction — declared as a
     * projection rather than a constant so a future pool change stays honest.</p>
     *
     * <p>{@code disabled}/{@code bindable}/{@code unbindableReason}: a disabled principal is still
     * listed (the operator just created it and needs to understand why the bind action is off), but
     * {@code bindable=false} with the write face's own refusal code.</p>
     */
    public record BindableCandidate(UUID principalId, String name, String ownership,
                                    boolean disabled,
                                    boolean bindable, String unbindableReason) {}
    record ActiveWorkspaceBinding(AgentPrincipal principal, WorkspaceAgent workspaceAgent) {}

    /**
     * task-1675 read/restore face. Nested in the service file so the controller can only call the
     * already-authorized service methods and cannot grow a second persistence path.
     */
    @RestController
    @RequestMapping("/api/v1/agent-principals/{principalId}/persona")
    public static class PersonaRevisionController {

        private final AgentPrincipalService service;

        public PersonaRevisionController(AgentPrincipalService service) {
            this.service = service;
        }

        @GetMapping("/revisions")
        List<PersonaRevision> revisions(@PathVariable String principalId) {
            return service.personaRevisions(TenantContext.getUserId(),
                    parse(principalId));
        }

        @PostMapping("/revisions/{revision}/restore")
        ResponseEntity<Void> restore(@PathVariable String principalId,
                                     @PathVariable int revision) {
            service.restorePersonaRevision(TenantContext.getUserId(), parse(principalId), revision);
            return ResponseEntity.noContent().build();
        }

        private static UUID parse(String value) {
            try {
                return UUID.fromString(value);
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "A valid principal id is required");
            }
        }
    }

    /**
     * task-1675 instance-prefix persona read/restore. Kept beside the user-prefix controller so a
     * platform-owned row never needs the user-prefix read face, which by contract never answers an
     * INSTANCE row. The gate is the instance write gate used by {@code InstanceAgentPrincipalController}.
     */
    @RestController
    @RequestMapping("/api/v1/instance/agent-principals/{principalId}/persona")
    public static class InstancePersonaRevisionController {

        private static final String INSTANCE_PERSONA_GATE =
                "@requesterAuthority.holdsCapabilityAtom('instance:admin')"
                        + " and @requesterAuthority.holdsActionAtom('MANAGE_AGENT_PRINCIPALS')";

        private final AgentPrincipalService service;

        public InstancePersonaRevisionController(AgentPrincipalService service) {
            this.service = service;
        }

        @GetMapping("/revisions")
        @org.springframework.security.access.prepost.PreAuthorize(INSTANCE_PERSONA_GATE)
        List<PersonaRevision> revisions(@PathVariable String principalId) {
            return service.instancePersonaRevisions(TenantContext.getUserId(),
                    parse(principalId));
        }

        @PostMapping("/revisions/{revision}/restore")
        @org.springframework.security.access.prepost.PreAuthorize(INSTANCE_PERSONA_GATE)
        ResponseEntity<Void> restore(@PathVariable String principalId,
                                     @PathVariable int revision) {
            service.restoreInstancePersonaRevision(TenantContext.getUserId(), parse(principalId), revision);
            return ResponseEntity.noContent().build();
        }

        private static UUID parse(String value) {
            try {
                return UUID.fromString(value);
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "A valid principal id is required");
            }
        }
    }
}
