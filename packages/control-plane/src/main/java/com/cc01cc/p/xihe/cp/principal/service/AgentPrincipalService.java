package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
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
@Service
public class AgentPrincipalService implements ApplicationEventPublisherAware {
    static final String DEFAULT_AGENT_WORKSPACE_ROLE =
            SystemGrantPresetCatalog.DEFAULT_AGENT_WORKSPACE_PRESET;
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
    final RequesterAuthority requesterAuthority;
    final com.cc01cc.p.xihe.cp.policy.GrantabilityGuard grantability;
    final com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository owners;
    final GrantPresetBindingRepository roleBindingRepository;
    final GrantPresetRepository roleRepository;
    final GrantPresetAtomRepository rolePermissionRepository;
    final PresetGrantMaterializer roleMaterializer;
    final com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants;
    final PrincipalCreationSupport creation;
    public final PrincipalCapSupport cap;
    final PrincipalBindingSupport binding;
    final PrincipalLifecycleSupport lifecycle;
    final PrincipalSettingsSupport settings;
    final PrincipalReadSupport reads;
    final AgentOwnerResolver ownerResolver;
    final AgentAvailabilityGuard availabilityGuard;
    final CalendarIdentitySupport calendarIdentity;
    private ApplicationEventPublisher applicationEvents = event -> {
    };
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
                                 com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository owners,
                                 com.cc01cc.p.xihe.cp.policy.OrgUnitGrants orgUnitGrants,
                                 AgentOwnerResolver ownerResolver,
                                 AgentAvailabilityGuard availabilityGuard,
                                 CalendarIdentitySupport calendarIdentity) {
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
        this.ownerResolver = java.util.Objects.requireNonNull(ownerResolver,
                "AgentOwnerResolver is required");
        this.availabilityGuard = java.util.Objects.requireNonNull(availabilityGuard,
                "AgentAvailabilityGuard is required");
        this.calendarIdentity = java.util.Objects.requireNonNull(calendarIdentity,
                "CalendarIdentitySupport is required");
        this.creation = new PrincipalCreationSupport(this, this.ownerResolver,
                this.calendarIdentity);
        this.cap = new PrincipalCapSupport(this);
        this.binding = new PrincipalBindingSupport(this);
        this.lifecycle = new PrincipalLifecycleSupport(this);
        this.settings = new PrincipalSettingsSupport(this);
        this.reads = new PrincipalReadSupport(this);
    }
    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher applicationEvents) {
        this.applicationEvents = applicationEvents;
    }
    @org.springframework.beans.factory.annotation.Autowired
    void setLifecycleCollaborators(AgentLifecycleService agentLifecycle,
                                   com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository chatRuns,
                                   com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository participants,
                                   com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens,
                                   com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService cancellations,
                                   com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakeProjections,
                                   com.cc01cc.p.xihe.cp.chat.SseEmitterManager sse) {
        this.lifecycle.setLifecycleCollaborators(agentLifecycle, authzContext, chatRuns,
                participants, runTokens, cancellations, wakeProjections, sse);
    }
    void requestAdviceProjection(UUID principalId) {
        applicationEvents.publishEvent(new AdviceProjectionRequested(principalId));
    }
    @Transactional
    public AgentPrincipal createPrincipalFromTemplate(String actorUserId, String name, String templateId, String defaultModelProvider, String defaultModelName, JsonNode allowedModels, JsonNode hooks,
                String origin, String presetId, List<UUID> roleIds) {
        return this.creation.createPrincipalFromTemplate(actorUserId, name, templateId, defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId, roleIds);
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
    public AgentPrincipal createClone(String actorUserId, String name, String templateId,
                JsonNode templateSnapshot, String defaultModelProvider, String defaultModelName,
                JsonNode allowedModels, JsonNode hooks, String origin, String presetId,
                List<UUID> roleIds, String authorizationAction,
                UUID clonedFromPrincipalId, UUID cloneRootPrincipalId) {
        return this.creation.createPrincipal(actorUserId, name, templateId, templateSnapshot,
                defaultModelProvider, defaultModelName, allowedModels, hooks, origin, presetId,
                roleIds, authorizationAction, clonedFromPrincipalId, cloneRootPrincipalId);
    }
    @Transactional(readOnly = true)
    public String resolveSystemInstructionsForRun(String principalId) { return this.creation.resolveSystemInstructionsForRun(principalId); }
    @Transactional(readOnly = true, noRollbackFor = CpApiException.class)
    public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) { return this.cap.resolveCapFor(principalId, workspaceId); }
    @Transactional(readOnly = true, noRollbackFor = CpApiException.class)
    public JsonNode resolveCapFor(String principalIdValue, String workspaceIdValue) { return this.cap.resolveCapFor(principalIdValue, workspaceIdValue); }
    @Transactional(readOnly = true, noRollbackFor = CpApiException.class)
    public DefaultModel defaultModel(UUID principalId, UUID workspaceId) { return this.cap.defaultModel(principalId, workspaceId); }
    @Transactional(readOnly = true)
    public JsonNode resolveSessionCap(String principalIdValue, String workspaceIdValue) { return this.cap.resolveSessionCap(principalIdValue, workspaceIdValue); }
    @Transactional(readOnly = true)
    public EffectiveCapResult resolveCapWithSourceFor(String actorIdValue, String principalIdValue, String workspaceIdValue) {
        return this.cap.resolveCapWithSourceFor(actorIdValue, principalIdValue, workspaceIdValue);
    }
    @Transactional
    public WorkspaceAgent setWorkspaceCap(String actorUserId, UUID workspaceId, UUID principalId, JsonNode requestedPermissions) {
        WorkspaceAgent binding = this.binding.setWorkspaceCap(
                actorUserId, workspaceId, principalId, requestedPermissions);
        requestAdviceProjection(principalId);
        return binding;
    }
    @Transactional
    public WorkspaceAgent materializeDefaultWorkspaceAgent(String actorUserId, UUID workspaceId, UUID principalId) {
        WorkspaceAgent binding = this.binding.materializeDefaultWorkspaceAgent(
                actorUserId, workspaceId, principalId);
        requestAdviceProjection(principalId);
        return binding;
    }
    @Transactional
    public boolean unbindWorkspace(String actorUserId, UUID workspaceId, UUID principalId) {
        boolean removed = this.binding.unbindWorkspace(actorUserId, workspaceId, principalId);
        this.workspaceAgentRepository.flush();
        requestAdviceProjection(principalId);
        return removed;
    }
    @Transactional(readOnly = true)
    public boolean isSessionAgentUsable(UUID workspaceId, UUID principalId) { return this.binding.isSessionAgentUsable(workspaceId, principalId); }
    @Transactional(readOnly = true, noRollbackFor = CpApiException.class)
    public void requireActiveWorkspaceBinding(String principalIdValue, String workspaceIdValue) {
        this.binding.requireActiveWorkspaceBinding(principalIdValue, workspaceIdValue);
    }
    @Transactional
    public boolean disablePrincipal(String actorUserId, UUID principalId) {
        return lifecycle.disablePrincipal(actorUserId, principalId);
    }
    @Transactional
    public boolean enablePrincipal(String actorUserId, UUID principalId) {
        return lifecycle.enablePrincipal(actorUserId, principalId);
    }
    @Transactional
    public JsonNode updatePrincipalHooks(String actorUserId, UUID principalId, JsonNode hooks) { return this.settings.updatePrincipalHooks(actorUserId, principalId, hooks); }
    @Transactional
    public PrincipalSettings applyPrincipalSettings(String actorUserId, UUID principalId, PrincipalSettingsPatch patch) {
        return applySettingsWithPersonaHistory(actorUserId, principalId, patch);
    }
    @Transactional(readOnly = true)
    public List<PersonaRevision> personaRevisions(String actorUserId, UUID principalId) {
        getPrincipal(actorUserId, principalId);
        return readPersonaRevisions(principalId);
    }
    @Transactional
    public PrincipalSettings restorePersonaRevision(String actorUserId, UUID principalId, int revision) {
        return restorePersonaRevisionInternal(actorUserId, principalId, revision);
    }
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
    public boolean isCreatedBy(UUID principalId, UUID userId) { return this.reads.isCreatedBy(principalId, userId); }
    static final java.util.Comparator<WorkspaceAgentView> WORKSPACE_AGENT_LIST_ORDER = java.util.Comparator
            .comparing((WorkspaceAgentView view) -> view.name() == null
                    ? "" : view.name().toLowerCase(java.util.Locale.ROOT))
            .thenComparing(view -> view.principalId().toString());
    static final java.util.Comparator<BindableCandidate> BINDABLE_CANDIDATE_ORDER = java.util.Comparator
            .comparing((BindableCandidate candidate) -> candidate.name() == null
                    ? "" : candidate.name().toLowerCase(java.util.Locale.ROOT))
            .thenComparing(candidate -> candidate.principalId().toString());
    record CapEvaluation(Set<GrantIntersectionEvaluator.PermissionAtom> effective,
                                 String bindingSource, List<UUID> principalGrantIds,
                                 List<UUID> bindingGrantIds, Map<String, String> grantSources,
                                 ActiveWorkspaceBinding binding) {}
    public record AtomEvaluation(Set<GrantIntersectionEvaluator.PermissionAtom> atoms, List<UUID> grantIds,
                                  Map<String, String> grantSources) {}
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
    public record DefaultModel(String provider, String model) {}
    public record EffectiveCapResult(UUID principalId, UUID workspaceId, JsonNode effectiveCap,
                                     String bindingSource, List<UUID> principalGrantIds,
                                     List<UUID> bindingGrantIds, Map<String, String> grantSources,
                                     boolean bound, boolean disabled) {}
    static final String DEFAULT_MATERIALIZE_SOURCE = "default-materialize";
    static final int SYSTEM_PROMPT_MAX_LENGTH = 65_536;
    public record PrincipalSettingsPatch(JsonNode hooks, boolean hooksPresent,
                                         JsonNode contextPolicy, boolean contextPolicyPresent,
                                         JsonNode delegationPolicy, boolean delegationPolicyPresent,
                                         String defaultModelProvider, boolean defaultModelProviderPresent,
                                         String defaultModelName, boolean defaultModelNamePresent,
                                         JsonNode allowedModels, boolean allowedModelsPresent,
                                         String systemPrompt, boolean systemPromptPresent,
                                         Boolean acceptsDelegation) {
        public PrincipalSettingsPatch(JsonNode hooks, boolean hooksPresent,
                                      JsonNode contextPolicy, boolean contextPolicyPresent,
                                      JsonNode delegationPolicy, boolean delegationPolicyPresent) {
            this(hooks, hooksPresent, contextPolicy, contextPolicyPresent, delegationPolicy,
                    delegationPolicyPresent, null, false, null, false, null, false,
                    null, false, null);
        }
        public PrincipalSettingsPatch(JsonNode hooks, boolean hooksPresent,
                                      JsonNode contextPolicy, boolean contextPolicyPresent,
                                      JsonNode delegationPolicy, boolean delegationPolicyPresent,
                                      String defaultModelProvider, boolean defaultModelProviderPresent,
                                      String defaultModelName, boolean defaultModelNamePresent,
                                      JsonNode allowedModels, boolean allowedModelsPresent,
                                      String systemPrompt, boolean systemPromptPresent) {
            this(hooks, hooksPresent, contextPolicy, contextPolicyPresent, delegationPolicy,
                    delegationPolicyPresent, defaultModelProvider, defaultModelProviderPresent,
                    defaultModelName, defaultModelNamePresent, allowedModels, allowedModelsPresent,
                    systemPrompt, systemPromptPresent, null);
        }
    }
    public record PrincipalSettings(JsonNode hooks, JsonNode contextPolicy, JsonNode delegationPolicy,
                                    String defaultModelProvider, String defaultModelName,
                                    JsonNode allowedModels, String systemPrompt,
                                    boolean acceptsDelegation) {}
    public record AdviceProjectionRequested(UUID principalId) {
    }
    public record PersonaRevision(int revision, String systemPrompt, String createdAt, String createdBy) {}
    private PrincipalSettings applySettingsWithPersonaHistory(String actorUserId, UUID principalId,
                                                              PrincipalSettingsPatch patch) {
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
        PrincipalSettings result = this.settings.applyPrincipalSettings(actorUserId, principalId, patch);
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
    private PrincipalSettings restorePersonaRevisionInternal(String actorUserId, UUID principalId,
                                                             int revision) {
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
        return applyPrincipalSettings(actorUserId, principalId, patch);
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
                : tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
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
    public record AgentPrincipalView(UUID principalId, String name, String templateId, String templateName,
                                     Instant createdAt, String origin,
                                     String defaultModelProvider, String defaultModelName,
                                     JsonNode allowedModels, Instant disabledAt, JsonNode hooks,
                                     JsonNode contextPolicy,
                                     String systemPrompt,
                                     boolean acceptsDelegation,
                                     String dataPartition,
                                     String contentVisibilityPolicy) {}
    public record WorkspaceAgentView(UUID principalId, String name, String templateId,
                                     String templateName, Instant createdAt, String origin,
                                     JsonNode permissions,
                                     boolean bound, boolean disabled, JsonNode hooks,
                                     JsonNode contextPolicy,
                                     java.util.List<UUID> roleIds,
                                     String capSource,
                                     String defaultModelProvider,
                                     String defaultModelName) {}
    public record BindableCandidate(UUID principalId, String name, String origin,
                                    boolean disabled,
                                    boolean bindable, String unbindableReason) {}
    record ActiveWorkspaceBinding(AgentPrincipal principal, WorkspaceAgent workspaceAgent) {}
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
}
