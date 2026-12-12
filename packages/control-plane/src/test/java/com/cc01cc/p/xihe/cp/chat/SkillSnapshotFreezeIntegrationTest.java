package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateSourceService;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import com.cc01cc.p.xihe.cp.skill.SkillBindingRepository;
import com.cc01cc.p.xihe.cp.skill.Skill;
import com.cc01cc.p.xihe.cp.skill.SkillBinding;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSourceService;
import com.cc01cc.p.xihe.cp.skill.SkillRepository;
import com.cc01cc.p.xihe.cp.skill.SkillTokenEstimator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class SkillSnapshotFreezeIntegrationTest extends AbstractIntegrationTest {
    private static final String COMPONENT_ID = "5f0d1f5e-1111-4111-8111-000000000001";
    @Autowired
    private ChatSubmissionService submissionService;
    @Autowired
    private ChatRunReadService chatRunReadService;
    @Autowired
    private ChatRunRepository chatRuns;
    @Autowired
    private SessionRepository sessions;
    @Autowired
    private UserRepository users;
    @Autowired
    private AgentPrincipalRepository principals;
    @Autowired
    private WorkspaceAgentRepository members;
    @Autowired
    private ProviderConnectionRepository connections;
    @Autowired
    private SkillRepository skills;
    @Autowired
    private SkillBindingRepository bindings;
    @Autowired
    private ApiRequestTemplateService templates;
    @Autowired
    private BranchPathService branchPathService;
    @Autowired
    private ContextTemplateSourceService contextSources;
    @Autowired
    private SessionGrantService sessionGrants;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoSpyBean
    private SkillCatalogSourceService skillCatalog;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.JwtTokenProvider jwtTokenProvider;
    @BeforeEach
    void clearSeededLibraries() {
        bindings.deleteAll();
        skills.deleteAll();
    }
    @Test
    void aBoundSkillIsFrozenEvenWhenTheTemplateCarriesNoListingComponent() {
        Fixture fixture = fixtureWithoutListingComponent("no-component");
        UUID alpha = insertSkill(fixture, "alpha", "desc of alpha");
        bindToPrincipal(fixture, alpha);
        String runId = submit(fixture, "no component message");
        JsonNode snapshot = chatRuns.findById(UUID.fromString(runId)).orElseThrow().getSkillsSnapshot();
        assertFalse(SkillCatalogSnapshotService.isAbsent(snapshot),
                "a bound skill must freeze a real listing, not the '{}' default: " + snapshot);
        assertEquals(SkillCatalogSnapshotService.VERSION, snapshot.path("version").asInt());
        assertEquals(SkillCatalogSourceService.STATUS_READY, snapshot.path("status").asText());
        assertEquals(SkillCatalogSnapshotService.SNAPSHOT_SOURCE_FROZEN,
                snapshot.path("snapshotSource").asText());
        assertEquals(SkillCatalogSourceService.DEFAULT_MAX_SKILLS, snapshot.path("maxSkills").asInt(),
                "no component means the frozen defaults, not 'no listing'");
        assertEquals(1, snapshot.path("items").size(), snapshot.toString());
        assertEquals("alpha", snapshot.path("items").get(0).path("name").asText());
        assertEquals(40, snapshot.path("maxSkills").asInt());
    }
    @Test
    void aRunWithoutBindingsStillCapturesNothing() {
        Fixture fixture = fixtureWithoutListingComponent("no-binding");
        String runId = submit(fixture, "nothing bound");
        JsonNode snapshot = chatRuns.findById(UUID.fromString(runId)).orElseThrow().getSkillsSnapshot();
        assertTrue(SkillCatalogSnapshotService.isAbsent(snapshot),
                "no binding means no capture: " + snapshot);
    }
    @Test
    void admissionFreezesTheListingAndAResolveIsNeverConsultedAtRenderTime() {
        Fixture fixture = fixture("freeze");
        UUID alpha = insertSkill(fixture, "alpha", "desc of alpha");
        bind(fixture, alpha);
        String runId = submit(fixture, "freeze message");
        JsonNode snapshot = chatRuns.findById(UUID.fromString(runId)).orElseThrow().getSkillsSnapshot();
        assertEquals(SkillCatalogSnapshotService.VERSION, snapshot.path("version").asInt());
        assertEquals("ready", snapshot.path("status").asText());
        assertEquals(SkillCatalogSourceService.SOURCE, snapshot.path("source").asText());
        assertEquals(SkillCatalogSnapshotService.SNAPSHOT_SOURCE_FROZEN,
                snapshot.path("snapshotSource").asText());
        assertEquals(40, snapshot.path("maxSkills").asInt());
        assertTrue(snapshot.path("capturedAt").isTextual());
        assertEquals(1, snapshot.path("items").size());
        JsonNode item = snapshot.path("items").get(0);
        assertEquals("alpha", item.path("name").asText());
        assertTrue(item.path("qualifiedName").asText().startsWith("user:instance:instance:alpha"),
                item.path("qualifiedName").asText());
        assertEquals(64, item.path("contentHash").asText().length());
        assertFalse(item.has("body"), "D28-35: the snapshot records the listing, never the body");
        assertTrue(item.hasNonNull("skillId"));
        clearInvocations(skillCatalog);
        assertEquals(alpha.toString(), item.path("skillId").asText(),
                "the frozen row and the rendered row must name the same skill id");
        assertEquals(List.of("alpha — desc of alpha [skillId=" + alpha + "]"), listingOf(runId, fixture));
        verify(skillCatalog, never()).resolve(any());
        verify(skillCatalog, never()).resolveListing(any());
    }
    @Test
    void bindingChangesAfterAdmissionCannotChangeTheRunsListing() {
        Fixture fixture = fixture("frozen-bytes");
        UUID alpha = insertSkill(fixture, "alpha", "desc of alpha");
        bind(fixture, alpha);
        String runId = submit(fixture, "frozen message");
        List<String> frozen = listingOf(runId, fixture);
        assertEquals(List.of("alpha — desc of alpha [skillId=" + alpha + "]"), frozen);
        bind(fixture, insertSkill(fixture, "beta", "desc of beta"));
        assertEquals(frozen, listingOf(runId, fixture), "adding a binding must not change this Run");
        bindings.deleteAll(bindings.findAll().stream()
                .filter(binding -> binding.getSkillId().equals(alpha)).toList());
        List<String> live = skillCatalog.resolve(SkillCatalogSourceService.Request.of(null,
                fixture.user().getId(), fixture.workspace().getId())).items();
        assertTrue(live.stream().noneMatch(line -> line.startsWith("alpha")), live.toString());
        assertEquals(frozen, listingOf(runId, fixture),
                "deleting the binding must not change this Run either — the snapshot is the read source");
    }
    @Test
    void aBindingAddedAfterRunAIsAbsentFromAAndPresentInB() {
        Fixture fixture = fixture("two-runs");
        UUID alpha = insertSkill(fixture, "alpha", "desc of alpha");
        bind(fixture, alpha);
        String runA = submit(fixture, "run A");
        UUID beta = insertSkill(fixture, "beta", "desc of beta");
        bind(fixture, beta);
        assertEquals(List.of("alpha — desc of alpha [skillId=" + alpha + "]"), listingOf(runA, fixture));
        terminalize(runA);
        String runB = submit(fixture, "run B");
        List<String> listingB = listingOf(runB, fixture);
        assertTrue(listingB.contains("beta — desc of beta [skillId=" + beta + "]"),
                listingB.toString());
        assertTrue(listingB.contains("alpha — desc of alpha [skillId=" + alpha + "]"),
                listingB.toString());
    }
    @Test
    void aContinuationChildInheritsTheFrozenListingNotTheNewBindings() {
        Fixture fixture = fixture("continuation");
        bind(fixture, insertSkill(fixture, "alpha", "desc of alpha"));
        String runA = submit(fixture, "parent run");
        List<String> parentListing = listingOf(runA, fixture);
        bind(fixture, insertSkill(fixture, "beta", "desc of beta"));
        ChatRun parent = chatRuns.findById(UUID.fromString(runA)).orElseThrow();
        ChatRun child = new ChatRun(UUID.randomUUID().toString(), parent.getSessionId(),
                parent.getUserId(), parent.getWorkspaceId(), "child-key", "child-hash",
                parent.getProvider(), parent.getModel(), parent.getToolMode(), "accepted");
        child.setBranchId(parent.getBranchId());
        child.setContextTemplateSnapshot(parent.getContextTemplateSnapshot());
        child.setSkillsSnapshot(SkillCatalogSnapshotService.inherited(parent.getSkillsSnapshot()));
        chatRuns.saveAndFlush(child);
        sessionGrants.freezeForRun(child.getId().toString(), child.getSessionId(),
                parent.getAgentPrincipalId());
        assertEquals(SkillCatalogSnapshotService.SNAPSHOT_SOURCE_INHERITED,
                child.getSkillsSnapshot().path("snapshotSource").asText());
        assertEquals(parentListing, listingOf(child.getId().toString(), fixture),
                "the child must see exactly what its parent saw");
        assertTrue(listingOf(child.getId().toString(), fixture).stream()
                        .noneMatch(line -> line.startsWith("beta — desc of beta")),
                "a binding added while the parent ran must not reach the child: "
                        + listingOf(child.getId().toString(), fixture));
    }
    @Test
    void anOversizedListingIsRecordedAsFailedAndTheRunStillExists() {
        Fixture fixture = fixture("oversize", 200);
        for (int index = 0; index < 70; index++) {
            bind(fixture, insertSkill(fixture, "bulk-" + index, "d".repeat(1024)));
        }
        String runId = submit(fixture, "oversize message");
        ChatRun run = chatRuns.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(SkillCatalogSourceService.STATUS_FAILED,
                run.getSkillsSnapshot().path("status").asText());
        assertEquals(SkillCatalogSnapshotService.DIAG_TOO_LARGE,
                run.getSkillsSnapshot().path("diagnostics").get(0).asText());
        assertEquals(0, run.getSkillsSnapshot().path("items").size());
        assertEquals("accepted", run.getStatus(),
                "the snapshot is a record: it must never block the Run it describes");
    }
    @Test
    @SuppressWarnings("unchecked")
    void theRunReadFaceReplaysTheFrozenListing() {
        Fixture fixture = fixture("read-face");
        bind(fixture, insertSkill(fixture, "alpha", "desc of alpha"));
        String runId = submit(fixture, "read face message");
        ResponseEntity<Map<String, Object>> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId, HttpMethod.GET,
                new HttpEntity<>(authorization(fixture)), new org.springframework.core.ParameterizedTypeReference<>() { });
        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> snapshot = (Map<String, Object>) response.getBody().get("skillsSnapshot");
        assertNotNull(snapshot, "a Run admitted with a captured listing must replay it");
        assertEquals(SkillCatalogSnapshotService.VERSION, snapshot.get("version"));
        assertEquals("ready", snapshot.get("status"));
        assertEquals(SkillCatalogSourceService.SOURCE, snapshot.get("source"));
        assertEquals(SkillCatalogSnapshotService.SNAPSHOT_SOURCE_FROZEN, snapshot.get("snapshotSource"));
        assertEquals(40, snapshot.get("maxSkills"));
        assertEquals(Boolean.FALSE, snapshot.get("truncated"));
        assertNotNull(snapshot.get("capturedAt"));
        assertTrue(((List<?>) snapshot.get("items")).size() == 1);
        Map<String, Object> item = (Map<String, Object>) ((List<?>) snapshot.get("items")).getFirst();
        assertEquals("alpha", item.get("name"));
        assertEquals("desc of alpha", item.get("description"));
        assertEquals("e".repeat(64), item.get("contentHash"));
        assertFalse(item.containsKey("body"), "D28-35: the replay never carries the skill body");
        assertEquals(Map.of("subjectType", "user", "scopeType", "instance",
                "definitionScopeType", "instance"), item.get("tier"));
    }
    @Test
    void aPreM2aRunReadsBackWithANullSnapshot() {
        Fixture fixture = fixture("read-face-absent");
        ChatRun legacy = new ChatRun(UUID.randomUUID().toString(),
                fixture.session().getId().toString(), fixture.user().getId().toString(),
                fixture.workspace().getId().toString(), "legacy-key", "legacy-hash",
                "provider", "model", "none", "succeeded");
        legacy.setBranchId(branchPathService.ensureRootBranchId(fixture.session().getId().toString()));
        chatRuns.saveAndFlush(legacy);
        assertTrue(SkillCatalogSnapshotService.isAbsent(legacy.getSkillsSnapshot()),
                "the column default {} is the pre-M2a state this test describes");
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + legacy.getId(), HttpMethod.GET,
                new HttpEntity<>(authorization(fixture)), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(),
                "a Run without a snapshot must stay readable, not become a 500");
        assertTrue(response.getBody().containsKey("skillsSnapshot"),
                "the key is present with a null value: 'not captured' is an answer, not a missing field");
        assertNull(response.getBody().get("skillsSnapshot"));
    }
    private org.springframework.http.HttpHeaders authorization(Fixture fixture) {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setBearerAuth(jwtTokenProvider.createAccessToken(
                fixture.user().getId().toString(), fixture.user().getEmail(), "USER",
                fixture.workspace().getId().toString(), 0));
        return headers;
    }
    private record Fixture(User user, Workspace workspace, Session session, AgentPrincipal principal) {
    }
    private Fixture fixture(String prefix) {
        return fixture(prefix, 40);
    }
    private Fixture fixtureWithoutListingComponent(String prefix) {
        return fixture(prefix, 40, false);
    }
    private Fixture fixture(String prefix, int maxSkills) {
        return fixture(prefix, maxSkills, true);
    }
    private Fixture fixture(String prefix, int maxSkills, boolean withListingComponent) {
        User user = users.save(new User(prefix + "-" + UUID.randomUUID() + "@skill-snapshot.test",
                "hash", "Skill snapshot"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(prefix + " Workspace",
                user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);
        AgentPrincipal principal = savePrincipal(user);
        members.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        Session session = new Session(workspace.getId().toString(), user.getId().toString(),
                prefix + " Session");
        session.setId(UUID.randomUUID());
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(connections, "USER",
                user.getId().toString(), "chat-" + session.getId());
        ChatBindingTestSupport.bind(session, connection, templates);
        String templateId = UUID.randomUUID().toString();
        publishUserTemplate(user, templateId, maxSkills, withListingComponent);
        session.setContextTemplateLayer("user");
        session.setContextTemplateId(UUID.fromString(templateId));
        session.setContextTemplateVersion(1);
        Session persisted = sessions.saveAndFlush(session);
        bindPrimaryParticipant(persisted.getId().toString(), principal.getId().toString());
        return new Fixture(user, workspace, persisted, principal);
    }
    private void publishUserTemplate(User user, String templateId, int maxSkills,
                                     boolean withListingComponent) {
        ObjectNode template = objectMapper.createObjectNode();
        template.put("id", templateId);
        template.put("version", 1);
        template.put("name", "skill snapshot fixture");
        template.put("description", "fixture");
        template.put("apiTypeId", "openai-chat-completions");
        template.put("apiTypeVersion", 1);
        template.put("status", "published");
        template.put("bodySource", "{\"model\":\"${xh.model}\","
                + "\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},"
                + "\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],"
                + "\"tools\":[\"${xh.tools}\"],\"stream\":true}");
        if (withListingComponent) {
            ObjectNode component = template.putArray("components").addObject();
            component.put("instanceId", COMPONENT_ID);
            component.put("type", "skill_catalog");
            component.put("enabled", true);
            component.putObject("config").put("maxSkills", maxSkills).put("includeDescriptions", true)
                    .put("sort", "binding");
        }
        try {
            String templatesJson = objectMapper.writeValueAsString(
                    objectMapper.createArrayNode().add(template));
            TenantContext.setUserId(user.getId().toString());
            templates.putLayer("user", Map.of("templates", templatesJson),
                    user.getId().toString(), user.getId(), null);
        } catch (tools.jackson.core.JacksonException serializationFailure) {
            throw new IllegalStateException("Unable to serialize the fixture template", serializationFailure);
        } finally {
            TenantContext.clear();
        }
    }
    private AgentPrincipal savePrincipal(User user) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName("skill snapshot principal " + UUID.randomUUID());
        principal.setCreatedByUserId(user.getId().toString());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        return principals.saveAndFlush(principal);
    }
    private UUID insertSkill(Fixture fixture, String name, String description) {
        Skill skill = new Skill();
        skill.setName(name);
        skill.setDefinitionScopeType(Skill.DEFINITION_SCOPE_INSTANCE);
        skill.setDescription(description);
        skill.setBody("body text");
        skill.setBodyTokensEst(SkillTokenEstimator.estimate("body text"));
        skill.setOversize(false);
        skill.setAttachments(objectMapper.createArrayNode());
        skill.setTrusted(false);
        skill.setSourcePath(".agents/skills/" + name + "/SKILL.md");
        skill.setContentHash("e".repeat(64));
        skill.setCreatedByUserId(fixture.user().getId());
        return skills.saveAndFlush(skill).getId();
    }
    private void bind(Fixture fixture, UUID skillId) {
        SkillBinding binding = new SkillBinding();
        binding.setSkillId(skillId);
        binding.setSubjectType(SkillBinding.SUBJECT_USER);
        binding.setSubjectId(fixture.user().getId());
        binding.setScopeType(SkillBinding.SCOPE_INSTANCE);
        binding.setCreatedByUserId(fixture.user().getId());
        bindings.saveAndFlush(binding);
    }
    private void bindToPrincipal(Fixture fixture, UUID skillId) {
        SkillBinding binding = new SkillBinding();
        binding.setSkillId(skillId);
        binding.setSubjectType(SkillBinding.SUBJECT_AGENT_PRINCIPAL);
        binding.setSubjectId(fixture.principal().getId());
        binding.setScopeType(SkillBinding.SCOPE_INSTANCE);
        binding.setCreatedByUserId(fixture.user().getId());
        bindings.saveAndFlush(binding);
    }
    private String submit(Fixture fixture, String content) {
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submissionService.create(runId, sessionId, fixture.user().getId().toString(),
                fixture.workspace().getId().toString(),
                branchPathService.ensureRootBranchId(sessionId),
                "idem-" + runId, "request-hash", "provider", "model", "none", null, null,
                "lease-owner", UUID.randomUUID().toString(), content, "[]", List.of());
        return runId;
    }
    private void terminalize(String runId) {
        ChatRun run = chatRuns.findById(UUID.fromString(runId)).orElseThrow();
        run.setStatus("succeeded");
        chatRuns.saveAndFlush(run);
    }
    @SuppressWarnings("unchecked")
    private List<String> listingOf(String runId, Fixture fixture) {
        ChatRunReadService.ExecutionRun execution = chatRunReadService.findExecutionRun(runId).orElseThrow();
        Session session = sessions.findById(fixture.session().getId()).orElseThrow();
        Map<String, Object> sources = contextSources.resolve(execution.context(), session);
        assertNotNull(sources.get(COMPONENT_ID), sources.keySet().toString());
        return (List<String>) ((Map<String, Object>) sources.get(COMPONENT_ID)).get("items");
    }
}
