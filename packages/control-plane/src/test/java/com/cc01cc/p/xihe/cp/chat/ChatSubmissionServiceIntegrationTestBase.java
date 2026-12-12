package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class ChatSubmissionServiceIntegrationTestBase extends AbstractIntegrationTest {
    @Autowired
    ChatSubmissionService submissionService;

    @Autowired
    BranchPathService branchPathService;

    @Autowired
    UserRepository userRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    ConfigService configService;

    Session saveBoundChatSession(Session session, User user) {
        ChatBindingTestSupport.bindNewChatConnection(
                session, providerConnectionRepository, apiRequestTemplates, user.getId().toString());
        return sessionRepository.saveAndFlush(session);
    }

    @Autowired
    ChatRunRepository chatRunRepository;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    MessageRepository messageRepository;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    WakeChainService wakeChainService;

    @Autowired
    McpInvocationRepository mcpInvocationRepository;

    @Autowired
    EventStoreService eventStoreService;

    @Autowired
    MessageReadService messageReadService;

    @Autowired
    AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    AuthorizationGrantRepository authorizationGrantRepository;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    ChatRunTerminalService terminalService;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    ObjectMapper objectMapper;

    Session saveEmptySession(User user, Workspace workspace, String title) {
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), title);
        session.setId(UUID.randomUUID());
        return saveBoundChatSession(session, user);
    }

    void assertRefusalCodeSurvivesAllCarriers(String refusalCode) {
        ChatFixture fixture = createChatFixture("tool-refusal");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, fixture.session(), fixture.user(),
                fixture.workspace(), "prompt", fixture.principal().getId().toString());
        String branchId = submission.run().getBranchId();
        String callId = UUID.randomUUID().toString();
        appendToolEvent(fixture, runId, branchId, "tool.called", Map.of(
                "schemaVersion", 2,
                "toolCallId", callId,
                "toolName", "spawn_agent",
                "runId", runId,
                "arguments", Map.of("prompt", "do the subtask")));
        appendToolEvent(fixture, runId, branchId, "tool.result", Map.of(
                "schemaVersion", 2,
                "toolCallId", callId,
                "toolName", "spawn_agent",
                "runId", runId,
                "status", "failed",
                "refusalCode", refusalCode,
                "result", "WORKSPACE-PRIVATE-TOOL-BODY"));
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "", null);
        Message stored = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertTrue(stored.getToolCalls().contains(refusalCode),
                "the durable snapshot must carry " + refusalCode);
        assertFalse(stored.getToolCalls().contains("WORKSPACE-PRIVATE-TOOL-BODY"),
                "the body must never reach the persisted snapshot");
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                fixture.session().getId().toString(), branchId);
        String rootBranchId = branchPathService.resolvePath(fixture.session().getId().toString(), branchId);
        List<Map<String, Object>> messages = messageReadService.listVisibleMessages(
                fixture.session().getId().toString(), fixture.workspace().getId().toString(),
                rootBranchId, visibility);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cards = (List<Map<String, Object>>) messages.stream()
                .filter(message -> messageId.equals(String.valueOf(message.get("id"))))
                .findFirst()
                .orElseThrow()
                .get("toolCalls");
        assertNotNull(cards);
        assertEquals(1, cards.size());
        assertEquals("failed", cards.get(0).get("status"));
        assertEquals(refusalCode, cards.get(0).get("refusalCode"));
        assertFalse(String.valueOf(cards.get(0).get("result")).contains("WORKSPACE-PRIVATE-TOOL-BODY"));
    }

    void appendToolEvent(ChatFixture fixture, String runId, String branchId,
                                 String eventType, Map<String, Object> payload) {
        eventStoreService.append(fixture.session().getId().toString(),
                fixture.workspace().getId().toString(), fixture.user().getId().toString(),
                eventType, payload, runId, branchId);
    }

    ChatFixture createChatFixture(String prefix) {
        User user = userRepository.save(new User(prefix + "-" + UUID.randomUUID() + "@test.com", "hash", "Tool snapshot"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(prefix + " Workspace", user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), prefix + " Session");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        AgentPrincipal principal = savePrincipal(user);
        try {
            addPrincipalGrant(principal, user, "read");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("actionClass", "read"))));
        return new ChatFixture(user, workspace, persistedSession, principal);
    }

    record ChatFixture(User user, Workspace workspace, Session session, AgentPrincipal principal) {
    }

    ChatSubmissionService.Submission submit(String runId, Session session, User user,
                                                    Workspace workspace, String content) {
        String branchId = branchPathService.ensureRootBranchId(session.getId().toString());
        return submissionService.create(runId, session.getId().toString(), user.getId().toString(),
                workspace.getId().toString(), branchId, "idem-" + runId, "request-hash", "provider", "model",
                "none", null, null, "lease-owner", UUID.randomUUID().toString(), content, "[]", java.util.List.of());
    }

    ChatSubmissionService.Submission submit(String runId, Session session, User user,
                                                     Workspace workspace, String content,
                                                     String ignoredPrincipalId) {
        return submit(runId, session, user, workspace, content);
    }

    AgentPrincipal savePrincipal(User user) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName("Chat admission principal");
        principal.setCreatedByUserId(user.getId().toString());
        principal.setAgentOwnerUserId(user.getId());
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        return agentPrincipalRepository.saveAndFlush(principal);
    }

    void addPrincipalGrant(AgentPrincipal principal, User user, String actionClass) throws Exception {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(user.getId());
        grant.setSubjectType("agent_principal");
        grant.setSubjectId(principal.getId());
        grant.setSource("assigned");
        grant.setReadState("read");
        grant.setPermissions(objectMapper.readTree("[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"*\"}]"));
        authorizationGrantRepository.saveAndFlush(grant);
    }

    Session saveBoundSession(Session session, AgentPrincipal principal) {
        Session saved = sessionRepository.saveAndFlush(session);
        addPrimaryParticipant(saved, principal);
        return saved;
    }

    PendingInboxFixture createPendingInboxFixture(String prefix) throws Exception {
        User user = userRepository.save(new User(prefix + "-" + UUID.randomUUID() + "@test.com", "hash", "Inbox claim test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(prefix + "-workspace", user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        AgentPrincipal principal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        Session session = saveEmptySession(user, workspace, prefix + "-session");
        saveBoundSession(session, principal);
        UUID inboxId = UUID.randomUUID();
        UUID childSessionId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        String payload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"success\"}";
        jdbcTemplate.update("INSERT INTO inbox (id, to_session_id, type, ref, payload_pointer) "
                        + "VALUES (?, ?, 'child_terminal', ?, CAST(? AS jsonb))",
                inboxId, session.getId(), childRunId, payload);
        return new PendingInboxFixture(user, workspace, session, principal, inboxId);
    }

    String claimedRunId(UUID inboxId) {
        return jdbcTemplate.queryForObject("SELECT injected_run_id::text FROM inbox WHERE id = CAST(? AS UUID)",
                String.class, inboxId);
    }

    record PendingInboxFixture(User user, Workspace workspace, Session session,
                                       AgentPrincipal principal, UUID inboxId) {}

    ChatRun parentRun(String runId, String sessionId, String userId, String workspaceId,
                              AgentPrincipal principal) {
        ChatRun run = new ChatRun(runId, sessionId, userId, workspaceId, "parent-key-" + runId,
                "parent-hash", "provider", "model", "workspace", "succeeded");
        run.setAgentPrincipalId(principal.getId());
        return run;
    }

    UUID addPrimaryParticipant(Session session, AgentPrincipal principal) {
        SessionParticipant participant = new SessionParticipant(session.getId(),
                SessionParticipant.KIND_AGENT, principal.getId(), SessionParticipant.ROLE_MEMBER, 10,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        participant.setDeliveryDefaults(new String[] {SessionParticipant.DELIVERY_TO});
        return sessionParticipantRepository.saveAndFlush(participant).getId();
    }
}
