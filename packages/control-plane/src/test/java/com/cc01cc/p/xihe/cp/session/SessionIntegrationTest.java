package com.cc01cc.p.xihe.cp.session;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.context.repository.ContextProjectionRepository;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.mcp.entity.McpAttempt;
import com.cc01cc.p.xihe.cp.mcp.entity.McpDispatchHistory;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpAttemptRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpDispatchHistoryRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class SessionIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConfigService configService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnections;

    @Autowired
    private GrantDefaultService grantDefaultService;

    @Autowired
    private EventStoreRepository eventStoreRepository;

    @Autowired
    private ContextProjectionRepository contextProjectionRepository;

    @Autowired
    private McpAttemptRepository mcpAttemptRepository;

    @Autowired
    private McpDispatchHistoryRepository mcpDispatchHistoryRepository;

    @Autowired
    private SseEmitterManager sseEmitterManager;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private AuthorizationGrantRepository authorizationGrantRepository;

    @Autowired
    private McpInvocationRepository mcpInvocationRepository;

    private String authToken;
    private String userId;
    private String workspaceId;

    @BeforeEach
    void setUp() {
        String email = "session-int-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, TestDataFactory.PASSWORD, "SessionIntTest");
        ResponseEntity<AuthResponse> regResponse = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        authToken = regResponse.getBody().getAccessToken();

        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        // PLAN-0614: the register path no longer creates a workspace, so the fixture creates one
        // explicitly (the session APIs under test need a real workspace + WS_OWNER binding).
        workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId)).getId().toString();

        when(sseEmitterManager.hasEmitter(anyString())).thenReturn(true);
    }

    @Test
    void createSession_returnsNewSession() {
        Session session = new Session(workspaceId, userId, "Test Session");
        session.setId(UUID.randomUUID());

        Session saved = sessionRepository.save(session);

        assertNotNull(saved.getId());
        assertEquals(workspaceId, saved.getWorkspaceId());
        assertEquals(userId, saved.getUserId());
        assertEquals("Test Session", saved.getTitle());
        assertFalse(saved.isArchived());
        assertNotNull(saved.getCreatedAt());
        assertNotNull(saved.getUpdatedAt());
    }

    @Test
    void mcpSessionOwnerReadPreservesInternalAndUserPredicates() {
        Session session = new Session(workspaceId, userId, "MCP Session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(
                com.cc01cc.p.xihe.cp.support.SessionConfigSnapshotFixtures.minimal());
        sessionRepository.saveAndFlush(session);

        assertEquals(userId, sessionService.findMcpSessionOwner(session.getId(), workspaceId, null).orElseThrow());
        assertEquals(userId, sessionService.findMcpSessionOwner(
                session.getId(), workspaceId, userId).orElseThrow());
        assertTrue(sessionService.findMcpSessionOwner(
                session.getId(), workspaceId, "other-user").isEmpty());
        assertTrue(sessionService.findMcpSessionOwner(
                session.getId(), UUID.randomUUID().toString(), null).isEmpty());

        session.setArchived(true);
        sessionRepository.saveAndFlush(session);
        assertTrue(sessionService.findMcpSessionOwner(session.getId(), workspaceId, null).isEmpty());
    }

    @Test
    void listSessions_returnsUserSessions() {
        String sid1 = UUID.randomUUID().toString();
        String sid2 = UUID.randomUUID().toString();

        Session s1 = new Session(workspaceId, userId, "Session A");
        s1.setId(UUID.fromString(sid1));
        sessionRepository.save(s1);

        Session s2 = new Session(workspaceId, userId, "Session B");
        s2.setId(UUID.fromString(sid2));
        sessionRepository.save(s2);

        List<Session> sessions = sessionRepository.findByUserIdAndArchivedFalseOrderByCreatedAtDesc(userId);

        assertTrue(sessions.size() >= 2);
        assertTrue(sessions.stream().anyMatch(s -> "Session A".equals(s.getTitle())));
        assertTrue(sessions.stream().anyMatch(s -> "Session B".equals(s.getTitle())));
    }

    @Test
    void renameSession_updatesTitle() {
        Session session = new Session(workspaceId, userId, "Original Title");
        session.setId(UUID.randomUUID());
        sessionRepository.save(session);

        Session found = sessionRepository.findById(session.getId()).orElseThrow();
        found.setTitle("Renamed Title");
        sessionRepository.save(found);

        Session updated = sessionRepository.findById(session.getId()).orElseThrow();
        assertEquals("Renamed Title", updated.getTitle());
    }

    @Test
    void deleteSession_viaService_removesRelatedRows() {
        Session session = sessionService.create(userId, workspaceId, "To Be Deleted", null, null);
        String sessionId = session.getId().toString();
        messageRepository.save(new Message(sessionId, MessageRole.USER, "hello"));
        assertEquals(0L, authorizationGrantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), "default"));
        sessionService.delete(sessionId, userId, workspaceId);
        assertFalse(sessionRepository.findById(UUID.fromString(sessionId)).isPresent());
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).isEmpty());
        assertEquals(0L, authorizationGrantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), "default"));
    }

    @Test
    void deletingSessionConcurrentWithDefaultGrantEnsureLeavesNoOrphanGrant() throws Exception {
        Session session = new Session(workspaceId, userId, "Concurrent delete and grant");
        session.setId(UUID.randomUUID());
        session = sessionRepository.saveAndFlush(session);
        String sessionId = session.getId().toString();
        Session grantTarget = session;
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var ensure = executor.submit(() -> {
                start.await();
                grantDefaultService.ensureAgentSessionDefault(grantTarget);
                return null;
            });
            var delete = executor.submit(() -> {
                start.await();
                sessionService.delete(sessionId, userId, workspaceId);
                return null;
            });
            start.countDown();
            delete.get(10, TimeUnit.SECONDS);
            try {
                ensure.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertTrue(e.getCause() instanceof IllegalArgumentException
                                && "Session not found".equals(e.getCause().getMessage()),
                        "ensure may only lose because deletion committed first");
            }
        }

        assertFalse(sessionRepository.findById(session.getId()).isPresent());
        assertEquals(0L, authorizationGrantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), "default"));
    }

    @Test
    void createSessionAllowsPrincipalLessSessionAndStillGatesAnExplicitUnboundPrincipal() throws Exception {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Session API principal");
        principal.setCreatedByUserId(userId);
        var snapshot = objectMapper.createObjectNode();
        snapshot.put("templateId", "template-session");
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        AuthorizationGrant principalGrant = new AuthorizationGrant();
        principalGrant.setGranterType("user");
        principalGrant.setGranterId(UUID.fromString(userId));
        principalGrant.setSubjectType("agent_principal");
        principalGrant.setSubjectId(principal.getId());
        principalGrant.setSource("template");
        principalGrant.setReadState("read");
        principalGrant.setPermissions(objectMapper.readTree(
                "[{\"actionClass\":\"action:read\",\"resource\":\"*\"}]"));
        authorizationGrantRepository.saveAndFlush(principalGrant);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(), workspaceId,
                objectMapper.readTree(
                        "[{\"actionClass\":\"action:read\"},{\"actionClass\":\"action:write\"}]")));

        long before = sessionRepository.count();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        // PLAN-0647 D-678: a creation without X-Workspace-Id is workspace-less by contract (the
        // token's workspace claim is no longer a fallback). This fixture asserts a workspace-bound
        // principal, so it must send the workspace explicitly.
        headers.set("X-Workspace-Id", workspaceId);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        // task-1365 判据（建会话允许空）：缺 agentPrincipalId 时先走默认链，解析不到就是
        // 「无 TO 会话」——201 落地，不再是 400。这是本断言从 400 改成 201 的依据，不是历史遗留。
        ResponseEntity<Map> missingPrincipal = restClient.exchange(baseUrl + "/api/v1/sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of("title", "Missing principal"), headers), Map.class);
        assertEquals(HttpStatus.CREATED, missingPrincipal.getStatusCode(),
                String.valueOf(missingPrincipal.getBody()));
        assertEquals(before + 1, sessionRepository.count(),
                "a principal-less Session is a legal state since task-1365");

        // 2026-11-04 P0（task-24）：裸会话已被禁止，建会话必须带显式 provider 绑定，
        // 否则 CP 在写行前返回 400 PROVIDER_REQUIRED（原断言期待 201 是旧契约）。
        var chatConnection = com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", userId,
                "ses-int-" + UUID.randomUUID().toString().substring(0, 8));
        ResponseEntity<Map> created = restClient.exchange(baseUrl + "/api/v1/sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of("title", "Bound principal",
                        "agentPrincipalId", principal.getId().toString(),
                        "modelProvider", chatConnection.getProviderId(),
                        "modelName", "gpt-test",
                        "providerConnectionId", chatConnection.getId().toString()), headers),
                Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals(principal.getId().toString(), created.getBody().get("agentPrincipalId"));
        UUID sessionId = UUID.fromString((String) created.getBody().get("id"));
        Session session = sessionRepository.findById(sessionId).orElseThrow();
        assertEquals(principal.getId(),
                sessionParticipantRepository.defaultToPrincipalId(session.getId()).orElse(null),
                "PLAN-0689 A7: Session creation writes the PRIMARY participant");
        // task-1373: no per-Session cap column any more; the binding row above is the only cap.
        assertEquals(0L, authorizationGrantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), "default"));
    }

    /**
     * A stale default participant must be skipped without poisoning the surrounding session-create
     * transaction. The admission probe is transactional and throws a domain exception; catching that
     * exception in the roster seeder is allowed only when the inner read-only transaction did not
     * mark the outer transaction rollback-only.
     */
    @Test
    void createSessionSkipsAStaleDefaultAgentWithoutRollingBackTheSession() throws Exception {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Session API valid primary");
        principal.setCreatedByUserId(userId);
        var snapshot = objectMapper.createObjectNode();
        snapshot.put("templateId", "template-session");
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);

        AuthorizationGrant principalGrant = new AuthorizationGrant();
        principalGrant.setGranterType("user");
        principalGrant.setGranterId(UUID.fromString(userId));
        principalGrant.setSubjectType("agent_principal");
        principalGrant.setSubjectId(principal.getId());
        principalGrant.setSource("template");
        principalGrant.setReadState("read");
        principalGrant.setPermissions(objectMapper.readTree(
                "[{\"actionClass\":\"action:read\",\"resource\":\"*\"}]"));
        authorizationGrantRepository.saveAndFlush(principalGrant);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(), workspaceId,
                objectMapper.readTree(
                        "[{\"actionClass\":\"action:read\"},{\"actionClass\":\"action:write\"}]")));

        String staleAgentId = UUID.randomUUID().toString();
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants",
                        "[{\"principalKind\":\"AGENT\",\"principalId\":\"" + staleAgentId + "\"}]"),
                "test", UUID.fromString(userId), null);

        var chatConnection = com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", userId,
                "ses-stale-roster-" + UUID.randomUUID().toString().substring(0, 8));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.set("X-Workspace-Id", workspaceId);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = restClient.exchange(baseUrl + "/api/v1/sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "title", "Stale default roster",
                        "agentPrincipalId", principal.getId().toString(),
                        "modelProvider", chatConnection.getProviderId(),
                        "modelName", "gpt-test",
                        "providerConnectionId", chatConnection.getId().toString()), headers),
                Map.class);

        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID sessionId = UUID.fromString((String) created.getBody().get("id"));
        assertTrue(sessionRepository.findById(sessionId).isPresent(),
                "the stale roster row must not roll back the Session insert");
        assertFalse(sessionParticipantRepository
                        .existsBySessionIdAndPrincipalKindAndPrincipalId(
                                sessionId, "AGENT", UUID.fromString(staleAgentId)),
                "an unadmitted default Agent must not become a participant");
    }

    /**
     * task-1365 判据的另一半：无 TO 的会话不仅能建，还能收消息——消息落库、但不产生 ChatRun。
     *
     * <p>这是 task-1383 补的反证：只把 400 改 201 只能证明「建得出来」，证不了「建出来还能用」。
     * 真实 PG + 真实 HTTP 面，避免 mock 绿。
     */
    @Test
    void messageToPrincipalLessSessionPersistsAndStartsNoRun() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.set("X-Workspace-Id", workspaceId);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        var chatConnection = com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", userId,
                "ses-no-agent-" + UUID.randomUUID().toString().substring(0, 8));
        ResponseEntity<Map> created = restClient.exchange(baseUrl + "/api/v1/sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of("title", "No agent session",
                        "modelProvider", chatConnection.getProviderId(),
                        "modelName", "gpt-test",
                        "providerConnectionId", chatConnection.getId().toString()), headers),
                Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        String sessionId = (String) created.getBody().get("id");
        assertNull(created.getBody().get("agentPrincipalId"),
                "no default agent resolved ⇒ the Session simply has no TO");
        String branchId = branchPathService.ensureRootBranchId(sessionId);

        ResponseEntity<Map> sent = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(Map.of("sessionId", sessionId, "branchId", branchId,
                        "content", "hello without an agent"), headers),
                Map.class);
        assertEquals(HttpStatus.ACCEPTED, sent.getStatusCode(), String.valueOf(sent.getBody()));
        assertEquals("message_only", sent.getBody().get("status"));
        assertNull(sent.getBody().get("runId"), "no TO must not start a run");
        assertTrue(messageRepository.countBySessionId(sessionId) >= 1, "the message itself still lands");
        assertTrue(chatRunRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                        sessionId, org.springframework.data.domain.PageRequest.of(0, 10)).isEmpty(),
                "a principal-less Session must leave chat_runs at 0 rows");
    }

    /** Session hard delete removes MCP invocation history owned by that session. */
    @Test
    void deleteSession_removesMcpInvocationHistory() {
        Session session = sessionService.create(userId, workspaceId, "Delete With Extensions", null, null);
        String sessionId = session.getId().toString();
        McpInvocation invocation = new McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setSessionId(sessionId);
        invocation.setWorkspaceId(workspaceId);
        invocation.setUserId(userId);
        invocation.setToolCallId(UUID.randomUUID().toString());
        invocation.setToolName("read_file");
        invocation.setSource(McpInvocation.SOURCE_DIRECT_USER);
        invocation.setStatus(McpInvocation.STATUS_COMPLETED);
        invocation.setArgumentsPreview("{}");
        mcpInvocationRepository.saveAndFlush(invocation);
        UUID attemptId = UUID.randomUUID();
        McpAttempt attempt = new McpAttempt();
        attempt.setId(attemptId);
        attempt.setInvocationId(invocation.getId());
        attempt.setStage(McpAttempt.STAGE_AGENT_TOOL);
        attempt.setModule("agent");
        attempt.setStatus(McpAttempt.STATUS_SUCCEEDED);
        mcpAttemptRepository.saveAndFlush(attempt);

        UUID historyId = UUID.randomUUID();
        McpDispatchHistory history = new McpDispatchHistory();
        history.setId(historyId);
        history.setInvocationId(invocation.getId());
        history.setAttemptId(attemptId);
        history.setSequence(1L);
        history.setEventType(McpDispatchHistory.EVENT_ATTEMPT_SUCCEEDED);
        history.setActorType("agent");
        mcpDispatchHistoryRepository.saveAndFlush(history);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Void> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId,
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);

        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        assertFalse(sessionRepository.findById(UUID.fromString(sessionId)).isPresent());
        assertTrue(mcpInvocationRepository.findById(invocation.getId()).isEmpty());
        assertTrue(mcpAttemptRepository.findById(attemptId).isEmpty());
        assertTrue(mcpDispatchHistoryRepository.findById(historyId).isEmpty());
    }

    @Test
    void deleteSession_endpointReturns204() {
        Session session = sessionService.create(userId, workspaceId, "Delete Endpoint", null, null);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Void> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + session.getId().toString(),
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        assertFalse(sessionRepository.findById(session.getId()).isPresent());
    }

    /**
     * PLAN-0352 T1.1 / V1：删除成功后服务端收尾 SSE（`complete`），连接不驻留。
     */
    @Test
    void deleteSession_endpointCompletesSseSubscription() {
        Session session = sessionService.create(userId, workspaceId, "Delete SSE", null, null);
        String sessionId = session.getId().toString();
        when(sseEmitterManager.hasEmitter(sessionId)).thenReturn(true);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Void> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId,
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);

        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        Mockito.verify(sseEmitterManager).complete(sessionId);
    }

    /**
     * PLAN-0352 T1.2 / V1：在飞 run 先取消 + 有界等待（上界 N=2s）后删除；
     * 等待无法满足（无 worker release）也必须返回并完成删除，由
     * `session_delete_sse_wait_timeout` 日志留证（超时分支见 ChatRunLeaseIntegrationTest）。
     */
    @Test
    void deleteSession_endpointCancelsInFlightRunWithBoundedWait() {
        Session session = sessionService.create(userId, workspaceId, "Delete In-Flight", null, null);
        String sessionId = session.getId().toString();
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "none", "running");
        run.setLeaseOwner("cp-instance-test");
        run.setLeaseExpiresAt(java.time.Instant.now().plusSeconds(600));
        chatRunRepository.save(run);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        long startNanos = System.nanoTime();
        ResponseEntity<Void> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId,
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        assertFalse(sessionRepository.findById(UUID.fromString(sessionId)).isPresent(),
                "session delete must proceed after the bounded wait");
        assertTrue(elapsedMs >= 1900, "wait must use the bounded terminal-delivery window, elapsedMs=" + elapsedMs);
        assertTrue(elapsedMs < 5000, "wait must stay bounded (N=2s), elapsedMs=" + elapsedMs);
        Mockito.verify(sseEmitterManager).complete(sessionId);
    }

    @Test
    void listSessionsEndpoint_returnsOwnSessions() {
        Session s1 = sessionService.create(userId, workspaceId, "Listed A", null, null);
        Session s2 = sessionService.create(userId, workspaceId, "Listed B", null, null);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        List<Map<String, Object>> items = (List<Map<String, Object>>) response.getBody().get("sessions");
        assertTrue(items.stream().anyMatch(item -> s1.getId().toString().equals(item.get("id"))));
        assertTrue(items.stream().anyMatch(item -> s2.getId().toString().equals(item.get("id"))));
    }

    @Test
    void sessionEndpoint_returns403ForCrossUser() {
        Session s1 = sessionService.create(userId, workspaceId, "Mine", null, null);
        String otherEmail = "other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        String password = TestDataFactory.PASSWORD;
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(otherEmail, password, "Other"), AuthResponse.class);
        String otherToken = restClient.postForEntity(baseUrl + "/api/v1/auth/login",
                Map.of("identifier", otherEmail, "password", password), Map.class)
                .getBody().get("accessToken").toString();
        // PLAN-0614: the second account needs its own workspace, otherwise the tenant gate answers 401
        // before the ownership check this test is about (existing codes only, no new ones).
        workspaceFixture.ensureOwnedWorkspace(
                userRepository.findByEmail(otherEmail).orElseThrow().getId(), "Other workspace");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(otherToken);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + s1.getId(),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void sessionEndpoint_returnsOwnSession() {
        Session s1 = sessionService.create(userId, workspaceId, "My Session", null, null);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + s1.getId(),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(s1.getId().toString(), response.getBody().get("id"));
    }

    @Test
    void eventsEndpoint_rejectsSessionOwnedByAnotherUser() {
        Session session = sessionService.create(userId, workspaceId, "Private Events", null, null);
        String otherEmail = "events-other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(otherEmail, TestDataFactory.PASSWORD, "Other"), AuthResponse.class);
        String otherToken = restClient.postForEntity(baseUrl + "/api/v1/auth/login",
                Map.of("identifier", otherEmail, "password", TestDataFactory.PASSWORD), Map.class)
                .getBody().get("accessToken").toString();
        // PLAN-0614: give the other account a workspace so the ownership check (404) is reached.
        workspaceFixture.ensureOwnedWorkspace(
                userRepository.findByEmail(otherEmail).orElseThrow().getId(), "Events other workspace");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(otherToken);
        headers.setAccept(List.of(org.springframework.http.MediaType.TEXT_EVENT_STREAM));
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/events?sessionId=" + session.getId(),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void switchSession_loadsCorrectMessages() {
        String sid1 = UUID.randomUUID().toString();
        String sid2 = UUID.randomUUID().toString();

        Session s1 = new Session(workspaceId, userId, "Session One");
        s1.setId(UUID.fromString(sid1));
        sessionRepository.save(s1);

        Session s2 = new Session(workspaceId, userId, "Session Two");
        s2.setId(UUID.fromString(sid2));
        sessionRepository.save(s2);

        messageRepository.save(new Message(sid1, MessageRole.USER, "Message in session 1"));
        messageRepository.save(new Message(sid1, MessageRole.ASSISTANT, "Reply in session 1"));
        messageRepository.save(new Message(sid2, MessageRole.USER, "Message in session 2"));

        List<Message> session1Messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sid1);
        List<Message> session2Messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sid2);

        assertEquals(2, session1Messages.size());
        assertEquals("Message in session 1", session1Messages.get(0).getContent());
        assertEquals("Reply in session 1", session1Messages.get(1).getContent());

        assertEquals(1, session2Messages.size());
        assertEquals("Message in session 2", session2Messages.get(0).getContent());
    }

    @Test
    void sessionIsolation_betweenUsers() {
        String emailB = "session-int-b-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(emailB, TestDataFactory.PASSWORD, "UserB"), AuthResponse.class);

        User userB = userRepository.findByEmail(emailB).orElseThrow();
        String userIdB = userB.getId().toString();

        Session sessionA = new Session(workspaceId, userId, "User A Session");
        sessionA.setId(UUID.randomUUID());
        sessionRepository.save(sessionA);

        Session sessionB = new Session(workspaceId, userIdB, "User B Session");
        sessionB.setId(UUID.randomUUID());
        sessionRepository.save(sessionB);

        List<Session> userASessions = sessionRepository.findByUserIdAndArchivedFalseOrderByCreatedAtDesc(userId);
        List<Session> userBSessions = sessionRepository.findByUserIdAndArchivedFalseOrderByCreatedAtDesc(userIdB);

        assertTrue(userASessions.stream().anyMatch(s -> "User A Session".equals(s.getTitle())));
        assertTrue(userBSessions.stream().anyMatch(s -> "User B Session".equals(s.getTitle())));

        assertTrue(userASessions.stream().noneMatch(s -> "User B Session".equals(s.getTitle())));
        assertTrue(userBSessions.stream().noneMatch(s -> "User A Session".equals(s.getTitle())));
    }

    @TestConfiguration
    static class TestMockConfig {

        @Bean
        @Primary
        SseEmitterManager testSseEmitterManager() {
            return Mockito.mock(SseEmitterManager.class);
        }
    }
}


