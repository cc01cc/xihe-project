package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;

/** Seed content writers for first-run connections, workspace and agents. */
final class FirstRunSeedContentWriter {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeeder.class);
    private final FirstRunContentSeeder owner;
    private final WorkspaceService workspaceService;
    private final WorkspaceRepository workspaces;
    private final ProviderConnectionService providerConnectionService;
    private final ProviderConnectionRepository providerConnections;
    private final AgentPrincipalService agentPrincipalService;
    private final AgentTemplateService agentTemplateService;
    private final AgentPrincipalRepository agentPrincipals;
    private final OrgUnitReadRepository orgUnits;
    private final OrgUnitMemberRepository orgUnitMembers;
    private final InstanceIdentityService instanceIdentity;
    private final InstanceOwnershipService instanceOwnership;
    private final Environment environment;
    private final ProviderCatalogService providerCatalog;
    private final ConfigService configService;
    private final GrantPresetBindingRepository presetBindings;
    private final GrantPresetRepository presets;
    private final PresetGrantMaterializer grantMaterializer;
    private final AuditLogger audit;
    private final FirstRunSeedJournal firstRunJournal;

    FirstRunSeedContentWriter(FirstRunContentSeeder owner, FirstRunSeedJournal firstRunJournal,
                              WorkspaceService workspaceService, WorkspaceRepository workspaces,
                              ProviderConnectionService providerConnectionService,
                              ProviderConnectionRepository providerConnections,
                              AgentPrincipalService agentPrincipalService,
                              AgentTemplateService agentTemplateService,
                              AgentPrincipalRepository agentPrincipals, OrgUnitReadRepository orgUnits,
                              OrgUnitMemberRepository orgUnitMembers,
                              InstanceIdentityService instanceIdentity,
                              InstanceOwnershipService instanceOwnership, Environment environment,
                              ProviderCatalogService providerCatalog, ConfigService configService,
                              GrantPresetBindingRepository presetBindings, GrantPresetRepository presets,
                              PresetGrantMaterializer grantMaterializer, AuditLogger audit) {
        this.owner = owner;
        this.firstRunJournal = firstRunJournal;
        this.workspaceService = workspaceService;
        this.workspaces = workspaces;
        this.providerConnectionService = providerConnectionService;
        this.providerConnections = providerConnections;
        this.agentPrincipalService = agentPrincipalService;
        this.agentTemplateService = agentTemplateService;
        this.agentPrincipals = agentPrincipals;
        this.orgUnits = orgUnits;
        this.orgUnitMembers = orgUnitMembers;
        this.instanceIdentity = instanceIdentity;
        this.instanceOwnership = instanceOwnership;
        this.environment = environment;
        this.providerCatalog = providerCatalog;
        this.configService = configService;
        this.presetBindings = presetBindings;
        this.presets = presets;
        this.grantMaterializer = grantMaterializer;
        this.audit = audit;
    }
    ProviderConnection seedConnections() {
        String ownerId;
        try {
            ownerId = instanceIdentity.ownerId();
        } catch (IllegalStateException notSeededYet) {
            instanceIdentity.ensureSeeded(environment.getProperty("XIHE_INSTANCE_ID"));
            ownerId = instanceIdentity.ownerId();
        }
        if (instanceOwnership.current().ownerUserId() == null) {
            owner.warn("seed-content: skipped the seeded provider connections -- the instance has no owner yet,"
                    + " and an instance-scoped connection cannot be attributed");
            return null;
        }
        ProviderConnection primary = null;
        for (FirstRunContentSeeder.SeedConnection spec : FirstRunContentSeeder.SEED_CONNECTIONS) {
            ProviderConnection connection = seedConnection(spec, ownerId);
            if (primary == null) {
                primary = connection;
            }
        }
        return primary;
    }
    ProviderConnection seedConnection(FirstRunContentSeeder.SeedConnection spec, String ownerId) {
        Optional<ProviderConnection> existing = providerConnections
                .findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                        ProviderConnection.OWNER_INSTANCE, ownerId, spec.providerId(), FirstRunContentSeeder.CONNECTION_KEY);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!providerCatalog.requiresCredential(spec.providerId())) {
            ProviderConnection created = providerConnectionService.create(new ProviderConnectionService.ConnectionInput(
                    spec.providerId(), spec.label(), ProviderConnection.OWNER_INSTANCE,
                    null, null, null, null, Boolean.TRUE, FirstRunContentSeeder.CONNECTION_KEY));
            created.setStatus(ProviderConnection.STATUS_UNVERIFIED);
            providerConnections.saveAndFlush(created);
            logger.info("seed-content: seeded the instance provider connection provider={} key={} status={}",
                    spec.providerId(), FirstRunContentSeeder.CONNECTION_KEY, created.getStatus());
            return created;
        }
        ProviderCatalogService.ApiTypeRef type = providerCatalog.defaultApiType(spec.providerId());
        String baseUrl = providerCatalog.defaultBaseUrl(spec.providerId());
        String modelDiscovery = providerCatalog
                .supportedPair(spec.providerId(), type.apiTypeId(), type.version())
                .path("modelDiscovery").asText("remote-models");
        ProviderConnection created = new ProviderConnection();
        created.setId(UUID.randomUUID());
        created.setOwnerType(ProviderConnection.OWNER_INSTANCE);
        created.setOwnerId(ownerId);
        created.setProviderId(spec.providerId());
        created.setConnectionKey(FirstRunContentSeeder.CONNECTION_KEY);
        created.setApiTypeId(type.apiTypeId());
        created.setApiTypeVersion(type.version());
        created.setLabel(spec.label());
        created.setBaseUrl(baseUrl);
        created.setCredentialId(null);
        created.setEnabled(true);
        created.setModelDiscovery(modelDiscovery);
        created.setStatus(ProviderConnection.STATUS_UNVERIFIED);
        providerConnections.saveAndFlush(created);
        if (!ProviderConnection.STATUS_UNVERIFIED.equals(created.getStatus())) {
            throw new IllegalStateException("the seeded provider connection must stay UNVERIFIED, got "
                    + created.getStatus());
        }
        logger.info("seed-content: seeded the instance provider connection provider={} key={} baseUrl={} status={}",
                spec.providerId(), FirstRunContentSeeder.CONNECTION_KEY, baseUrl, created.getStatus());
        return created;
    }
    Workspace seedWorkspace(User admin) {
        Optional<Workspace> existing = workspaces.findByCreateIdempotencyKeyAndDeletedAtIsNull(FirstRunContentSeeder.WORKSPACE_IDEMPOTENCY_KEY);
        if (existing.isPresent()) {
            return existing.get();
        }
        String root = firstRunJournal.resolveWorkspaceRoot();
        try {
            Files.createDirectories(Path.of(root));
        } catch (IOException | InvalidPathException | SecurityException failure) {
            owner.warn("seed-content: skipped the seeded workspace -- the workspace root '" + root + "' cannot be"
                    + " created (" + failure.getClass().getSimpleName() + "); set XIHE_SEED_WORKSPACE_ROOT or"
                    + " cp.bootstrap.seed-workspace-root to a writable absolute path");
            return null;
        }
        final java.util.Map<String, Object> capability;
        try {
            capability = workspaceService.preflightDirectAttach(FirstRunContentSeeder.WORKSPACE_STORAGE_MODE, root,
                    FirstRunContentSeeder.WORKSPACE_EXECUTION_MODE);
        } catch (CpApiException notReady) {
            if (!"RUNTIME_UNAVAILABLE".equals(notReady.getCode())) {
                throw notReady;
            }
            owner.warn("seed-content: deferred the seeded workspace -- the runtime is not ready yet"
                    + " (" + notReady.getCode() + "); the workspace group stays pending for the"
                    + " first-run retry");
            return null;
        }
        if (!Boolean.TRUE.equals(capability.get("available"))) {
            Object reason = capability.get("reason");
            owner.warn("seed-content: skipped the seeded workspace -- the runtime answered the direct-attach"
                    + " capability probe with available=false (" + (reason == null ? "no reason reported" : reason)
                    + "); the seed must not create a workspace it cannot serve");
            return null;
        }
        Workspace created = workspaceService.createWorkspace(FirstRunContentSeeder.WORKSPACE_NAME, FirstRunContentSeeder.WORKSPACE_DESCRIPTION,
                admin.getId().toString(), null, null, FirstRunContentSeeder.WORKSPACE_STORAGE_MODE, root,
                FirstRunContentSeeder.WORKSPACE_EXECUTION_MODE, FirstRunContentSeeder.WORKSPACE_IDEMPOTENCY_KEY);
        logger.info("seed-content: seeded the default workspace id={} root={}", created.getId(), root);
        return created;
    }
    boolean seedSubjects(User admin, ProviderConnection connection) {
        boolean treeReady = orgUnits.findUnit(FirstRunContentSeeder.LEADERS_UNIT_ID).isPresent()
                && orgUnits.findUnit(FirstRunContentSeeder.EXECUTION_UNIT_ID).isPresent()
                && orgUnits.findUnit(FirstRunContentSeeder.CENTRAL_UNIT_ID).isPresent();
        if (!treeReady) {
            owner.warn("seed-content: the organisation half of the seed was skipped -- org units "
                    + FirstRunContentSeeder.LEADERS_UNIT_ID + " / " + FirstRunContentSeeder.EXECUTION_UNIT_ID + " / " + FirstRunContentSeeder.CENTRAL_UNIT_ID
                    + " are missing (V181/V275 has not reached this database); the subjects are"
                    + " created without a unit");
        }
        FirstRunSeedModelIntent.Intent intent = modelIntent(connection);
        if (intent.pendingBinding()) {
            owner.lastModelIntentPending = true;
            logger.warn(FirstRunContentSeeder.MODEL_INTENT_PENDING);
        }
        List<AgentPrincipal> seeded = new ArrayList<>();
        seeded.add(seedSubject(admin, FirstRunContentSeeder.LEAD_NAME, intent));
        for (String workerName : FirstRunContentSeeder.WORKER_NAMES) {
            seeded.add(seedSubject(admin, workerName, intent));
        }
        boolean guardsComplete = seedGuardPrincipals(admin);
        if (!treeReady) {
            return guardsComplete;
        }
        for (AgentPrincipal subject : seeded) {
            if (subject == null) {
                continue;
            }
            UUID unitId = FirstRunContentSeeder.LEAD_NAME.equals(subject.getName()) ? FirstRunContentSeeder.LEADERS_UNIT_ID : FirstRunContentSeeder.EXECUTION_UNIT_ID;
            if (orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, subject.getId()).isPresent()) {
                continue;
            }
            orgUnitMembers.place(FirstRunContentSeeder.AGENT_MEMBER_KIND, subject.getId(), unitId);
        }
        for (FirstRunContentSeeder.GuardSeed guard : FirstRunContentSeeder.GUARD_SEEDS) {
            AgentPrincipal subject = guardPrincipal(admin, guard);
            if (subject == null) {
                guardsComplete = false;
                continue;
            }
            if (orgUnitMembers.findUnitOf(FirstRunContentSeeder.AGENT_MEMBER_KIND, subject.getId()).isEmpty()) {
                orgUnitMembers.place(FirstRunContentSeeder.AGENT_MEMBER_KIND, subject.getId(), FirstRunContentSeeder.CENTRAL_UNIT_ID);
            }
        }
        return guardsComplete;
    }
    boolean seedGuardPrincipals(User admin) {
        String adminId = admin.getId().toString();
        boolean complete = true;
        for (FirstRunContentSeeder.GuardSeed guard : FirstRunContentSeeder.GUARD_SEEDS) {
            if (guardPrincipalPresent(guard)) {
                continue;
            }
            try {
                agentTemplateService.resolveForCreation(adminId, null, guard.templateId().toString());
            } catch (RuntimeException missingTemplate) {
                complete = false;
                owner.warn("seed-content: skipped guard " + guard.name() + " -- template "
                        + guard.templateId() + " is not readable ("
                        + missingTemplate.getClass().getSimpleName() + ")");
                continue;
            }
            AgentPrincipal created = agentPrincipalService.createPrincipalFromTemplate(
                    adminId, guard.name(), guard.templateId().toString(), null, null, null, null,
                    AgentPrincipal.ORIGIN_SYSTEM_PRESET, guard.presetId().toString(), null);
            logger.info("seed-content: seeded guard name={} id={} template={} preset={}",
                    guard.name(), created.getId(), guard.templateId(), guard.presetId());
        }
        return complete;
    }
    boolean guardPrincipalPresent(FirstRunContentSeeder.GuardSeed guard) {
        return agentPrincipals.findByTemplateId(guard.templateId().toString()).stream()
                .anyMatch(principal -> principal.isSystemPreset()
                        && guard.presetId().toString().equals(principal.getPresetId()));
    }
    AgentPrincipal guardPrincipal(User admin, FirstRunContentSeeder.GuardSeed guard) {
        return agentPrincipals.findByCreatedByUserId(admin.getId().toString()).stream()
                .filter(principal -> principal.isSystemPreset()
                        && guard.presetId().toString().equals(principal.getPresetId()))
                .findFirst()
                .orElse(null);
    }
    void seedExecGrant(User admin) {
        AgentPrincipal lead = null;
        for (AgentPrincipal candidate : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
            if (FirstRunContentSeeder.LEAD_NAME.equals(candidate.getName())) {
                lead = candidate;
                break;
            }
        }
        if (lead == null) {
            owner.warn("seed-content: skipped the Lead exec grant -- no subject named '" + FirstRunContentSeeder.LEAD_NAME + "' was found");
            return;
        }
        if (presets.findById(FirstRunContentSeeder.WS_RUNNER_ID).isEmpty()) {
            owner.warn("seed-content: skipped the Lead exec grant -- preset WS_RUNNER (" + FirstRunContentSeeder.WS_RUNNER_ID
                    + ") is missing; has V179 run on this database?");
            return;
        }
        boolean alreadyBound = presetBindings
                .findBySubjectTypeAndSubjectIdAndScopeType(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(), AccessScope.INSTANCE)
                .stream()
                .anyMatch(row -> FirstRunContentSeeder.WS_RUNNER_ID.equals(row.getRoleId()));
        if (alreadyBound) {
            return;
        }
        GrantPresetBinding row = new GrantPresetBinding(FirstRunContentSeeder.WS_RUNNER_ID,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(), AccessScope.INSTANCE, null,
                admin.getId());
        row.setId(UUID.randomUUID());
        row.setGrantedAt(Instant.now());
        row.setSeed(false);
        GrantPresetBinding saved = presetBindings.saveAndFlush(row);
        grantMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, lead.getId(),
                admin.getId(), null);
        audit.recordInstanceDurableChange(admin.getId().toString(), FirstRunContentSeeder.AUDIT_EXEC_SEED,
                FirstRunContentSeeder.AUDIT_RESOURCE_ROLE_BINDING, saved.getId().toString(),
                "{\"roleId\":\"" + FirstRunContentSeeder.WS_RUNNER_ID + "\",\"bindingId\":\"" + saved.getId()
                        + "\",\"principalId\":\"" + lead.getId() + "\",\"result\":\"bound\",\"source\":\"first-run-seed\"}");
        logger.info("seed-content: granted instance WS_RUNNER exec reach to Lead principalId={} bindingId={}",
                lead.getId(), saved.getId());
    }
    void seedDefaultAgentSet(User admin) {
        if (configService.envOverridden(FirstRunContentSeeder.DEFAULT_SET_DOMAIN).containsKey(FirstRunContentSeeder.DEFAULT_SET_KEY)) {
            owner.warn("seed-content: skipped the default agent set -- " + FirstRunContentSeeder.DEFAULT_SET_DOMAIN + "." + FirstRunContentSeeder.DEFAULT_SET_KEY
                    + " is env-locked, so the seed must not write an instance row it cannot own");
            return;
        }
        if (configService.isAdminLocked(FirstRunContentSeeder.DEFAULT_SET_DOMAIN, FirstRunContentSeeder.DEFAULT_SET_KEY)) {
            owner.warn("seed-content: skipped the default agent set -- " + FirstRunContentSeeder.DEFAULT_SET_DOMAIN + "." + FirstRunContentSeeder.DEFAULT_SET_KEY
                    + " is administrator-locked");
            return;
        }
        if (!configService.layerEntries("instance", FirstRunContentSeeder.DEFAULT_SET_DOMAIN, null, null)
                .getOrDefault(FirstRunContentSeeder.DEFAULT_SET_KEY, "").isBlank()) {
            return;
        }
        List<String> ids = new ArrayList<>();
        String leadId = null;
        for (String name : defaultRosterNames()) {
            for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
                if (name.equals(subject.getName())) {
                    ids.add(subject.getId().toString());
                    if (FirstRunContentSeeder.LEAD_NAME.equals(name)) {
                        leadId = subject.getId().toString();
                    }
                    break;
                }
            }
        }
        if (ids.isEmpty()) {
            owner.warn("seed-content: skipped the default agent set -- no seeded subject was found to put in it");
            return;
        }
        StringBuilder value = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                value.append(',');
            }
            String role = guardName(ids.get(i), admin) ? "GUARD" : "MEMBER";
            value.append("{\"principalKind\":\"AGENT\",\"role\":\"").append(role)
                    .append("\",\"principalId\":\"").append(ids.get(i)).append('"');
            if (ids.get(i).equals(leadId) && !"GUARD".equals(role)) {
                value.append(",\"deliveryDefaults\":[\"to\"]");
            }
            value.append('}');
        }
        value.append(']');
        configService.putLayer("instance", FirstRunContentSeeder.DEFAULT_SET_DOMAIN,
                Map.of(FirstRunContentSeeder.DEFAULT_SET_KEY, value.toString()), "first-run-seed", null, null);
        logger.info("seed-content: seeded the instance default agent set entries={} domain={}.{}",
                ids.size(), FirstRunContentSeeder.DEFAULT_SET_DOMAIN, FirstRunContentSeeder.DEFAULT_SET_KEY);
    }
    void seedDefaultAgentPrincipalId(User admin) {
        String key = "defaultAgentPrincipalId";
        if (configService.envOverridden("agent-config").containsKey(key)) {
            owner.warn("seed-content: skipped the default Agent -- agent-config." + key + " is env-locked");
            return;
        }
        if (configService.isAdminLocked("agent-config", key)) {
            owner.warn("seed-content: skipped the default Agent -- agent-config." + key
                    + " is administrator-locked");
            return;
        }
        if (FirstRunSeedJournal.trimToNull(configService.instanceValue("agent-config", key)) != null) {
            return;
        }
        for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(admin.getId().toString())) {
            if (FirstRunContentSeeder.LEAD_NAME.equals(subject.getName())) {
                configService.putLayer("instance", "agent-config",
                        Map.of(key, subject.getId().toString()), "first-run-seed", null, null);
                logger.info("seed-content: seeded defaultAgentPrincipalId principalId={}", subject.getId());
                return;
            }
        }
        owner.warn("seed-content: skipped the default Agent -- the seeded Lead subject was not found");
    }
    static List<String> seedSubjectNames() {
        List<String> names = new ArrayList<>();
        names.add(FirstRunContentSeeder.LEAD_NAME);
        names.addAll(FirstRunContentSeeder.WORKER_NAMES);
        return List.copyOf(names);
    }
    static List<String> defaultRosterNames() {
        List<String> names = new ArrayList<>(seedSubjectNames());
        for (FirstRunContentSeeder.GuardSeed guard : FirstRunContentSeeder.GUARD_SEEDS) {
            names.add(guard.name());
        }
        return List.copyOf(names);
    }
    boolean guardName(String principalId, User admin) {
        for (FirstRunContentSeeder.GuardSeed guard : FirstRunContentSeeder.GUARD_SEEDS) {
            AgentPrincipal subject = guardPrincipal(admin, guard);
            if (subject != null && subject.getId().toString().equals(principalId)) {
                return true;
            }
        }
        return false;
    }
    AgentPrincipal seedSubject(User admin, String name, FirstRunSeedModelIntent.Intent intent) {
        String adminId = admin.getId().toString();
        for (AgentPrincipal existing : agentPrincipals.findByCreatedByUserId(adminId)) {
            if (name.equals(existing.getName())) {
                return existing;
            }
        }
        String provider = intent.provider();
        String model = intent.model();
        AgentPrincipal created = agentPrincipalService.createPrincipalFromTemplate(adminId, name, null,
                provider, model, null, null, null, null, null);
        created = agentPrincipalService.seedPersona(created.getId(),
                UUID.nameUUIDFromBytes(("first-run-persona:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString(),
                personaFor(name));
        logger.info("seed-content: seeded the subject name={} id={} model={}/{}", name, created.getId(),
                provider, model);
        return created;
    }
    static String personaFor(String name) {
        String resource = FirstRunContentSeeder.LEAD_NAME.equals(name)
                ? FirstRunContentSeeder.LEAD_PERSONA_RESOURCE
                : "WorkerA".equals(name) ? FirstRunContentSeeder.WORKER_A_PERSONA_RESOURCE : FirstRunContentSeeder.WORKER_B_PERSONA_RESOURCE;
        try {
            return new ClassPathResource(resource)
                    .getContentAsString(StandardCharsets.UTF_8).trim();
        } catch (IOException failure) {
            throw new IllegalStateException("First-run seed persona resource is missing: " + resource,
                    failure);
        }
    }
    FirstRunSeedModelIntent.Intent modelIntent(ProviderConnection connection) {
        String providerId = connection == null
                ? FirstRunContentSeeder.SEED_CONNECTIONS.get(0).providerId()
                : connection.getProviderId();
        try {
            return FirstRunSeedModelIntent.fromCatalog(providerCatalog, providerId);
        } catch (IllegalArgumentException unknownProvider) {
            logger.warn("seed-content: model intent 待绑定 -- provider '{}' is not in the catalog",
                    providerId);
            return FirstRunSeedModelIntent.Intent.pending();
        }
    }
}
