package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import com.cc01cc.p.xihe.cp.skill.Skill;
import com.cc01cc.p.xihe.cp.skill.SkillBinding;
import com.cc01cc.p.xihe.cp.skill.SkillBindingRepository;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2223: a Run's frozen capability set, permission snapshot and principal stamp all belong to
 * the Agent that will answer it. A default-TO identity is never a substitute for an explicitly
 * targeted wake/spawn/continuation.
 *
 * <p>The regression these tests pin is concrete: {@code createScheduled} used to persist with no
 * responder, so admission froze the Session's default TO (Lead). {@code wakeupAs} then rewrote
 * {@code chat_runs.agent_principal_id} to WorkerA after the fact, leaving the row stamped as
 * WorkerA while its {@code skills_snapshot}, permission root and run grant still described Lead.
 * The target participant id is now passed into admission before persistence, so every frozen fact
 * and the stamp resolve from one target.</p>
 */
class SkillSnapshotPrincipalContrastTest extends AbstractIntegrationTest {

    private static final String COMPONENT_ID = "6a0d1f5e-3333-4333-8333-000000000003";

    @Autowired
    private ChatSubmissionService submissionService;

    @Autowired
    private SessionWakeupService wakeupService;

    @Autowired
    private ChatRunRepository chatRuns;

    @Autowired
    private SessionRepository sessions;

    @Autowired
    private SessionParticipantRepository participants;

    @Autowired
    private UserRepository users;

    @Autowired
    private AgentPrincipalRepository principals;

    @Autowired
    private WorkspaceAgentRepository members;

    @Autowired
    private ProviderConnectionRepository connections;

    @Autowired
    private ApiRequestTemplateService templates;

    @Autowired
    private SessionGrantService sessionGrants;

    @Autowired
    private SkillRepository skills;

    @Autowired
    private SkillBindingRepository bindings;

    @Autowired
    private McpInvocationRepository invocations;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SkillCatalogSourceService skillCatalog;

    @Autowired
    private BranchPathService branchPathService;

    @BeforeEach
    void clearSeededLibraries() {
        bindings.deleteAll();
        skills.deleteAll();
    }

    /** A spawned child freezes and stamps the same target principal its child Session answers as. */
    @Test
    void aSpawnChildRunFreezesItsListingUnderTheTargetAgent() {
        Fixture fixture = fixture("spawn-principal");
        bind(fixture, insertSkill(fixture, "session-agent-skill", "agent scoped"),
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.sessionPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);
        bind(fixture, insertSkill(fixture, "user-wide-skill", "user scoped"),
                SkillBinding.SUBJECT_USER, fixture.user().getId(), SkillBinding.SCOPE_INSTANCE);

        ParentFixture parent = parentRun(fixture);
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.runId(), parent.toolCallId());

        ChatRun childRun = chatRuns.findById(UUID.fromString(child.runId())).orElseThrow();
        // The child Session's default-TO target is the one identity admission uses for the stamp,
        // skills listing and permission snapshot.
        assertEquals(fixture.sessionPrincipal().getId(), childRun.getAgentPrincipalId(),
                "spawn runs carry the Session-bound principal for dispatch context (BL-280)");
        assertEquals(fixture.sessionPrincipal().getId(),
                participants.defaultToPrincipalId(UUID.fromString(childRun.getSessionId())).orElse(null),
                "the child Session runs as the parent Session's PRIMARY participant");

        List<String> frozen = snapshotNames(childRun);
        assertTrue(frozen.contains("session-agent-skill"), frozen.toString());
        assertTrue(frozen.contains("user-wide-skill"), frozen.toString());

        // A null principal can only see the USER tier; the target stamp is what makes the AGENT
        // binding visible.
        List<String> legacyLive = liveNames(
                SkillCatalogSourceService.Request.of(null, fixture.user().getId(),
                        fixture.workspace().getId()));
        assertFalse(legacyLive.contains("session-agent-skill"),
                "under the old semantics the spawned child's model saw no agent-scoped skill: "
                        + legacyLive);
        assertTrue(legacyLive.contains("user-wide-skill"),
                "the USER tier was visible before and still is: " + legacyLive);
    }

    /** task-2223: a targeted wake freezes and stamps the target Agent, never the default TO. */
    @Test
    void aWakeupAsRunFreezesTheTargetAgentsListing() {
        Fixture fixture = fixture("wakeup-principal");
        bind(fixture, insertSkill(fixture, "session-agent-skill", "agent scoped"),
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.sessionPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);
        bind(fixture, insertSkill(fixture, "responder-skill", "responder scoped"),
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.responderPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);

        SessionWakeupService.WakeupResult result = wakeupService.wakeupAs(
                fixture.session().getId().toString(), fixture.user().getId().toString(),
                fixture.workspace().getId().toString(), "wake as the mentioned participant",
                "wakeup-principal-" + UUID.randomUUID(), fixture.responderPrincipal().getId(), "mention",
                null);
        assertTrue(result.started(), "the idle Session admits the wake-up Run");
        assertNotNull(result.runId());

        ChatRun run = chatRuns.findById(result.runId()).orElseThrow();
        assertEquals(fixture.responderPrincipal().getId(), run.getAgentPrincipalId(),
                "the target is stamped by admission, not rewritten after freeze");

        List<String> frozen = snapshotNames(run);
        assertEquals(List.of("responder-skill"), frozen,
                "the frozen listing must describe the run's target Agent");
    }

    /**
     * The real P0 shape: one message targets Lead and WorkerA. Each Run must freeze its own target's
     * capability set and carry the matching principal stamp.
     */
    @Test
    void multipleTargetsFreezeEachTargetsOwnSkillAndStamp() {
        Fixture fixture = fixture("multi-target");
        UUID leadSkill = insertSkill(fixture, "lead-skill", "lead scoped");
        UUID workerSkill = insertSkill(fixture, "worker-skill", "worker scoped");
        bind(fixture, leadSkill,
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.sessionPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);
        bind(fixture, workerSkill,
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.responderPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);

        ChatRun leadRun = chatRuns.findById(UUID.fromString(submitAs(
                fixture, fixture.sessionParticipantId(), "message for Lead"))).orElseThrow();
        assertEquals(fixture.sessionPrincipal().getId(), leadRun.getAgentPrincipalId());
        assertEquals(List.of("lead-skill"), snapshotNames(leadRun));

        ChatRun workerRun = wakeAs(fixture);
        assertEquals(fixture.responderPrincipal().getId(), workerRun.getAgentPrincipalId());
        assertEquals(List.of("worker-skill"), snapshotNames(workerRun),
                "WorkerA must not inherit Lead's skills from admission");
        assertEquals(Set.of(leadSkill), sessionGrants.allowedSkillIds(
                leadRun.getId().toString(), fixture.session().getId().toString()).orElseThrow());
        assertEquals(Set.of(workerSkill), sessionGrants.allowedSkillIds(
                workerRun.getId().toString(), fixture.session().getId().toString()).orElseThrow());
    }

    /** No WorkerA binding means no captured listing, never the default TO's listing. */
    @Test
    void aWorkerWithoutBindingsDoesNotInheritLeadSkills() {
        Fixture fixture = fixture("worker-empty");
        bind(fixture, insertSkill(fixture, "lead-skill", "lead scoped"),
                SkillBinding.SUBJECT_AGENT_PRINCIPAL, fixture.sessionPrincipal().getId(),
                SkillBinding.SCOPE_INSTANCE);

        ChatRun leadRun = chatRuns.findById(UUID.fromString(submitAs(
                fixture, fixture.sessionParticipantId(), "message for Lead"))).orElseThrow();
        assertEquals(List.of("lead-skill"), snapshotNames(leadRun));

        ChatRun workerRun = wakeAs(fixture);
        assertEquals(fixture.responderPrincipal().getId(), workerRun.getAgentPrincipalId());
        assertTrue(SkillCatalogSnapshotService.isAbsent(workerRun.getSkillsSnapshot()),
                "no WorkerA binding must stay 'not captured', not Lead's listing: "
                        + workerRun.getSkillsSnapshot());
        assertEquals(Set.of(), sessionGrants.allowedSkillIds(
                workerRun.getId().toString(), fixture.session().getId().toString()).orElseThrow());
    }

    // ---------------------------------------------------------------------------------------------
    // fixture
    // ---------------------------------------------------------------------------------------------

    private record Fixture(User user, Workspace workspace, Session session,
                           AgentPrincipal sessionPrincipal, AgentPrincipal responderPrincipal,
                           UUID sessionParticipantId, UUID responderParticipantId) {
    }

    private record ParentFixture(String runId, String toolCallId) {
    }

    private Fixture fixture(String prefix) {
        User user = users.save(new User(prefix + "-" + UUID.randomUUID() + "@skill-principal.test",
                "hash", "Skill principal contrast"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(prefix + " Workspace",
                user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);
        AgentPrincipal sessionPrincipal = savePrincipal(user, prefix + " session principal");
        AgentPrincipal responderPrincipal = savePrincipal(user, prefix + " responder principal");
        members.saveAndFlush(new WorkspaceAgent(sessionPrincipal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        members.saveAndFlush(new WorkspaceAgent(responderPrincipal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));

        Session session = new Session(workspace.getId().toString(), user.getId().toString(),
                prefix + " Session");
        session.setId(UUID.randomUUID());
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(connections, "USER",
                user.getId().toString(), "principal-contrast-" + session.getId());
        session.setModelProvider("custom-openai-compatible");
        session.setModelName("wire-model");
        session.setProviderConnectionId(connection.getId().toString());
        session.setConnectionRevision(connection.getRevision());
        // A published user template carrying the listing component is what admission snapshots, so
        // the capture path has a component to freeze (same fixture shape as the M2a freeze suite).
        String templateId = UUID.randomUUID().toString();
        publishUserTemplate(user, templateId);
        session.setContextTemplateLayer("user");
        session.setContextTemplateId(UUID.fromString(templateId));
        session.setContextTemplateVersion(1);
        Session persisted = sessions.saveAndFlush(session);
        bindPrimaryParticipant(persisted.getId().toString(), sessionPrincipal.getId().toString());
        UUID sessionParticipantId = sessionParticipantService.participantIdForPrincipal(
                persisted.getId(), sessionPrincipal.getId()).orElseThrow();
        SessionParticipant responder = new SessionParticipant(
                persisted.getId(), SessionParticipant.KIND_AGENT, responderPrincipal.getId(),
                SessionParticipant.ROLE_MEMBER, 20,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        responder = participants.saveAndFlush(responder);
        return new Fixture(user, workspace, persisted, sessionPrincipal, responderPrincipal,
                sessionParticipantId, responder.getId());
    }

    private ParentFixture parentRun(Fixture fixture) {
        ChatRun parent = new ChatRun(UUID.randomUUID().toString(),
                fixture.session().getId().toString(), fixture.user().getId().toString(),
                fixture.workspace().getId().toString(), "spawn-principal-parent-" + UUID.randomUUID(),
                "spawn-principal-hash", "provider", "model", "workspace", "running");
        parent.setAgentPrincipalId(fixture.sessionPrincipal().getId());
        chatRuns.saveAndFlush(parent);
        sessionGrants.freezeForRun(parent.getId().toString(), parent.getSessionId(),
                parent.getAgentPrincipalId());
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(invocations, fixture.session().getId().toString(),
                parent.getId().toString(), fixture.workspace().getId().toString(),
                fixture.user().getId().toString(), toolCallId,
                ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"sub-task\"}");
        return new ParentFixture(parent.getId().toString(), toolCallId);
    }

    private ChatSubmissionService.SpawnResult spawnDirect(String parentRunId, String toolCallId) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parentRunId, toolCallId);
        return submissionService.createSpawnFromParent(parentRunId, toolCallId,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
    }

    private String submitAs(Fixture fixture, UUID responderParticipantId, String content) {
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submissionService.create(runId, sessionId, fixture.user().getId().toString(),
                fixture.workspace().getId().toString(),
                branchPathService.ensureRootBranchId(sessionId),
                "idem-" + runId, "request-hash", "provider", "model", "none",
                null, null, "lease-owner", UUID.randomUUID().toString(), content, "[]", List.of(),
                responderParticipantId.toString());
        return runId;
    }

    private ChatRun wakeAs(Fixture fixture) {
        SessionWakeupService.WakeupResult result = wakeupService.wakeupAs(
                fixture.session().getId().toString(), fixture.user().getId().toString(),
                fixture.workspace().getId().toString(), "wake the second target",
                "wakeup-principal-" + UUID.randomUUID(), fixture.responderPrincipal().getId(),
                "mention", null);
        assertTrue(result.started(), "the Session admits the targeted wake");
        return chatRuns.findById(result.runId()).orElseThrow();
    }

    private void publishUserTemplate(User user, String templateId) {
        ObjectNode template = objectMapper.createObjectNode();
        template.put("id", templateId);
        template.put("version", 1);
        template.put("name", "skill principal contrast fixture");
        template.put("description", "fixture");
        template.put("apiTypeId", "openai-chat-completions");
        template.put("apiTypeVersion", 1);
        template.put("status", "published");
        template.put("bodySource", "{\"model\":\"${xh.model}\","
                + "\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},"
                + "\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],"
                + "\"tools\":[\"${xh.tools}\"],\"stream\":true}");
        ObjectNode component = template.putArray("components").addObject();
        component.put("instanceId", COMPONENT_ID);
        component.put("type", "skill_catalog");
        component.put("enabled", true);
        component.putObject("config").put("maxSkills", 40).put("includeDescriptions", true)
                .put("sort", "binding");
        try {
            String templatesJson = objectMapper.writeValueAsString(
                    objectMapper.createArrayNode().add(template));
            com.cc01cc.p.xihe.cp.config.TenantContext.setUserId(user.getId().toString());
            templates.putLayer("user", Map.of("templates", templatesJson),
                    user.getId().toString(), user.getId(), null);
        } catch (tools.jackson.core.JacksonException serializationFailure) {
            throw new IllegalStateException("Unable to serialize the fixture template", serializationFailure);
        } finally {
            com.cc01cc.p.xihe.cp.config.TenantContext.clear();
        }
    }

    private AgentPrincipal savePrincipal(User user, String name) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName(name + " " + UUID.randomUUID());
        principal.setCreatedByUserId(user.getId().toString());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        return principals.saveAndFlush(principal);
    }

    private JsonNode capNode() {
        return objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("actionClass", "read"));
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
        skill.setContentHash("f".repeat(64));
        skill.setCreatedByUserId(fixture.user().getId());
        return skills.saveAndFlush(skill).getId();
    }

    private void bind(Fixture fixture, UUID skillId, String subjectType, UUID subjectId,
                      String scopeType) {
        SkillBinding binding = new SkillBinding();
        binding.setSkillId(skillId);
        binding.setSubjectType(subjectType);
        binding.setSubjectId(subjectId);
        binding.setScopeType(scopeType);
        binding.setCreatedByUserId(fixture.user().getId());
        bindings.saveAndFlush(binding);
    }

    /** The listing names a Run was admitted with, read from its frozen snapshot (D28-35/D28-39). */
    private static List<String> snapshotNames(ChatRun run) {
        JsonNode items = run.getSkillsSnapshot().path("items");
        assertTrue(items.isArray() && !items.isEmpty(),
                "the Run must have captured a listing: " + run.getSkillsSnapshot());
        List<String> names = new ArrayList<>();
        items.forEach(item -> names.add(item.path("name").asText()));
        return names;
    }

    /** The pre-M2a read source: live resolution for one principal (D28-40's fallback shape). */
    private List<String> liveNames(SkillCatalogSourceService.Request request) {
        List<String> names = new ArrayList<>();
        for (String line : skillCatalog.resolve(request).items()) {
            names.add(line.split(" — ", 2)[0]);
        }
        return names;
    }
}
