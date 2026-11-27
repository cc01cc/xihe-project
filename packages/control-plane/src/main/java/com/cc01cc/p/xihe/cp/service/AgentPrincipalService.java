package com.cc01cc.p.xihe.cp.service;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.NameFormat;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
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
    public AgentPrincipal createPrincipalFromTemplate(String actorUserId, String name, String templateId, String defaultModelProvider, String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                String origin, String presetId, List<UUID> roleIds) {
        return this.creation.createPrincipalFromTemplate(actorUserId, name, templateId, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds);
    }
    public AgentPrincipal createInstancePrincipal(String actorUserId, String name, String templateId, String defaultModelProvider, String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                List<UUID> roleIds) {
        return this.creation.createInstancePrincipal(actorUserId, name, templateId, defaultModelProvider, defaultModelName, allowedModels, hooks, roleIds);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds, String authorizationAction) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds,
                    authorizationAction);
    }
    public AgentPrincipal createPrincipal(String actorUserId, String name, String templateId, JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName, JsonNode allowedModels,
                JsonNode hooks, String origin, String presetId, List<UUID> roleIds, String authorizationAction, String ownership) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds,
                    authorizationAction, ownership);
    }
    public String resolveSystemInstructionsForRun(String principalId) {
        return this.creation.resolveSystemInstructionsForRun(principalId);
    }
    public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) {
        return this.cap.resolveCapFor(principalId, workspaceId);
    }
    public JsonNode resolveCapFor(String principalIdValue, String workspaceIdValue) {
        return this.cap.resolveCapFor(principalIdValue, workspaceIdValue);
    }
    public DefaultModel defaultModel(UUID principalId, UUID workspaceId) {
        return this.cap.defaultModel(principalId, workspaceId);
    }
    public JsonNode resolveSessionCap(String principalIdValue, String workspaceIdValue) {
        return this.cap.resolveSessionCap(principalIdValue, workspaceIdValue);
    }
    public EffectiveCapResult resolveCapWithSourceFor(String actorIdValue, String principalIdValue, String workspaceIdValue) {
        return this.cap.resolveCapWithSourceFor(actorIdValue, principalIdValue, workspaceIdValue);
    }
    public WorkspaceAgent setWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId, JsonNode requestedPermissions) {
        return this.binding.setWorkspaceCap(actorUserId, workspaceId, principalId, requestedPermissions);
    }
    public WorkspaceAgent materializeDefaultWorkspaceAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        return this.binding.materializeDefaultWorkspaceAgent(actorUserId, workspaceId, principalId);
    }
    public boolean unbindWorkspace(String actorUserId, UUID workspaceId, UUID principalId) {
        return this.binding.unbindWorkspace(actorUserId, workspaceId, principalId);
    }
    public UUID setWorkspaceDefaultAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        return this.binding.setWorkspaceDefaultAgent(actorUserId, workspaceId, principalId);
    }
    public UUID clearWorkspaceDefaultAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        return this.binding.clearWorkspaceDefaultAgent(actorUserId, workspaceId, principalId);
    }
    public UUID workspaceDefaultAgentPrincipalId(UUID workspaceId) {
        return this.binding.workspaceDefaultAgentPrincipalId(workspaceId);
    }
    public boolean isSessionAgentUsable(UUID workspaceId, UUID principalId) {
        return this.binding.isSessionAgentUsable(workspaceId, principalId);
    }
    public void requireActiveWorkspaceBinding(String principalIdValue, String workspaceIdValue) {
        this.binding.requireActiveWorkspaceBinding(principalIdValue, workspaceIdValue);
    }
    public boolean disablePrincipal(String actorUserId, UUID principalId) {
        return this.lifecycle.disablePrincipal(actorUserId, principalId);
    }
    public boolean disableInstancePrincipal(String actorUserId, UUID principalId) {
        return this.lifecycle.disableInstancePrincipal(actorUserId, principalId);
    }
    public boolean enablePrincipal(String actorUserId, UUID principalId) {
        return this.lifecycle.enablePrincipal(actorUserId, principalId);
    }
    public boolean enableInstancePrincipal(String actorUserId, UUID principalId) {
        return this.lifecycle.enableInstancePrincipal(actorUserId, principalId);
    }
    public JsonNode updatePrincipalHooks(String actorUserId, UUID principalId, JsonNode hooks) {
        return this.settings.updatePrincipalHooks(actorUserId, principalId, hooks);
    }
    public PrincipalSettings applyPrincipalSettings(String actorUserId, UUID principalId, PrincipalSettingsPatch patch) {
        return this.settings.applyPrincipalSettings(actorUserId, principalId, patch);
    }
    public PrincipalSettings applyInstancePrincipalSettings(String actorUserId, UUID principalId, PrincipalSettingsPatch patch) {
        return this.settings.applyInstancePrincipalSettings(actorUserId, principalId, patch);
    }
    public JsonNode readDelegationPolicy(String principalIdValue) {
        return this.settings.readDelegationPolicy(principalIdValue);
    }
    public String readPrincipalName(String principalIdValue) {
        return this.settings.readPrincipalName(principalIdValue);
    }
    public List<WorkspaceAgentView> listWorkspaceAgents(String actorUserId, UUID workspaceId) {
        return this.reads.listWorkspaceAgents(actorUserId, workspaceId);
    }
    public List<BindableCandidate> listBindableCandidates(String actorUserId, UUID workspaceId) {
        return this.reads.listBindableCandidates(actorUserId, workspaceId);
    }
    public List<AgentPrincipalView> listPrincipals(String actorUserId, String workspaceIdValue) {
        return this.reads.listPrincipals(actorUserId, workspaceIdValue);
    }
    public AgentPrincipalView getPrincipal(String actorUserId, UUID principalId) {
        return this.reads.getPrincipal(actorUserId, principalId);
    }
    public List<AgentPrincipalView> listInstancePrincipals() {
        return this.reads.listInstancePrincipals();
    }
    public boolean isOwnedBy(UUID principalId, UUID userId) {
        return this.reads.isOwnedBy(principalId, userId);
    }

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
                                     String capSource,
                                     // task-106: the workspace default for new sessions (V177).
                                     boolean isDefault) {}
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
                                    boolean disabled, boolean isDefault,
                                    boolean bindable, String unbindableReason) {}
    record ActiveWorkspaceBinding(AgentPrincipal principal, WorkspaceAgent workspaceAgent) {}
}
