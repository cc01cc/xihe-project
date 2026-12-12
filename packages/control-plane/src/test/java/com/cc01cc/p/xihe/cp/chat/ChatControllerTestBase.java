package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class ChatControllerTestBase extends AbstractIntegrationTest {
    @Autowired
    UserRepository userRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @MockitoSpyBean
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @MockitoSpyBean
    com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;

    @MockitoSpyBean
    ChatSubmissionService chatSubmissionService;

    com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection;

    com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection() {
        if (chatConnection == null) {
            chatConnection = ChatBindingTestSupport.ensureChatConnection(
                    providerConnectionRepository, "USER", userId, "chat-controller");
        }
        return chatConnection;
    }

    @Autowired
    MessageRepository messageRepository;

    @Autowired
    FileStorageService fileStorageService;

    @Autowired
    FileBindingService fileBindingService;

    @Autowired
    ChatRunRepository chatRunRepository;

    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository userQuestionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.status.RequestQueue requestQueue;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository configJpaRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.config.ConfigService configService;

    @Autowired
    McpInvocationRepository mcpInvocationRepository;

    @Autowired
    AgentPrincipalService agentPrincipalService;

    @Autowired
    AgentTemplateService agentTemplateService;

    @Autowired
    BranchPathService branchPathService;

    @Autowired
    ApprovalService approvalService;

    @Autowired
    SseEmitterManager sseEmitterManager;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.ChatRunTerminalService chatRunTerminalService;

    @Autowired
    ChatController chatController;

    @MockitoSpyBean
    FollowUpQueueService followUpQueueService;

    @MockitoSpyBean
    TaskScheduler taskScheduler;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JwtTokenProvider jwtTokenProvider;

    @Autowired
    HealthMonitor healthMonitor;

    @Autowired
    com.cc01cc.p.xihe.cp.policy.ResourceGovernor resourceGovernor;

    @MockitoSpyBean
    AnswererChain answererChain;

    @MockitoSpyBean
    ApprovalAgentClient approvalAgentClient;

    @MockitoSpyBean
    com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService runCheckpointService;

    @MockitoSpyBean
    WakeFanOutService wakeFanOutService;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository sessionParticipantRepository;

    AgentPrincipal sessionPrincipal;

    @LocalServerPort
    int serverPort;

    static HttpServer agentServer;

    static int agentPort;

    static final AtomicReference<String> AGENT_HEALTH = new AtomicReference<>(
            "{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");

    static final AtomicReference<Boolean> AGENT_AVAILABLE = new AtomicReference<>(true);

    String authToken;

    String userId;

    String workspaceId;

    String sessionId;

    String branchId;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentServer.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            agentServer.createContext("/internal/v1/agent/health", exchange -> {
                if (!AGENT_AVAILABLE.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                byte[] body = AGENT_HEALTH.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            agentServer.start();
            agentPort = agentServer.getAddress().getPort();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentPort + "/internal/v1/agent/chat");
    }

    @BeforeEach
    void setUp() throws IOException {
        this.baseUrl = "http://localhost:" + serverPort;
        this.restClient = new TestRestClient();
        restClient.setFailOnServerErrorsOnly();
        ChatAttachmentTestData.ensureBlobRoot(Path.of(
                System.getProperty("java.io.tmpdir"), "xihe-test",
                "blobs-" + System.getProperty("surefire.forkNumber", "0")));
        when(sseEmitterManager.hasEmitter(anyString())).thenReturn(true);
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        String email = "chat-ctrl-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", new RegisterRequest(email, TestDataFactory.PASSWORD, "ChatCtrl"), AuthResponse.class);
        authToken = reg.getBody().getAccessToken();
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.createOwnedWorkspace("chat-test-workspace", userId);
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);
        var defaultTemplate = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        sessionPrincipal = agentPrincipalService.createPrincipal(
                userId, "ChatControllerTestPrincipal", null, defaultTemplate.snapshot());
        var permissions = sessionPrincipal.getTemplateSnapshot().get("permissions");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                sessionPrincipal.getId().toString(), workspaceId, permissions.deepCopy()));
        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "Chat Test");
        session.setId(UUID.fromString(sessionId));
        session.setConfigSnapshot(objectMapper.createObjectNode());
        ChatBindingTestSupport.bind(session, chatConnection(), apiRequestTemplates);
        sessionRepository.save(session);
        bindPrimaryParticipant(sessionId, sessionPrincipal.getId().toString());
        branchId = branchPathService.ensureRootBranchId(sessionId);
    }

    @AfterEach
    void tearDown() throws IOException {
        String basePath = System.getProperty("java.io.tmpdir") + "/xihe-test/blobs-"
                + System.getProperty("surefire.forkNumber", "0");
        Path root = Path.of(basePath);
        if (Files.exists(root)) {
            Files.walk(root).sorted((a, b) -> -a.compareTo(b)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                }
            });
        }
        if (agentServer != null) {
            try {
                agentServer.removeContext("/internal/v1/agent/chat");
            } catch (IllegalArgumentException e) {
            }
        }
    }

    void dispatchRelayedToken(String runId, String content) {
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId, "token",
                "{\"content\":\"" + content + "\"}", runId, "req-" + content, userId, workspaceId, null);
    }

    static java.util.List<String> suppressionLines(
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        return appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("event=chat_run_terminal_emit_suppressed"))
                .toList();
    }

    @TestConfiguration
    static class TestMockConfig {
        @Bean
        @Primary
        SseEmitterManager testSseEmitterManager() {
            return Mockito.mock(SseEmitterManager.class);
        }
    }

    String compactJson(String raw) {
        try {
            return objectMapper.writeValueAsString(objectMapper.readTree(raw));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("payload is not JSON: " + raw, e);
        }
    }

    java.math.BigDecimal usageCost(String payload) {
        try {
            return objectMapper.readTree(payload).path("usage").path("cost").decimalValue();
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("usage payload is not JSON: " + payload, e);
        }
    }

    String usageEventPayload(String runId) {
        String payload = jdbcTemplate.query(
                "SELECT payload::text FROM context_events "
                        + "WHERE correlation_id = ? AND event_type = 'llm.usage'",
                rs -> rs.next() ? rs.getString(1) : null, runId);
        assertNotNull(payload, "the terminal must have written the llm.usage ContextEvent");
        return compactJson(payload);
    }

    List<Message> pollMessages(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
            if (messages.size() >= 2) {
                return messages;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
    }

    HttpEntity<Map<String, Object>> chatEntity(Map<String, Object> request, HttpHeaders headers) {
        Map<String, Object> body = new LinkedHashMap<>(request);
        body.putIfAbsent("branchId", branchId);
        return new HttpEntity<>(body, headers);
    }

    String acceptedRunId(ResponseEntity<?> response) {
        assertTrue(response.getBody() instanceof Map<?, ?>,
                "a dispatched submission must carry a JSON object body, got: " + response.getBody());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertNotNull(body.get("runId"), "a dispatched submission must carry runId: " + body);
        return String.valueOf(body.get("runId"));
    }

    String seedAgentParticipant(AgentPrincipal principal, String role, String respondPolicy, int order) {
        return seedAgentParticipant(principal, role, respondPolicy, order, false);
    }

    String seedAgentParticipant(AgentPrincipal principal, String role, String respondPolicy,
                                        int order, boolean defaultTo) {
        if (defaultTo) {
            sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                    .stream()
                    .filter(SessionParticipant::hasDefaultTo)
                    .forEach(sessionParticipantRepository::delete);
        }
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_AGENT, principal.getId(), role, order,
                SessionParticipant.WAKE_ALL_MESSAGES, respondPolicy);
        if (defaultTo) {
            row.setDeliveryDefaults(new String[] {SessionParticipant.DELIVERY_TO});
        }
        sessionParticipantRepository.saveAndFlush(row);
        return row.getId().toString();
    }

    void clearDefaultTo() {
        clearDefaultTo(sessionId);
    }

    void clearDefaultTo(String targetSessionId) {
        sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(UUID.fromString(targetSessionId))
                .forEach(row -> {
                    row.setDeliveryDefaults(null);
                    sessionParticipantRepository.saveAndFlush(row);
                });
    }

    String primaryParticipantId() {
        return sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst()
                .orElseThrow()
                .getId()
                .toString();
    }

    AgentPrincipal primaryPrincipal() {
        return sessionPrincipal;
    }

    AgentPrincipal seedMentionablePrincipal(String name) {
        AgentPrincipal template = primaryPrincipal();
        AgentPrincipal member = agentPrincipalService.createPrincipal(
                userId, name, null, template.getTemplateSnapshot());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(member.getId().toString(), workspaceId,
                template.getTemplateSnapshot().get("permissions").deepCopy()));
        return member;
    }

    ResponseEntity<Map> postChat(String content) {
        return postChatWithTo(content, List.of(primaryParticipantId()));
    }

    ResponseEntity<Map> postChatWithoutTo(String content) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    ResponseEntity<Map> postChatWithTo(String content, Object toParticipantIds) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        if (toParticipantIds != null) {
            request.put("toParticipantIds", toParticipantIds);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    SessionParticipant seedHumanMember(String respondPolicy) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.randomUUID(), SessionParticipant.ROLE_MEMBER, 5,
                SessionParticipant.WAKE_MENTION, respondPolicy);
        return sessionParticipantRepository.saveAndFlush(row);
    }

    java.util.List<String> wakeDispatchPayloads() {
        return jdbcTemplate.queryForList(
                        "SELECT payload::text FROM context_events WHERE event_type = 'wake_dispatch' "
                                + "AND CAST(session_id AS VARCHAR) = ?", String.class, sessionId)
                .stream().map(this::compactJson).toList();
    }

    long wakeDispatchRows(String participantId, String outcome) {
        return wakeDispatchPayloads().stream()
                .filter(payload -> payload.contains("\"participantId\":\"" + participantId + "\"")
                        && payload.contains("\"outcome\":\"" + outcome + "\""))
                .count();
    }

    @SuppressWarnings("unchecked")
    List<String> runIds(Map body) {
        return (List<String>) body.get("runIds");
    }

    @SuppressWarnings("unchecked")
    List<Map<String, String>> notifiedTargets(Map body) {
        return (List<Map<String, String>>) body.get("notifiedTargets");
    }

    ResponseEntity<Map> postChatWithCc(String content, java.util.List<String> ccParticipantIds) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        request.put("toParticipantIds", List.of(primaryParticipantId()));
        request.put("cc", ccParticipantIds); // wire field name is `cc` (ChatController:529)
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    ResponseEntity<Map> postChatWithCcOnly(String content,
                                                    java.util.List<String> ccParticipantIds) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        request.put("cc", ccParticipantIds);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    SessionParticipant seedSelfHumanMember(int orderIndex) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.fromString(userId),
                SessionParticipant.ROLE_MEMBER, orderIndex, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED);
        return sessionParticipantRepository.saveAndFlush(row);
    }

    String selfDisplayName() {
        return userRepository.findById(UUID.fromString(userId)).orElseThrow().getUsername();
    }

    int sessionRunCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
        return count == null ? 0 : count;
    }

    int sessionMessageCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
        return count == null ? 0 : count;
    }

    void stubAgentSuccessReply() {
        String sseBody = "event: token\ndata: {\"content\":\"hello\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] responseBody = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, responseBody.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(responseBody);
            }
        });
    }

    String[] seedMentionPair(String memberName) {
        String primaryParticipantId = seedAgentParticipant(primaryPrincipal(),
                SessionParticipant.ROLE_MEMBER, SessionParticipant.RESPOND_ALWAYS, 0, true);
        AgentPrincipal member = seedMentionablePrincipal(memberName);
        String memberParticipantId = seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        return new String[] {primaryParticipantId, memberParticipantId, member.getId().toString()};
    }

    void assertWakeRunAndReply(String memberPrincipalId) {
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            java.util.List<Map<String, Object>> wakeRuns = jdbcTemplate.queryForList(
                    "SELECT id, status, origin FROM chat_runs WHERE origin = 'scheduled' "
                            + "AND CAST(session_id AS VARCHAR) = ? AND CAST(agent_principal_id AS VARCHAR) = ?",
                    sessionId, memberPrincipalId);
            assertEquals(1, wakeRuns.size(), "the @-target must own a scheduled wake run");
            String wakeRunId = String.valueOf(wakeRuns.get(0).get("id"));
            Integer replies = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                    Integer.class, wakeRunId);
            assertEquals(1, replies, "the woken participant must have produced its own answer");
        });
    }

    void assertRunAndReply(String runId, String memberPrincipalId) {
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            assertEquals(memberPrincipalId, jdbcTemplate.queryForObject(
                    "SELECT CAST(agent_principal_id AS VARCHAR) FROM chat_runs "
                            + "WHERE CAST(id AS VARCHAR) = ?",
                    String.class, runId),
                    "the mention becomes the turn's TO target");
            Integer replies = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? "
                            + "AND role = 'ASSISTANT'",
                    Integer.class, runId);
            assertEquals(1, replies, "the mentioned participant must have produced its answer");
        });
    }
}
