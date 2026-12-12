package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.http.HttpStatus;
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
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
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
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChatControllerTest extends AbstractIntegrationTest {
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;
    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    @MockitoSpyBean
    private ChatSubmissionService chatSubmissionService;
    private com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection;
    private com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection() {
        if (chatConnection == null) {
            chatConnection = ChatBindingTestSupport.ensureChatConnection(
                    providerConnectionRepository, "USER", userId, "chat-controller");
        }
        return chatConnection;
    }
    @Autowired
    private MessageRepository messageRepository;
    @Autowired
    private FileStorageService fileStorageService;
    @Autowired
    private FileBindingService fileBindingService;
    @Autowired
    private ChatRunRepository chatRunRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository userQuestionRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.status.RequestQueue requestQueue;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository configJpaRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.ConfigService configService;
    @Autowired
    private McpInvocationRepository mcpInvocationRepository;
    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private AgentTemplateService agentTemplateService;
    @Autowired
    private BranchPathService branchPathService;
    @Autowired
    private ApprovalService approvalService;
    @Autowired
    private SseEmitterManager sseEmitterManager;
    @Autowired
    private com.cc01cc.p.xihe.cp.chat.ChatRunTerminalService chatRunTerminalService;
    @Autowired
    private ChatController chatController;
    @MockitoSpyBean
    private FollowUpQueueService followUpQueueService;
    @MockitoSpyBean
    private TaskScheduler taskScheduler;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private HealthMonitor healthMonitor;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.ResourceGovernor resourceGovernor;
    @MockitoSpyBean
    private AnswererChain answererChain;
    @MockitoSpyBean
    private ApprovalAgentClient approvalAgentClient;
    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService runCheckpointService;
    @MockitoSpyBean
    private WakeFanOutService wakeFanOutService;
    @Autowired
    private com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository sessionParticipantRepository;
    private AgentPrincipal sessionPrincipal;
    @LocalServerPort
    private int serverPort;
    private static HttpServer agentServer;
    private static int agentPort;
    private static final AtomicReference<String> AGENT_HEALTH = new AtomicReference<>(
            "{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
    private static final AtomicReference<Boolean> AGENT_AVAILABLE = new AtomicReference<>(true);
    private String authToken;
    private String userId;
    private String workspaceId;
    private String sessionId;
    private String branchId;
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
    @Test
    void chatRagWithoutProfileFailsDurablyBeforeAgentDispatch() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        var snapshot = (tools.jackson.databind.node.ObjectNode) apiRequestTemplates.admissionSnapshot(session);
        ((tools.jackson.databind.node.ObjectNode) snapshot.path("template")).put("bodySource", """
                {"model":"${xh.model}","messages":[{"role":"user","content":"${xh.rag_context}"}]}
                """);
        doReturn(snapshot).when(apiRequestTemplates).admissionSnapshot(any(Session.class));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(Map.of("sessionId", sessionId, "content", "query",
                        "toParticipantIds", List.of(primaryParticipantId()),
                        "workspaceId", workspaceId, "userId", userId), headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("RAG_PROFILE_UNAVAILABLE", run.getErrorCode());
        });
        assertEquals(0, calls.get());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)", Integer.class, runId));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("error"), any(), eq(primaryParticipantId()));
    }
    @Test
    void chatWithoutStableAgentPrincipalPersistsMessageOnlyInsteadOfCreatingRun() {
        sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .forEach(sessionParticipantRepository::delete);
        sessionParticipantRepository.flush();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Must not create an Agent run",
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNull(body.get("runId"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size(),
                "the ordinary message is still persisted");
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }
    @Test
    void chatRequiresExplicitBranchId() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(Map.of("sessionId", sessionId, "content", "missing branch"), headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
    }
    @Test
    void transientFollowUpAdmissionFailureSchedulesOneBoundedRetry() {
        AtomicReference<Runnable> retryCallback = new AtomicReference<>();
        ScheduledFuture<?> scheduled = Mockito.mock(ScheduledFuture.class);
        Mockito.doAnswer(invocation -> {
            retryCallback.set(invocation.getArgument(0));
            return scheduled;
        }).when(taskScheduler).schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
        Mockito.doThrow(new IllegalStateException("temporary admission failure"))
                .when(followUpQueueService).admitHead(Mockito.eq(sessionId), Mockito.any());
        chatController.onFollowUpQueueWakeup(new FollowUpQueueWakeupEvent(sessionId));
        assertNotNull(retryCallback.get(), "a durable queued head should get one scheduled retry");
        retryCallback.get().run();
        Mockito.verify(followUpQueueService, Mockito.times(2))
                .admitHead(Mockito.eq(sessionId), Mockito.any());
        Mockito.verify(taskScheduler, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
    }
    @Test
    void failedFollowUpAdmissionSchedulesOneBoundedRetryAfterReleasingReservation() {
        AtomicReference<Runnable> retryCallback = new AtomicReference<>();
        ScheduledFuture<?> scheduledFuture = Mockito.mock(ScheduledFuture.class);
        Mockito.doAnswer(invocation -> {
            retryCallback.set(invocation.getArgument(0));
            return scheduledFuture;
        }).when(taskScheduler).schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
        Mockito.doThrow(new IllegalStateException("temporary admission failure"))
                .when(followUpQueueService).admitHead(Mockito.eq(sessionId), Mockito.any());
        chatController.onFollowUpQueueWakeup(new FollowUpQueueWakeupEvent(sessionId));
        assertNotNull(retryCallback.get(), "the failed durable queue head must get one scheduled re-wakeup");
        retryCallback.get().run();
        Mockito.verify(followUpQueueService, Mockito.times(2))
                .admitHead(Mockito.eq(sessionId), Mockito.any());
        Mockito.verify(taskScheduler, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
    }
    @Test
    void followUpQueueRoutesEnforceIdempotencyCapacityAndNormalChatGate() {
        String parentRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(parentRunId, sessionId, userId, workspaceId,
                "follow-up-parent-" + UUID.randomUUID(), "a".repeat(64), "test-provider", "test-model",
                "none", "running"));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "follow-up-key-1");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("content", "continue the active task");
        request.put("branchId", branchId);
        request.put("toolMode", "none");
        request.put("provider", "test-provider");
        request.put("model", "test-model");
        String queueUrl = baseUrl + "/api/v1/sessions/" + sessionId + "/follow-ups";
        ResponseEntity<Map> created = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, created.getStatusCode());
        assertEquals(1, ((Number) created.getBody().get("outstandingCount")).intValue());
        ResponseEntity<Map> replay = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals(1, ((Number) replay.getBody().get("outstandingCount")).intValue());
        Map<String, Object> changedModel = new LinkedHashMap<>(request);
        changedModel.put("content", "Different follow-up content");
        ResponseEntity<Map> reusedKey = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(changedModel, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, reusedKey.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_REUSED", reusedKey.getBody().get("code"));
        for (int sequence = 2; sequence <= 5; sequence++) {
            headers.set("Idempotency-Key", "follow-up-key-" + sequence);
            ResponseEntity<Map> queued = restClient.exchange(
                    queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, queued.getStatusCode());
        }
        headers.set("Idempotency-Key", "follow-up-over-capacity");
        ResponseEntity<Map> full = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, full.getStatusCode());
        assertEquals("FOLLOW_UP_QUEUE_FULL", full.getBody().get("code"));
        Map<String, Object> normalChat = Map.of(
                "sessionId", sessionId,
                "branchId", branchId,
                "content", "must wait until Follow-up queue drains");
        ResponseEntity<Map> blockedChat = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(normalChat, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, blockedChat.getStatusCode());
        assertEquals("FOLLOW_UP_QUEUE_NOT_EMPTY", blockedChat.getBody().get("code"));
        ResponseEntity<Map> snapshot = restClient.exchange(
                queueUrl, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, snapshot.getStatusCode());
        List<?> items = (List<?>) snapshot.getBody().get("items");
        String firstItemId = (String) ((Map<?, ?>) items.get(0)).get("queueItemId");
        ResponseEntity<Map> withdrawn = restClient.exchange(
                queueUrl + "/" + firstItemId, HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, withdrawn.getStatusCode());
        assertEquals(4, ((Number) withdrawn.getBody().get("outstandingCount")).intValue());
        ResponseEntity<Map> unchanged = restClient.exchange(
                queueUrl + "/continue", HttpMethod.POST, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, unchanged.getStatusCode());
    }
    @Test
    void chat_withAttachments_persistsMessageAndUpdatesFiles() throws IOException {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.draft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "chat.txt", "text/plain",
                "attachment content".getBytes());
        String sseBody = "event: token\ndata: {\"content\":\"hello\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Message with attachment",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "origin", ChatRun.ORIGIN_SPAWN,
                "attachments", List.of(file.fileId())
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = chatEntity(request, headers);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("accepted", response.getBody().get("status"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, response.getBody().get("origin"));
        List<Message> messages = pollMessages(5000);
        assertFalse(messages.isEmpty());
        Message userMsg = messages.stream().filter(m -> m.getRole() == MessageRole.USER).findFirst().orElseThrow();
        assertEquals("Message with attachment", userMsg.getContent());
        assertNotNull(userMsg.getAttachments());
        assertTrue(userMsg.getAttachments().contains(file.fileId().toString()));
        FileStorageService.ChatAttachment updated = fileBindingService
                .findChatAttachment(file.fileId()).orElseThrow();
        assertEquals(userMsg.getId(), updated.messageId());
        Message assistantMsg = messages.stream().filter(m -> m.getRole() == MessageRole.ASSISTANT).findFirst().orElse(null);
        assertNotNull(assistantMsg, "Assistant reply should be persisted");
        assertEquals("hello", assistantMsg.getContent());
        String attachedRunId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(attachedRunId)).orElseThrow();
            assertEquals("succeeded", settled.getStatus());
            assertEquals("success", settled.getTerminalOutcome());
        });
        ChatRun run = chatRunRepository.findById(UUID.fromString(attachedRunId)).orElseThrow();
        assertEquals("succeeded", run.getStatus());
        assertEquals("success", run.getTerminalOutcome());
        assertEquals(userMsg.getId().toString(), run.getUserMessageId());
        assertEquals(assistantMsg.getId().toString(), run.getAssistantMessageId());
        ResponseEntity<Map> recovered = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + run.getId(), HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, recovered.getBody().get("origin"));
        ResponseEntity<Map> runList = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/runs",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, runList.getStatusCode());
        assertEquals(sessionId, runList.getBody().get("sessionId"));
        List<Map<String, Object>> runItems = (List<Map<String, Object>>) runList.getBody().get("runs");
        assertEquals(1, runItems.size());
        assertEquals(run.getId().toString(), runItems.getFirst().get("runId"));
        assertEquals("succeeded", runItems.getFirst().get("status"));
        assertNull(response.getBody().get("operationId"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, run.getId().toString()), "the terminal must write exactly one chat_run_history row");
    }
    @Test
    void relayedTokenEvent_isStampedWithDispatchRunIdWhenTheAgentOmitsIt() {
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("hello");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                        && runId.equals(String.valueOf(map.get("runId")))),
                any());
    }
    @Test
    void relayedTokenEvent_keepsAnExplicitAgentRunId() {
        String sseBody = "event: token\ndata: {\"content\":\"hello\",\"runId\":\"agent-stated-run\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] responseBody = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, responseBody.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(responseBody);
            }
        });
        ResponseEntity<Map> response = postChat("hello");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                        && "agent-stated-run".equals(String.valueOf(map.get("runId")))),
                any());
    }
    @Test
    void participantAttributionDoesNotCrossUnderConcurrentRuns() throws Exception {
        String[] pair = seedMentionPair("AttributionMember");
        assertFalse(pair[0].equals(pair[1]), "the two runs must have different responders");
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("event: token\ndata: {\"content\":\"live\"}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                release.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (IOException | InterruptedException gone) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            ResponseEntity<Map> first = postChat("attribution A");
            ResponseEntity<Map> second = postChatWithTo("attribution B", List.of(pair[1]));
            assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
            assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
            String runA = (String) first.getBody().get("runId"),
                runB = (String) second.getBody().get("runId");
            assertFalse(runA.equals(runB), "the two submissions must be two distinct runs");
            await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(2,
                    jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                    + "AND status NOT IN ('succeeded','failed','cancelled','partial','ambiguous')",
                            Integer.class, sessionId)));
            dispatchRelayedToken(runA, "from-a");
            dispatchRelayedToken(runB, "from-b");
            dispatchRelayedToken(runA, "from-a-again");
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-a".equals(map.get("content"))
                            && runA.equals(String.valueOf(map.get("runId")))),
                    eq(pair[0]));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-b".equals(map.get("content"))
                            && runB.equals(String.valueOf(map.get("runId")))),
                    eq(pair[1]));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-a-again".equals(map.get("content"))
                            && runA.equals(String.valueOf(map.get("runId")))),
                    eq(pair[0]));
        } finally {
            release.countDown();
        }
    }
    private void dispatchRelayedToken(String runId, String content) {
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId, "token",
                "{\"content\":\"" + content + "\"}", runId, "req-" + content, userId, workspaceId, null);
    }
    @Test
    void userQuestionRelayStoresTheRowAndKeepsTheBodyOffTheSessionStream() {
        String questionBody = "which branch should I rebase onto?";
        UUID runUuid = UUID.randomUUID();
        chatRunRepository.saveAndFlush(new ChatRun(runUuid.toString(), sessionId, userId, workspaceId,
                "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "workspace", "streaming"));
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId,
                "session_question_asked", "{\"question\":\"" + questionBody + "\"}", runUuid.toString(),
                "req-uq-1", userId, workspaceId, null);
        var pending = userQuestionRepository.findByRunIdAndStateIn(runUuid,
                List.of(com.cc01cc.p.xihe.cp.auth.entity.UserQuestion.STATE_PENDING));
        assertEquals(1, pending.size(), "the relay writes exactly one durable question");
        assertEquals(questionBody, pending.getFirst().getPrompt());
        assertEquals(userId, pending.getFirst().getAddresseeUserId().toString(),
                "the addressee is the run owner (v1)");
        org.mockito.Mockito.verify(sseEmitterManager, org.mockito.Mockito.never())
                .send(eq(sessionId), eq("session_question_asked"), any(), any());
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId,
                "session_question_asked", "{\"question\":\"second question\"}", runUuid.toString(),
                "req-uq-2", userId, workspaceId, null);
        assertEquals(1, userQuestionRepository.findByRunIdAndStateIn(runUuid,
                        List.of(com.cc01cc.p.xihe.cp.auth.entity.UserQuestion.STATE_PENDING)).size(),
                "QUESTION_ALREADY_PENDING is refused at the relay instead of duplicating the row");
    }
    @Test
    void sessionMonitor_returnsAggregateWithHistoryAndReadiness() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Monitor aggregate",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> submitted = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, submitted.getStatusCode());
        String runId = (String) submitted.getBody().get("runId");
        await().atMost(10, TimeUnit.SECONDS).until(() ->
                "succeeded".equals(chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus()));
        ResponseEntity<Map> monitor = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, monitor.getStatusCode());
        Map<String, Object> body = monitor.getBody();
        assertNotNull(body.get("generatedAt"));
        Map<String, Object> sessionView = (Map<String, Object>) body.get("session");
        assertEquals(sessionId, sessionView.get("id"));
        assertEquals(chatConnection().getId().toString(), sessionView.get("providerConnectionId"));
        List<Map<String, Object>> activity = (List<Map<String, Object>>) body.get("activity");
        assertTrue(activity.isEmpty(), "terminal run must not stay in the activity block");
        Map<String, Object> history = (Map<String, Object>) body.get("history");
        assertEquals(20, history.get("windowSize"));
        assertEquals(Map.of("success", 1), history.get("counts"));
        List<Map<String, Object>> recent = (List<Map<String, Object>>) history.get("recent");
        assertEquals(1, recent.size());
        assertEquals(runId, recent.getFirst().get("runId"));
        assertEquals("success", recent.getFirst().get("terminalOutcome"));
        Map<String, Object> readiness = (Map<String, Object>) body.get("readiness");
        Map<String, Object> connection = (Map<String, Object>) readiness.get("connection");
        assertNotNull(connection, "bound session must expose its connection fact");
        assertEquals("READY", connection.get("status"));
        Map<String, Object> agent = (Map<String, Object>) readiness.get("agent");
        assertEquals("ready", agent.get("llmReady"));
        Map<String, Object> lastObserved = (Map<String, Object>) readiness.get("lastObservedRun");
        assertEquals(runId, lastObserved.get("runId"));
    }
    @Test
    void runAttempts_relaysTelemetryDurablyAndServesReadSurface() {
        String attempt1 = UUID.randomUUID().toString();
        String attempt2 = UUID.randomUUID().toString();
        String attempt3 = UUID.randomUUID().toString();
        String sseBody = "event: transport_progress\ndata: {\"requestId\":\"r1\",\"runId\":\"not-trusted\","
                + "\"attemptId\":\"" + attempt1 + "\",\"seq\":1,\"stage\":\"attempt_started\","
                + "\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_progress\ndata: {\"requestId\":\"r1\",\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"stage\":\"first_chunk\",\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":83}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"stage\":\"attempt_finished\",\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":2000}\n\n"
                + "event: transport_attempt\ndata: {\"requestId\":\"r1\",\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"startedAt\":\"2026-10-14T01:00:00Z\",\"endedAt\":\"2026-10-14T01:00:02Z\","
                + "\"durationMs\":2000,\"outcome\":\"success\",\"errorCode\":null,"
                + "\"firstChunkMs\":83,\"chunkCount\":5,\"uploadBytes\":null,\"downloadBytes\":null}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt2 + "\","
                + "\"seq\":2,\"stage\":\"attempt_started\",\"startedAt\":\"2026-10-14T01:00:03Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_attempt\ndata: {\"attemptId\":\"" + attempt2 + "\","
                + "\"seq\":2,\"startedAt\":\"2026-10-14T01:00:03Z\",\"endedAt\":\"2026-10-14T01:00:04Z\","
                + "\"durationMs\":900,\"outcome\":\"error\",\"errorCode\":429,"
                + "\"firstChunkMs\":null,\"chunkCount\":0}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt3 + "\","
                + "\"seq\":3,\"stage\":\"attempt_started\",\"startedAt\":\"2026-10-14T01:00:05Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt3 + "\","
                + "\"seq\":3,\"stage\":\"first_chunk\",\"startedAt\":\"2026-10-14T01:00:05Z\",\"elapsedMs\":140}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"broken\"}\n\n"
                + "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Transport telemetry",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> submitted = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, submitted.getStatusCode());
        String runId = (String) submitted.getBody().get("runId");
        await().atMost(10, TimeUnit.SECONDS).until(() -> {
            ResponseEntity<Map> polled = restClient.exchange(
                    baseUrl + "/api/v1/chat/runs/" + runId + "/attempts", HttpMethod.GET,
                    new HttpEntity<>(headers), Map.class);
            if (polled.getStatusCode() != HttpStatus.OK) {
                return false;
            }
            List<Map<String, Object>> rows = (List<Map<String, Object>>) polled.getBody().get("attempts");
            return rows.size() == 3 && "partial".equals(rows.get(2).get("outcome"));
        });
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(runId, response.getBody().get("runId"));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("attempts");
        assertEquals(3, rows.size());
        Map<String, Object> first = rows.get(0);
        assertEquals(attempt1, first.get("attemptId"));
        assertEquals(1, ((Number) first.get("seq")).intValue());
        assertEquals("terminal", first.get("status"));
        assertEquals("success", first.get("outcome"));
        assertEquals(2000, ((Number) first.get("durationMs")).intValue());
        assertEquals(83, ((Number) first.get("firstChunkMs")).intValue());
        assertEquals(5, ((Number) first.get("chunkCount")).intValue());
        assertNull(first.get("errorCode"));
        assertNull(first.get("uploadBytes"));
        assertNull(first.get("downloadBytes"));
        assertEquals("attempt_finished", first.get("lastProgressStage"));
        Map<String, Object> second = rows.get(1);
        assertEquals("error", second.get("outcome"));
        assertEquals(429, ((Number) second.get("errorCode")).intValue());
        Map<String, Object> third = rows.get(2);
        assertEquals(attempt3, third.get("attemptId"));
        assertEquals("terminal", third.get("status"));
        assertEquals("partial", third.get("outcome"));
        assertNull(third.get("durationMs"));
        assertNull(third.get("chunkCount"));
        assertEquals("first_chunk", third.get("lastProgressStage"));
        assertEquals(140, ((Number) third.get("lastProgressElapsedMs")).intValue());
        ChatRun persisted = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(persisted.getProvider(), first.get("provider"));
        assertEquals(persisted.getModel(), first.get("model"));
        assertEquals(persisted.getProviderConnectionId(), first.get("connectionId"));
        Map<String, Object> aggregate = (Map<String, Object>) response.getBody().get("aggregate");
        assertEquals(3, ((Number) aggregate.get("attemptCount")).intValue());
        assertEquals(1, ((Number) aggregate.get("failedCount")).intValue());
        assertEquals(1, ((Number) aggregate.get("partialCount")).intValue());
    }
    @Test
    void runAttempts_enforcesRunScopedAuthorization() {
        ResponseEntity<Map> unauthorized = restClient.getForEntity(
                baseUrl + "/api/v1/chat/runs/" + UUID.randomUUID() + "/attempts", Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthorized.getStatusCode());
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> unknown = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + UUID.randomUUID() + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode());
        assertEquals("RUN_NOT_FOUND", unknown.getBody().get("code"));
        ResponseEntity<Map> malformed = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/not-a-uuid/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, malformed.getStatusCode());
        assertEquals("RUN_NOT_FOUND", malformed.getBody().get("code"));
        User foreignOwner = userRepository.save(new User(
                "chat-ctrl-foreign-" + UUID.randomUUID() + "@test.com", "hash", "Foreign Owner"));
        ChatRun foreign = new ChatRun(UUID.randomUUID().toString(), sessionId,
                foreignOwner.getId().toString(), workspaceId, "foreign-" + UUID.randomUUID(),
                "hash-foreign", "custom-openai-compatible", "wire-model", "none", "running");
        foreign.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        chatRunRepository.saveAndFlush(foreign);
        ResponseEntity<Map> forbidden = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + foreign.getId() + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());
        assertEquals("FORBIDDEN", forbidden.getBody().get("code"));
    }
    @Test
    void sessionMonitor_activityShowsNonTerminalRunWithLeaseExpiry() {
        Instant now = Instant.now();
        ChatRun running = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "monitor-running-" + UUID.randomUUID(), "hash-running", "custom-openai-compatible",
                "wire-model", "none", "running");
        running.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        running.setLeaseOwner("test-lease");
        running.setLeaseExpiresAt(now.minusSeconds(60));
        chatRunRepository.saveAndFlush(running);
        ChatRun terminal = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "monitor-terminal-" + UUID.randomUUID(), "hash-terminal", "custom-openai-compatible",
                "wire-model", "none", "succeeded");
        terminal.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        terminal.setTerminalOutcome("success");
        terminal.setTerminalAt(now);
        chatRunRepository.saveAndFlush(terminal);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> monitor = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, monitor.getStatusCode());
        List<Map<String, Object>> activity = (List<Map<String, Object>>) monitor.getBody().get("activity");
        assertEquals(1, activity.size(), "only the non-terminal run belongs to activity");
        assertEquals(running.getId().toString(), activity.getFirst().get("runId"));
        assertEquals("running", activity.getFirst().get("status"));
        assertEquals(true, activity.getFirst().get("leaseExpired"));
        Map<String, Object> history = (Map<String, Object>) monitor.getBody().get("history");
        assertEquals(Map.of("success", 1), history.get("counts"));
        List<Map<String, Object>> recent = (List<Map<String, Object>>) history.get("recent");
        assertEquals(terminal.getId().toString(), recent.getFirst().get("runId"));
    }
    @Test
    void sessionMonitor_rejectsMalformedAndUnknownSessions() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> malformed = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/not-a-uuid/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
        assertEquals("INVALID_REQUEST", malformed.getBody().get("code"));
        ResponseEntity<Map> unknown = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + UUID.randomUUID() + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode());
        assertEquals("SESSION_NOT_FOUND", unknown.getBody().get("code"));
    }
    @Test
    void sessionMonitor_hidesSessionFromOtherUsers() {
        String email2 = "chat-ctrl-other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email2, TestDataFactory.PASSWORD, "Other"), AuthResponse.class);
        User user2 = userRepository.findByEmail(email2).orElseThrow();
        Workspace ws2 = workspaceFixture.createOwnedWorkspace("chat-test-other", user2.getId().toString());
        workspaceFixture.bindWorkspaceRole(ws2.getId().toString(), user2.getId().toString(), WorkspaceRole.OWNER);
        String token2 = jwtTokenProvider.createAccessToken(
                user2.getId().toString(), email2, "USER", ws2.getId().toString(), 0);
        HttpHeaders headers2 = new HttpHeaders();
        headers2.setBearerAuth(token2);
        ResponseEntity<Map> foreign = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers2), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());
        assertEquals("SESSION_NOT_FOUND", foreign.getBody().get("code"));
    }
    @Test
    void chat_whenNoEffectiveModelExists_returns503BeforePersisting() throws Exception {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setModelProvider(null);
        session.setModelName(null);
        session.setProviderConnectionId(null);
        session.setConnectionRevision(null);
        sessionRepository.saveAndFlush(session);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            long before = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(UUID.fromString(sessionId), null).participantId().toString();
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "This must not be persisted",
                    "toParticipantIds", List.of(primaryParticipantId),
                    "workspaceId", workspaceId,
                    "userId", userId
            );
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            var failure = org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.web.client.HttpServerErrorException.ServiceUnavailable.class,
                    () -> restClient.exchange(
                            baseUrl + "/api/v1/chat", HttpMethod.POST,
                            chatEntity(request, headers), Map.class));
            Map body = objectMapper.readValue(failure.getResponseBodyAsString(), Map.class);
            assertEquals(503, failure.getStatusCode().value());
            assertEquals("LLM_NOT_CONFIGURED", body.get("code"));
            assertEquals("effective_model_missing", body.get("reason"));
            assertTrue(String.valueOf(body.get("detail")).contains("workspace/user/instance"),
                    "the diagnosis names the effective chain: " + body);
            assertEquals(before, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size());
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_whenAgentIsDownButAnEffectiveModelExists_queuesForTransportRecovery() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            AGENT_AVAILABLE.set(false);
            healthMonitor.pollHealth();
            long before = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(UUID.fromString(sessionId), null).participantId().toString();
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Queue once the transport returns",
                    "toParticipantIds", List.of(primaryParticipantId),
                    "workspaceId", workspaceId,
                    "userId", userId
            );
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            TestRestClient noErrorClient = new TestRestClient();
            noErrorClient.setErrorHandler(new org.springframework.web.client.ResponseErrorHandler() {
                @Override
                public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                    return false;
                }
            });
            ResponseEntity<Map> response = noErrorClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            assertEquals("agent_down", response.getBody().get("reason"));
            ChatRun run = chatRunRepository.findById(UUID.fromString(String.valueOf(response.getBody().get("runId"))))
                    .orElseThrow();
            assertEquals("queued", run.getStatus());
            assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size() > before);
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_usesAUserLayerProfileWhenAgentHealthOnlyReportsTheInstanceLayerMissing() {
        Session unbound = new Session(workspaceId, userId, "Personal default");
        unbound.setId(UUID.randomUUID());
        unbound.setConfigSnapshot(objectMapper.createObjectNode());
        var connection = chatConnection();
        var templateRef = apiRequestTemplates.builtinRef(
                connection.getApiTypeId(), connection.getApiTypeVersion());
        unbound.setContextTemplateLayer(templateRef.path("layer").asText());
        unbound.setContextTemplateId(UUID.fromString(templateRef.path("templateId").asText()));
        unbound.setContextTemplateVersion(templateRef.path("version").asInt());
        sessionRepository.saveAndFlush(unbound);
        bindPrimaryParticipant(unbound.getId().toString(), sessionPrincipal.getId().toString());
        String unboundBranchId = branchPathService.ensureRootBranchId(unbound.getId().toString());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(userId), null);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(unbound.getId(), null).participantId().toString();
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(Map.of(
                            "sessionId", unbound.getId().toString(),
                            "branchId", unboundBranchId,
                            "content", "Use my personal provider",
                            "toParticipantIds", List.of(primaryParticipantId),
                            "workspaceId", workspaceId,
                            "userId", userId), headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
            ChatRun run = chatRunRepository.findById(UUID.fromString(String.valueOf(response.getBody().get("runId"))))
                    .orElseThrow();
            assertEquals(connection.getProviderId(), run.getProvider());
            assertEquals("wire-model", run.getModel());
            assertEquals(connection.getId().toString(), run.getProviderConnectionId());
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_whenTransportFailsAfterReadyQueuesAndPersistsQueuedRunStatus() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        String idempotencyKey = "transport-queue-status-" + UUID.randomUUID();
        try {
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Queue after a transport-only failure",
                    "toParticipantIds", List.of(primaryParticipantId()),
                    "workspaceId", workspaceId,
                    "userId", userId,
                    "branchId", branchId);
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Idempotency-Key", idempotencyKey);
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            ChatRun run = chatRunRepository.findByUserIdAndSessionIdAndIdempotencyKey(
                    userId, sessionId, idempotencyKey).orElseThrow();
            assertEquals("queued", run.getStatus());
            assertEquals(run.getId().toString(), response.getBody().get("runId"));
            assertEquals(1, requestQueue.size());
        } finally {
            requestQueue.clear();
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    private static java.util.List<String> suppressionLines(
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        return appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("event=chat_run_terminal_emit_suppressed"))
                .toList();
    }
    @Test
    void aQueuedRunAlreadyTerminalizedByReconciliationIsNotTerminalizedByTheDrain() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        String idempotencyKey = "collision-" + UUID.randomUUID();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Parked, then expired, then drained",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "branchId", branchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        try {
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            String runId = String.valueOf(response.getBody().get("runId"));
            assertEquals(1, requestQueue.size());
            chatRunTerminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                    runId, java.util.List.of("queued"), "ambiguous", "ambiguous", "QUEUE_EXPIRED",
                    "The queued chat request expired before the agent recovered", 0, 0,
                    ChatRunTerminalService.TerminalSource.RECONCILIATION, null, null));
            assertEquals("ambiguous", jdbcTemplate.queryForObject(
                    "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId));
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(0, requestQueue.size(),
                    "the drain must consume the stale entry"));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                    Integer.class, runId), "the run must keep exactly one terminal history row");
            assertEquals("ambiguous", jdbcTemplate.queryForObject(
                    "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId),
                    "the loser must not rewrite the terminal status");
            assertEquals("QUEUE_EXPIRED", jdbcTemplate.queryForObject(
                    "SELECT error_code FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId),
                    "the first writer's code must survive");
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                    assertTrue(suppressionLines(appender).stream().anyMatch(line ->
                                    line.contains("runId=" + runId) && line.contains("errorCode=CHAT_IN_PROGRESS")),
                            "the guard's refusal must be logged as suppressed: " + suppressionLines(appender)));
            assertEquals(List.of(), suppressionLines(appender).stream()
                            .filter(line -> line.contains("errorCode=AGENT_UNAVAILABLE")).toList(),
                    "constraint 1: the drain must never terminalize TTL expiry");
        } finally {
            controllerLogger.detachAppender(appender);
            requestQueue.clear();
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void aRequestQueuedAfterTheRecoveryDrainAlreadyRanIsStillDelivered() throws Exception {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        java.util.concurrent.CountDownLatch reachedTheQueueBranch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch recoveryHasAlreadyRun = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            reachedTheQueueBranch.countDown();
            assertTrue(recoveryHasAlreadyRun.await(15, java.util.concurrent.TimeUnit.SECONDS),
                    "the recovery must happen while this submit is still persisting");
            return invocation.callRealMethod();
        }).when(chatSubmissionService).persistRunStatus(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("queued"));
        String idempotencyKey = "queue-after-recovery-" + UUID.randomUUID();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Queued while the recovery already ran",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "branchId", branchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        java.util.concurrent.CompletableFuture<ResponseEntity<Map>> pending =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> restClient.exchange(
                        baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class));
        try {
            assertTrue(reachedTheQueueBranch.await(20, java.util.concurrent.TimeUnit.SECONDS),
                    "the submit must reach the queued branch");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            recoveryHasAlreadyRun.countDown();
            ResponseEntity<Map> response = pending.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            String queuedRunId = chatRunRepository
                    .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey)
                    .orElseThrow().getId().toString();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
                assertEquals(1, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                                Integer.class, queuedRunId),
                        "a request parked after the recovery drain must still be delivered");
                assertEquals("succeeded", jdbcTemplate.queryForObject(
                                "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, queuedRunId),
                        "the wedged run must not stay queued forever");
            });
        } finally {
            recoveryHasAlreadyRun.countDown();
            org.mockito.Mockito.doCallRealMethod().when(chatSubmissionService)
                    .persistRunStatus(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_queuedRunIsRedeliveredAfterTheAgentRecovers() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        String idempotencyKey = "queue-redeliver-" + UUID.randomUUID();
        try {
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Deliver this after the agent recovers",
                    "toParticipantIds", List.of(primaryParticipantId()),
                    "workspaceId", workspaceId,
                    "userId", userId,
                    "branchId", branchId);
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Idempotency-Key", idempotencyKey);
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"),
                    "agent down + llmReady ⇒ the run is parked for transport recovery");
            String queuedRunId = chatRunRepository
                    .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey)
                    .orElseThrow().getId().toString();
            assertEquals(1, requestQueue.size(), "the request must be parked exactly once");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
                assertEquals(1, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                                Integer.class, queuedRunId),
                        "the queued run must be redelivered to the agent after recovery");
                Map<String, Object> row = jdbcTemplate.queryForMap(
                        "SELECT status, error_code FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", queuedRunId);
                assertEquals("succeeded", row.get("status"),
                        "a redelivered run must finish succeeded, not failed/CHAT_IN_PROGRESS");
                assertNull(row.get("error_code"),
                        "no error code may be attached to a run that was actually delivered");
                assertEquals(0, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM chat_run_history WHERE CAST(run_id AS VARCHAR) = ? "
                                        + "AND (to_status = 'failed' OR error_code IS NOT NULL)",
                                Integer.class, queuedRunId),
                        "the CHAT_IN_PROGRESS terminal must never be written for this run");
            });
            assertEquals(0, requestQueue.size(), "the drain must consume the queue, not be cleared by the test");
        } finally {
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_repeatedIdempotencyKeyDoesNotStartSecondRun() throws IOException, InterruptedException {
        AtomicReference<Integer> agentCalls = new AtomicReference<>(0);
        UUID inboxId = UUID.randomUUID();
        UUID childSessionId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        String inboxPayload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"success\"}";
        jdbcTemplate.update("INSERT INTO inbox (id, to_session_id, type, ref, payload_pointer, created_at) "
                        + "VALUES (?, ?, 'child_terminal', ?, CAST(? AS JSONB), CURRENT_TIMESTAMP)",
                inboxId, UUID.fromString(sessionId), childRunId, inboxPayload);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            agentCalls.updateAndGet(value -> value + 1);
            byte[] body = ("event: token\ndata: {\"content\":\"once\"}\n\n"
                    + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Idempotent message",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "idempotency-test-key");
        ResponseEntity<Map> first = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        ResponseEntity<Map> second = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, first.getBody().get("origin"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, second.getBody().get("origin"));
        assertFalse(first.getBody().containsKey("operationId"));
        assertFalse(second.getBody().containsKey("operationId"));
        assertEquals(first.getBody().get("runId"), jdbcTemplate.queryForObject(
                "SELECT injected_run_id::text FROM inbox WHERE id = ?", String.class, inboxId),
                "the first parent Run must claim the pending Inbox row");
        await().during(1, TimeUnit.SECONDS).atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1, agentCalls.get()));
        assertEquals("succeeded", chatRunRepository.findById(UUID.fromString((String) first.getBody().get("runId"))).orElseThrow().getStatus());
        assertEquals(first.getBody().get("runId"), jdbcTemplate.queryForObject(
                "SELECT injected_run_id::text FROM inbox WHERE id = ?", String.class, inboxId),
                "an idempotency replay returns the original Run and never transfers its Inbox claim");
        Map<String, Object> otherBranchRequest = new LinkedHashMap<>(request);
        otherBranchRequest.put("branchId", UUID.randomUUID().toString());
        ResponseEntity<Map> branchConflict = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(otherBranchRequest, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, branchConflict.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", branchConflict.getBody().get("code"));
        Map<String, Object> conflictingRequest = Map.of(
                "sessionId", sessionId,
                "content", "A different payload",
                "workspaceId", workspaceId,
                "userId", userId
        );
        ResponseEntity<Map> conflict = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(conflictingRequest, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", conflict.getBody().get("code"));
    }
    @Test
    void publicChatDoesNotReplaySpawnRun() {
        String key = UUID.randomUUID().toString();
        ChatRun spawnRun = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                key, "same-request-hash", "provider", "model", "workspace", "accepted");
        spawnRun.setOrigin(ChatRun.ORIGIN_SPAWN);
        chatRunRepository.saveAndFlush(spawnRun);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Same payload",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", response.getBody().get("code"));
        assertEquals("Idempotency-Key belongs to a derived run", response.getBody().get("detail"));
    }
    @Test
    void chat_toolEventsCreateOperationRecordAndAgentAttempt() throws IOException, InterruptedException {
        String toolCallId = UUID.randomUUID().toString();
        String sseBody = "event: tool_call\ndata: {\"type\":\"tool_call\",\"tool\":\"read_file\",\"arguments\":{\"path\":\"README.md\"},\"run_id\":\""
                + toolCallId + "\"}\n\n"
                + "event: tool_result\ndata: {\"type\":\"tool_result\",\"tool\":\"read_file\",\"result\":\"content\",\"run_id\":\""
                + toolCallId + "\"}\n\n"
                + "event: token\ndata: {\"content\":\"done\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(sseBody.getBytes(StandardCharsets.UTF_8));
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Read a file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        pollMessages(5000);
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID) AND source = 'agent'",
                    Integer.class, runId, toolCallId));
            assertEquals("completed", jdbcTemplate.queryForObject(
                    "SELECT status FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID)",
                    String.class, runId, toolCallId));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM mcp_attempts a JOIN mcp_invocations i ON a.invocation_id = i.id "
                            + "WHERE i.run_id = CAST(? AS UUID) AND i.tool_call_id = CAST(? AS UUID) "
                            + "AND a.stage = 'agent_tool' AND a.status = 'succeeded'",
                    Integer.class, runId, toolCallId));
        });
    }
    @Test
    void chat_whenAgentStreamEndsWithoutDone_marksRunAmbiguousAndDoesNotRetry() throws IOException, InterruptedException {
        AtomicReference<Integer> agentCalls = new AtomicReference<>(0);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            agentCalls.updateAndGet(value -> value + 1);
            byte[] body = "event: token\ndata: {\"content\":\"possibly charged\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        String idempotencyKey = "ambiguous-stream-key";
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "May have executed",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        ResponseEntity<Map> first = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        List<Message> messages = pollMessages(5000);
        assertTrue(messages.stream().anyMatch(message -> "possibly charged".equals(message.getContent())));
        String ambiguousRunId = (String) first.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(ambiguousRunId)).orElseThrow();
            assertEquals("ambiguous", settled.getStatus());
            assertEquals("ambiguous", settled.getTerminalOutcome());
        });
        ResponseEntity<Map> duplicate = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, duplicate.getStatusCode());
        assertEquals(first.getBody().get("runId"), duplicate.getBody().get("runId"));
        assertEquals(1, agentCalls.get());
    }
    @Test
    void chat_providerStreamErrorPersistsDurableAmbiguousTerminalWithStableErrorCode()
            throws IOException {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = ("event: error\n"
                    + "data: {\"code\":\"LLM_PROVIDER_UNREACHABLE\",\"outcome\":\"ambiguous\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "provider stream error",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        assertEquals(runId, jdbcTemplate.queryForObject(
                "SELECT CAST(id AS VARCHAR) FROM chat_runs WHERE CAST(id AS UUID) = CAST(? AS UUID)",
                String.class, runId),
                "the 202 runId must name the durable chat_runs row");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("ambiguous", settled.getStatus());
            assertEquals("ambiguous", settled.getTerminalOutcome());
            assertEquals("LLM_PROVIDER_UNREACHABLE", settled.getErrorCode());
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID) "
                            + "AND event_type = 'terminal' AND to_status = 'ambiguous' "
                            + "AND terminal_outcome = 'ambiguous' "
                            + "AND error_code = 'LLM_PROVIDER_UNREACHABLE'",
                    Integer.class, runId),
                    "the provider failure must persist one ambiguous terminal history row");
            assertEquals(0, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID) "
                            + "AND to_status = 'succeeded'",
                    Integer.class, runId),
                    "a provider stream error must never be recorded as succeeded");
        });
    }
    @Test
    void chat_forwardsAttachmentsToAgent() throws IOException, InterruptedException {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.draft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "agent.png", "image/png",
                "img".getBytes());
        final String[] capturedBody = new String[1];
        final String[] capturedUserId = new String[1];
        final String[] capturedWorkspaceId = new String[1];
        final String[] capturedSessionId = new String[1];
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                capturedBody[0] = new String(exchange.getRequestBody().readAllBytes());
                capturedUserId[0] = exchange.getRequestHeaders().getFirst("X-User-Id");
                capturedWorkspaceId[0] = exchange.getRequestHeaders().getFirst("X-Workspace-Id");
                capturedSessionId[0] = exchange.getRequestHeaders().getFirst("X-Session-Id");
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("data: {\"content\":\"ok\"}\n\n".getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please analyze",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "attachments", List.of(file.fileId())
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = chatEntity(request, headers);
        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        long deadline = System.currentTimeMillis() + 5000;
        while (capturedBody[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertNotNull(capturedBody[0], "Agent request body should be captured");
        Map<String, Object> agentRequest = objectMapper.readValue(capturedBody[0], Map.class);
        assertTrue(agentRequest.containsKey("attachments"));
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) agentRequest.get("attachments");
        assertEquals(1, attachments.size());
        assertEquals(file.fileId().toString(), attachments.get(0).get("fileId"));
        assertEquals("/api/v1/files/" + file.fileId(), attachments.get(0).get("url"));
        assertEquals(userId, agentRequest.get("userId"));
        assertEquals(userId, capturedUserId[0]);
        assertEquals(workspaceId, agentRequest.get("workspaceId"));
        assertEquals(workspaceId, capturedWorkspaceId[0]);
        assertEquals(sessionId, capturedSessionId[0]);
    }
    @Test
    void chat_preservesAttachmentNotFoundAndOwnershipErrors() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", "Attachment ownership check");
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("attachments", List.of(UUID.randomUUID().toString()));
        ResponseEntity<Map> missing = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
        assertEquals("ATTACHMENT_NOT_FOUND", missing.getBody().get("code"));
        com.cc01cc.p.xihe.cp.chat.entity.Session otherSession =
                new com.cc01cc.p.xihe.cp.chat.entity.Session(workspaceId, userId, "Other session");
        otherSession.setId(UUID.randomUUID());
        otherSession.setConfigSnapshot(objectMapper.createObjectNode());
        UUID otherSessionId = sessionRepository.saveAndFlush(otherSession).getId();
        FileStorageService.ChatAttachment otherSessionFile = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId), otherSessionId,
                "other-session.txt");
        request.put("attachments", List.of(otherSessionFile.fileId().toString()));
        ResponseEntity<Map> forbidden = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());
        assertEquals("FORBIDDEN", forbidden.getBody().get("code"));
    }
    @Test
    void chat_rejectsInvalidToolTimeoutsBeforeAnyRunSideEffect() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (Object bad : List.of(86400, 601, 31, 0, -5, "abc", 12.5)) {
            Map<String, Object> request = new java.util.HashMap<>();
            request.put("sessionId", sessionId);
            request.put("content", "run a long command");
            request.put("toolTimeouts", Map.of("execute_command", bad));
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), "value " + bad);
            assertEquals("INVALID_REQUEST", response.getBody().get("code"), "value " + bad);
        }
        Map<String, Object> wrongType = new java.util.HashMap<>();
        wrongType.put("sessionId", sessionId);
        wrongType.put("content", "run a long command");
        wrongType.put("toolTimeouts", List.of(20));
        ResponseEntity<Map> wrongTypeResponse = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(wrongType, headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, wrongTypeResponse.getStatusCode());
        assertEquals("INVALID_REQUEST", wrongTypeResponse.getBody().get("code"));
    }
    @Test
    @SuppressWarnings("unchecked")
    void chat_forwardsPerCallToolTimeoutsToAgentPayload() throws IOException, InterruptedException {
        final String[] capturedBody = new String[1];
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                capturedBody[0] = new String(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "run a long command",
                "toParticipantIds", List.of(primaryParticipantId()),
                "toolMode", "workspace",
                "toolTimeouts", Map.of("execute_command", 20));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        long deadline = System.currentTimeMillis() + 5000;
        while (capturedBody[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertNotNull(capturedBody[0], "Agent request body should be captured");
        Map<String, Object> agentRequest = objectMapper.readValue(capturedBody[0], Map.class);
        assertFalse(agentRequest.containsKey("parentRunId"),
                "PLAN-0660 T5.16: a root Run must not claim a parent Run on the wire");
        Map<String, Object> waits = (Map<String, Object>) agentRequest.get("toolWaits");
        Map<String, Object> origins = (Map<String, Object>) agentRequest.get("toolWaitOrigins");
        Map<String, Object> rawTimeouts = (Map<String, Object>) agentRequest.get("toolTimeouts");
        assertNotNull(waits, "payload must carry toolWaits");
        assertEquals(24, ((Number) waits.get("execute_command")).intValue(),
                "Agent wait = per-call 20 + 4");
        assertEquals("per-call", origins.get("execute_command"));
        assertEquals(20, ((Number) rawTimeouts.get("execute_command")).intValue(),
                "raw per-call value travels for the inbound header");
    }
    @Test
    void dispatchPayloadCarriesParentRunIdOnlyForChildRuns() {
        Map<String, Object> rootRequest = new LinkedHashMap<>();
        ChatController.putParentRunId(rootRequest, null);
        ChatController.putParentRunId(rootRequest, "  ");
        assertFalse(rootRequest.containsKey("parentRunId"),
                "a root Run must not claim a parent Run");
        String parentRunId = UUID.randomUUID().toString();
        Map<String, Object> childRequest = new LinkedHashMap<>();
        ChatController.putParentRunId(childRequest, parentRunId);
        assertEquals(parentRunId, childRequest.get("parentRunId"));
    }
    @Test
    @SuppressWarnings("unchecked")
    void chat_enrichesLiveApprovalRequestWithPolicySummary() throws IOException {
        String requestId = UUID.randomUUID().toString();
        String sseBody = "event: approval_request\n"
                + "data: {\"requestId\":\"" + requestId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\","
                + "\"details\":\"{\\\"tool\\\":\\\"write_file\\\",\\\"arguments\\\":{\\\"path\\\":\\\"secret.md\\\"}}\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\",\"agentOnly\":\"discard\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please write the file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), payload.capture(), eq(primaryParticipantId()));
        Map<String, Object> event = (Map<String, Object>) payload.getValue();
        Map<String, Object> policy = (Map<String, Object>) event.get("policy");
        assertEquals(requestId, event.get("requestId"));
        assertEquals("ask", policy.get("effect"));
        assertEquals("builtin", policy.get("sourceLayer"));
        assertEquals("write", policy.get("actionClass"));
        assertEquals("structured", policy.get("shape"));
        assertTrue(policy.get("reason") instanceof String reason && !reason.isBlank());
        assertFalse(policy.toString().contains("secret.md"));
        String historyPreview = jdbcTemplate.queryForObject(
                "SELECT payload::text FROM approval_history "
                        + "WHERE request_id = CAST(? AS UUID) AND event_type = 'requested'",
                String.class, requestId);
        assertNotNull(historyPreview, "PLAN-0464 T1.5: the approval creation writes approval_history");
        assertFalse(historyPreview.contains("\"policy\""));
        assertEquals("pending", event.get("state"));
        assertEquals(Boolean.FALSE, event.get("replayed"));
        assertFalse(event.containsKey("agentOnly"));
    }
    @Test
    @SuppressWarnings("unchecked")
    void chat_answererRejectDoesNotParkTheRunOrPushACard() throws IOException {
        String requestId = UUID.randomUUID().toString();
        String sseBody = "event: approval_request\n"
                + "data: {\"requestId\":\"" + requestId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n"
                + "event: probe\ndata: {\"marker\":true}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        doReturn(Map.of("status", "accepted")).when(approvalAgentClient)
                .respond(anyString(), anyBoolean(), anyString(), any());
        doReturn(new AnswererChain.Resolution(AutoReviewAnswerer.ID,
                ApprovalAnswerer.Outcome.DENY, "denied by review"))
                .when(answererChain).resolve(any());
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please write the file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        verify(approvalAgentClient, timeout(5000)).respond(
                eq(requestId), eq(false), eq("reject"), eq("denied by review"));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("probe"), any(), eq(primaryParticipantId()));
        verify(sseEmitterManager, never()).send(eq(sessionId), eq("approval_request"), any(), any());
        ChatRun run = chatRunRepository.findById(UUID.fromString((String) response.getBody().get("runId")))
                .orElseThrow();
        assertNotEquals("awaiting_approval", run.getStatus(),
                "an answerer-rejected ask must not park the run");
    }
    @TestConfiguration
    static class TestMockConfig {
        @Bean
        @Primary
        SseEmitterManager testSseEmitterManager() {
            return Mockito.mock(SseEmitterManager.class);
        }
    }
    private String compactJson(String raw) {
        try {
            return objectMapper.writeValueAsString(objectMapper.readTree(raw));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("payload is not JSON: " + raw, e);
        }
    }
    private java.math.BigDecimal usageCost(String payload) {
        try {
            return objectMapper.readTree(payload).path("usage").path("cost").decimalValue();
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("usage payload is not JSON: " + payload, e);
        }
    }
    private String usageEventPayload(String runId) {
        String payload = jdbcTemplate.query(
                "SELECT payload::text FROM context_events "
                        + "WHERE correlation_id = ? AND event_type = 'llm.usage'",
                rs -> rs.next() ? rs.getString(1) : null, runId);
        assertNotNull(payload, "the terminal must have written the llm.usage ContextEvent");
        return compactJson(payload);
    }
    private List<Message> pollMessages(long timeoutMs) {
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
    private HttpEntity<Map<String, Object>> chatEntity(Map<String, Object> request, HttpHeaders headers) {
        Map<String, Object> body = new LinkedHashMap<>(request);
        body.putIfAbsent("branchId", branchId);
        return new HttpEntity<>(body, headers);
    }
    private String acceptedRunId(ResponseEntity<?> response) {
        assertTrue(response.getBody() instanceof Map<?, ?>,
                "a dispatched submission must carry a JSON object body, got: " + response.getBody());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertNotNull(body.get("runId"), "a dispatched submission must carry runId: " + body);
        return String.valueOf(body.get("runId"));
    }
    @Test
    void chat_withUsageEvent_persistsExtensionAndWritesTokenCount() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":120,\"outputTokens\":30,\"totalTokens\":150,"
                + "\"estimatedInputTokens\":140,\"source\":\"real\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage persistence probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("succeeded", run.getStatus());
            assertEquals(150, run.getTokenCount());
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("source"), "usage event payload must carry source tag");
            assertTrue(payload.contains("totalTokens"), "usage event payload must carry the token counts");
        });
    }
    @Test
    void chat_withUsageEvent_mapsCostFromPricingAndRelaysToUi() throws IOException {
        com.cc01cc.p.xihe.cp.config.entity.ConfigEntity pricing = new com.cc01cc.p.xihe.cp.config.entity.ConfigEntity();
        pricing.setLayer("instance");
        pricing.setDomain("pricing");
        pricing.setConfigKey("models");
        pricing.setConfigValue("{\"deepseek/deepseek-v4-flash\":{\"inputPerMTok\":0.27,\"outputPerMTok\":1.10,\"currency\":\"USD\"}}");
        configJpaRepository.save(pricing);
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":120,\"outputTokens\":30,\"totalTokens\":150,"
                + "\"estimatedInputTokens\":0,\"source\":\"real\",\"model\":\"deepseek/deepseek-v4-flash\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage cost mapping probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("\"costSource\":\"price_table\""),
                    "mapped payload must carry costSource=price_table");
            assertEquals(0, new java.math.BigDecimal("0.0000654").compareTo(usageCost(payload)),
                    "mapped payload must carry the computed cost: " + payload);
            assertTrue(payload.contains("deepseek/deepseek-v4-flash"),
                    "mapped payload must carry the model key");
        });
    }
    @Test
    void chat_withUnmappedModel_writesNullCostAndUnmappedSource() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15,"
                + "\"estimatedInputTokens\":0,\"source\":\"estimated\",\"model\":\"openai/gpt-4o\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage unmapped probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("\"costSource\":\"unmapped\""),
                    "unmapped model must carry costSource=unmapped");
            assertTrue(payload.contains("\"cost\":null"),
                    "unmapped model must carry cost=null (never 0)");
            assertTrue(payload.contains("model not in pricing config"),
                    "unmapped row must carry a costNote reason");
        });
    }
    @Test
    void chat_terminalSuccessRequestsCheckpointSeal() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"ok\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "seal on success",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("succeeded", run.getStatus());
        });
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }
    @Test
    void chat_streamingMarkedApprovalThenToolCompletionReachesSuccessTerminalAndSeals() {
        CountDownLatch releaseStream = new CountDownLatch(1);
        doReturn(Map.of("status", "accepted")).when(approvalAgentClient)
                .respond(anyString(), anyBoolean(), anyString(), any());
        String toolCallId = UUID.randomUUID().toString();
        String pendingApprovalId = UUID.randomUUID().toString();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("event: token\ndata: {\"content\":\"first\"}\n\n"
                        + "event: approval_request\n"
                        + "data: {\"requestId\":\"" + pendingApprovalId + "\",\"tool\":\"write_file\","
                        + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                        + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    releaseStream.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(("event: tool_call\n"
                        + "data: {\"type\":\"tool_call\",\"tool\":\"write_file\","
                        + "\"arguments\":{\"path\":\"a.txt\"},\"run_id\":\"" + toolCallId + "\"}\n\n"
                        + "event: tool_result\n"
                        + "data: {\"type\":\"tool_result\",\"tool\":\"write_file\",\"result\":\"ok\","
                        + "\"run_id\":\"" + toolCallId + "\"}\n\n"
                        + "event: token\ndata: {\"content\":\"done\"}\n\n"
                        + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "stream then approve",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        assertNull(response.getBody().get("operationId"), "PLAN-0464 T1.1: no operationId on the wire");
        try {
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
                assertEquals("awaiting_approval",
                        chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
            });
            verify(sseEmitterManager, timeout(5000).atLeastOnce()).send(eq(sessionId), eq("token"), any(), eq(primaryParticipantId()));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), any(), eq(primaryParticipantId()));
            String approvalRequestId = approvalService.findActiveForRun(runId, userId, workspaceId).stream()
                    .map(row -> (String) row.get("requestId"))
                    .findFirst()
                    .orElseThrow();
            ResponseEntity<Map> decision = restClient.exchange(
                    baseUrl + "/api/v1/chat/approvals/" + approvalRequestId + "/decision",
                    HttpMethod.POST, new HttpEntity<>(Map.of("decision", "once"), headers), Map.class);
            assertEquals(HttpStatus.OK, decision.getStatusCode());
            assertEquals("running",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        } finally {
            releaseStream.countDown();
        }
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("succeeded",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        });
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, runId), "PLAN-0464 T1.3: exactly one terminal history row");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("completed", jdbcTemplate.queryForObject(
                    "SELECT status FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID) AND source = 'agent'",
                    String.class, runId, toolCallId));
        });
    }
    @Test
    void chat_terminalSuccessWhileAwaitingApprovalStillTransitionsAndSeals() {
        String pendingApprovalId = UUID.randomUUID().toString();
        String sseBody = "event: token\ndata: {\"content\":\"first\"}\n\n"
                + "event: approval_request\n"
                + "data: {\"requestId\":\"" + pendingApprovalId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n"
                + "event: token\ndata: {\"content\":\"second\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseBody.getBytes(StandardCharsets.UTF_8));
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "terminal while awaiting approval",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        assertNull(response.getBody().get("operationId"), "PLAN-0464 T1.1: no operationId on the wire");
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), any(), eq(primaryParticipantId()));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("succeeded",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        });
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, runId), "PLAN-0464 T1.3: exactly one terminal history row");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }
    @Test
    void chat_agentErrorTerminalPathRequestsCheckpointSeal() throws IOException {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_PROVIDER_UNREACHABLE\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(502, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "seal on agent error",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }
    @Test
    void chatAgentFailClosedCodeSurvivesToRunTerminalAndSseError() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"RAG_QUERY_FAILED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(502, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "agent fail-closed code",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("RAG_QUERY_FAILED", run.getErrorCode());
        });
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("error"), any(), eq(primaryParticipantId()));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("done"), any(), eq(primaryParticipantId()));
    }
    @Test
    void chatToolRouteUnsupportedCodeSurvivesToRunTerminal() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_TOOL_ROUTE_UNSUPPORTED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "tool route unsupported",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_TOOL_ROUTE_UNSUPPORTED", run.getErrorCode());
        });
    }
    @Test
    void chatToolArgumentsTruncatedCodeSurvivesToRunTerminal() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_TOOL_ARGUMENTS_TRUNCATED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "tool arguments truncated",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_TOOL_ARGUMENTS_TRUNCATED", run.getErrorCode());
        });
    }
    @Test
    void chatOutputTruncatedCodeSurvivesToRunTerminalWithoutCompactionRetry() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            calls.incrementAndGet();
            byte[] body = "{\"code\":\"LLM_OUTPUT_TRUNCATED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "output truncated",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_OUTPUT_TRUNCATED", run.getErrorCode());
        });
        assertEquals(1, calls.get());
    }
    @Test
    void cancelRunTerminalPathRequestsCheckpointSeal() {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "cancel-idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "none", "running");
        chatRunRepository.save(run);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + run.getId() + "/cancel", HttpMethod.POST,
                new HttpEntity<>(Map.of("reason", "user_requested"), headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("cancel_accepted", response.getBody().get("status"));
        assertEquals("cancelled", chatRunRepository.findById(run.getId()).orElseThrow().getStatus());
        verify(runCheckpointService, timeout(5000)).requestCapture(run.getId().toString());
    }
    private String seedAgentParticipant(AgentPrincipal principal, String role, String respondPolicy, int order) {
        return seedAgentParticipant(principal, role, respondPolicy, order, false);
    }
    private String seedAgentParticipant(AgentPrincipal principal, String role, String respondPolicy,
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
    private void clearDefaultTo() {
        clearDefaultTo(sessionId);
    }
    private void clearDefaultTo(String targetSessionId) {
        sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(UUID.fromString(targetSessionId))
                .forEach(row -> {
                    row.setDeliveryDefaults(null);
                    sessionParticipantRepository.saveAndFlush(row);
                });
    }
    private String primaryParticipantId() {
        return sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst()
                .orElseThrow()
                .getId()
                .toString();
    }
    private AgentPrincipal primaryPrincipal() {
        return sessionPrincipal;
    }
    private AgentPrincipal seedMentionablePrincipal(String name) {
        AgentPrincipal template = primaryPrincipal();
        AgentPrincipal member = agentPrincipalService.createPrincipal(
                userId, name, null, template.getTemplateSnapshot());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(member.getId().toString(), workspaceId,
                template.getTemplateSnapshot().get("permissions").deepCopy()));
        return member;
    }
    private ResponseEntity<Map> postChat(String content) {
        return postChatWithTo(content, List.of(primaryParticipantId()));
    }
    private ResponseEntity<Map> postChatWithoutTo(String content) {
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
    @Test
    void chat_mentioningOnlyThePrimary_doesNotSuppress() {
        AgentPrincipal primary = primaryPrincipal();
        seedAgentParticipant(primary, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetC");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.enqueued("wake:mention:test", 1, 0));
        ResponseEntity<Map> response = postChat("@ChatControllerTestPrincipal 你来说");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNull(body.get("terminalOutcome"), "an answer addressed to the PRIMARY is not suppressed");
        String runId = (String) body.get("runId");
        assertNull(jdbcTemplate.queryForObject(
                        "SELECT terminal_outcome FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                        String.class, runId),
                "the Run must keep its normal, non-suppressed lifecycle");
    }
    private ResponseEntity<Map> postChatWithTo(String content, Object toParticipantIds) {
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
    @Test
    void chat_explicitEmptyTo_persistsMessageOnlyWithoutFanOutOrDispatch() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        ResponseEntity<Map> response = postChatWithTo("这条谁都不通知", List.of());
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNull(body.get("runId"), "an explicitly cleared TO creates no Run");
        assertNull(body.get("terminalOutcome"));
        assertEquals(0, sessionRunCount(), "nobody answers: an empty TO creates no Run");
        assertEquals(1, sessionMessageCount(), "the message itself is still persisted");
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
    }
    @Test
    void chat_twoTargets_carriesNotifiedBucketIn202Body() {
        String[] pair = seedMentionPair("NotifiedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1], "notify")),
                List.of(), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ResponseEntity<Map> response = postChatWithTo("两个目标，其中一个只发通知",
                List.of(pair[0], pair[1]));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> notified = (List<Map<String, String>>) body.get("notifiedTargets");
        assertNotNull(notified, "task-53: the 202 body must carry notifiedTargets[]");
        assertEquals(1, notified.size());
        assertEquals(pair[1], notified.get(0).get("participantId"));
        assertEquals("notify", notified.get(0).get("reason"));
        assertNull(body.get("failedTargets"),
                "a delivered notice must never be reported as a failure (task-53)");
        assertNull(body.get("deferredTargets"));
    }
    @Test
    void chat_twoTargets_carriesSuppressedBucketWithDetailIn202Body() {
        String[] pair = seedMentionPair("SuppressedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1],
                        "skipped_muted", "respond_policy_muted")), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        ResponseEntity<Map> response;
        try {
            response = postChatWithTo("两个目标，其中一个处于免打扰", List.of(pair[0], pair[1]));
        } finally {
            controllerLogger.detachAppender(appender);
        }
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> suppressed = (List<Map<String, String>>) body.get("suppressedTargets");
        assertNotNull(suppressed, "task-60: the 202 body must carry suppressedTargets[]");
        assertEquals(1, suppressed.size());
        assertEquals(pair[1], suppressed.get(0).get("participantId"));
        assertEquals("skipped_muted", suppressed.get(0).get("reason"),
                "reason keeps its task-53 meaning: the coarse outcome");
        assertEquals("respond_policy_muted", suppressed.get(0).get("detail"),
                "task-60: the detail token is the machine-readable cause");
        assertNull(body.get("failedTargets"),
                "a suppressed target must never be reported as a failure (task-60)");
        assertNull(body.get("deferredTargets"));
        assertNull(body.get("notifiedTargets"));
        List<String> messages = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertTrue(messages.stream().anyMatch(message -> message.contains("event=to_fanout_suppressed")),
                () -> "task-60: the suppression must be greppable: " + messages);
        assertTrue(messages.stream().noneMatch(
                        message -> message.contains("event=to_fanout_accounting_mismatch")),
                () -> "the conservation identity must include suppressedTargets: " + messages);
        assertTrue(appender.list.stream()
                        .noneMatch(event -> event.getLevel()
                                .isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)),
                () -> "task-60: a suppression is INFO, not an alarm: " + appender.list);
    }
    @Test
    void chat_deferredBucketOmitsAbsentDetailKey() {
        String[] pair = seedMentionPair("DeferredNoDetailE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(new WakeFanOutService.TargetedFailure(pair[1], "deferred")), List.of(),
                List.of(), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ResponseEntity<Map> response = postChatWithTo("两个目标，其中一个排队", List.of(pair[0], pair[1]));
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> deferred = (List<Map<String, String>>) body.get("deferredTargets");
        assertNotNull(deferred);
        assertEquals(1, deferred.size());
        assertFalse(deferred.get(0).containsKey("detail"),
                "an absent detail is omitted, not serialized as null");
    }
    private SessionParticipant seedHumanMember(String respondPolicy) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.randomUUID(), SessionParticipant.ROLE_MEMBER, 5,
                SessionParticipant.WAKE_MENTION, respondPolicy);
        return sessionParticipantRepository.saveAndFlush(row);
    }
    private java.util.List<String> wakeDispatchPayloads() {
        return jdbcTemplate.queryForList(
                        "SELECT payload::text FROM context_events WHERE event_type = 'wake_dispatch' "
                                + "AND CAST(session_id AS VARCHAR) = ?", String.class, sessionId)
                .stream().map(this::compactJson).toList();
    }
    private long wakeDispatchRows(String participantId, String outcome) {
        return wakeDispatchPayloads().stream()
                .filter(payload -> payload.contains("\"participantId\":\"" + participantId + "\"")
                        && payload.contains("\"outcome\":\"" + outcome + "\""))
                .count();
    }
    @SuppressWarnings("unchecked")
    private List<String> runIds(Map body) {
        return (List<String>) body.get("runIds");
    }
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> notifiedTargets(Map body) {
        return (List<Map<String, String>>) body.get("notifiedTargets");
    }
    private ResponseEntity<Map> postChatWithCc(String content, java.util.List<String> ccParticipantIds) {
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
    private ResponseEntity<Map> postChatWithCcOnly(String content,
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
    @Test
    void chat_toAHumanTargetNotifiesWithoutARun_evenWhenMuted() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        String[] pair = seedMentionPair("HumanToTargetE");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("给同事的重要通知",
                List.of(pair[1], human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                "task-65: HUMAN TO is no longer 400 INVALID_REQUEST");
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> notified = (List<Map<String, String>>) body.get("notifiedTargets");
        assertNotNull(notified, "task-65: a TO'd human lands in notifiedTargets[]");
        assertEquals(1, notified.size());
        assertEquals(human.getId().toString(), notified.get(0).get("participantId"));
        assertEquals("notify", notified.get(0).get("reason"));
        assertFalse(notified.get(0).containsKey("detail"),
                "the user-channel bean is wired here, so nothing was undeliverable");
        assertNull(body.get("failedTargets"), "a notified human is never a failure");
        assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                "the durable notify row is the delivery fact (not just a 202)");
        assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"),
                "user ruling: TO is the important @ — muted must not swallow it");
        @SuppressWarnings("unchecked")
        List<String> runIds = (List<String>) body.get("runIds");
        assertNotNull(runIds);
        assertEquals(1, runIds.size(), "the AGENT target gets exactly one run: " + runIds);
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                + "AND CAST(agent_principal_id AS VARCHAR) = ?", Integer.class,
                        sessionId, pair[2]),
                "the AGENT target owns a run; the HUMAN target must own none");
    }
    @Test
    void chat_ccAMutedHumanStillNotifies() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCc("抄送一条普通通知",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "cc of a human must be accepted: " + response.getBody());
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                    "user ruling: CC is an ordinary notification, not swallowed by muted");
            assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"));
        });
    }
    @Test
    void chat_ccWithoutToRidesAnAcceptedRun() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCcOnly("抄送但不明示 TO",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "CC without TO must be accepted: " + response.getBody());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNotNull(body.get("runId"), "CC needs a Run id to bind its notify round");
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                        "the durable notify row proves the CC audience was reached"));
    }
    @Test
    void chat_toHumanFirstAndAgentSecond_answersLikeAgentFirst() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_ALWAYS);
        String[] pair = seedMentionPair("HumanFirstToE");
        stubAgentSuccessReply();
        ResponseEntity<Map> agentFirst = postChatWithTo("先 agent 后真人",
                List.of(pair[1], human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, agentFirst.getStatusCode(),
                () -> "agent-first baseline: " + agentFirst.getBody());
        ResponseEntity<Map> humanFirst = postChatWithTo("先真人后 agent",
                List.of(human.getId().toString(), pair[1]));
        assertEquals(HttpStatus.ACCEPTED, humanFirst.getStatusCode(),
                () -> "task-87: human-first must not 403 — same set, order-independent answer: "
                        + humanFirst.getBody());
        assertEquals(1, runIds(humanFirst.getBody()).size(),
                "the AGENT target answers exactly once: " + humanFirst.getBody().get("runIds"));
        assertNull(humanFirst.getBody().get("failedTargets"), "a human target is never a failure");
        assertEquals(1, notifiedTargets(humanFirst.getBody()).size());
        assertEquals(human.getId().toString(),
                notifiedTargets(humanFirst.getBody()).get(0).get("participantId"));
        assertEquals("notify", notifiedTargets(humanFirst.getBody()).get(0).get("reason"));
        assertEquals(runIds(agentFirst.getBody()).size(), runIds(humanFirst.getBody()).size(),
                "ordering must not change how many targets answer");
        assertEquals(notifiedTargets(agentFirst.getBody()).size(),
                notifiedTargets(humanFirst.getBody()).size());
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(2, wakeDispatchRows(human.getId().toString(), "notify"),
                        "each request notifies the human exactly once"));
        assertEquals(2, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                + "AND CAST(agent_principal_id AS VARCHAR) = ?", Integer.class,
                        sessionId, pair[2]),
                "one answering run per request, both owned by the AGENT target");
    }
    @Test
    void chat_toHumansOnly_notifiesAndSuppressesTheRun() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("只发给真人的重要通知",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "human-only TO: " + response.getBody());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals(List.of(), runIds(body), "no AGENT target ⇒ nobody answers");
        assertEquals(1, notifiedTargets(body).size(), "the addressed human still hears about it");
        assertEquals(human.getId().toString(), notifiedTargets(body).get(0).get("participantId"));
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"));
        assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"));
        assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"),
                "TO outranks muted even when no agent answers");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND role = 'ASSISTANT'", Integer.class, sessionId),
                "the PRIMARY must not answer a TO set it was not part of");
    }
    @Test
    void chat_mistypedMentionFromAHuman_isProjectedOnItsOwnMessageAndAudited() {
        seedMentionPair("VisiblePeerG");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("这件事我交给 @GhostWriterZ 处理吧");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        String delivery = jdbcTemplate.queryForObject(
                "SELECT delivery::text FROM messages WHERE CAST(id AS VARCHAR) = ?", String.class,
                String.valueOf(body.get("messageId")));
        java.util.Objects.requireNonNull(delivery,
                "②：发送者自己那条消息必须带上投影；NULL 就是改之前那种「只有日志」的静默行为");
        delivery = compactJson(delivery);
        assertTrue(delivery.contains("\"unresolved\""),
                "打错的名字必须出现在发送者那条消息上，实际=" + delivery);
        assertTrue(delivery.contains("@GhostWriterZ"),
                "投影的是原文 token（不是 id、不是猜出来的名字），实际=" + delivery);
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            java.util.List<String> refused = wakeDispatchPayloads().stream()
                    .filter(payload -> payload.contains("\"outcome\":\"refused\"")
                            && payload.contains("\"reason\":\"mention_unresolved\"")
                            && payload.contains("\"triggerSource\":\"mention\""))
                    .toList();
            assertEquals(1, refused.size(),
                    "人路径的 miss 现在必须留下一条 durable 拒绝行（改之前只有日志，查不到任何行）");
            assertTrue(refused.get(0).contains("\"participantId\":\"\""),
                    "未解析 token 点名不了任何人：participantId 必须是空串，与 ① 同口径");
            assertFalse(refused.get(0).contains("GhostWriterZ"),
                    "原文 token 不许进事件流 —— 它会被喂回上下文（task-63 边界不放宽）");
        });
    }
    @Test
    void chat_resolvedMentionFromAHuman_projectsNothingAndRefusesNothing() {
        seedMentionPair("VisiblePeerH");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("请 @VisiblePeerH 来看一下这条");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        String delivery = jdbcTemplate.queryForObject(
                "SELECT delivery::text FROM messages WHERE CAST(id AS VARCHAR) = ?", String.class,
                String.valueOf(body.get("messageId")));
        assertFalse(delivery != null && delivery.contains("unresolved"),
                "点名成功 ⇒ 不造空标记，实际=" + delivery);
        await().atMost(java.time.Duration.ofSeconds(20))
                .until(() -> !wakeDispatchPayloads().isEmpty());
        assertTrue(wakeDispatchPayloads().stream().noneMatch(p -> p.contains("mention_unresolved")),
                "没有 miss ⇒ 不许留下 mention_unresolved 行");
    }
    private SessionParticipant seedSelfHumanMember(int orderIndex) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.fromString(userId),
                SessionParticipant.ROLE_MEMBER, orderIndex, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED);
        return sessionParticipantRepository.saveAndFlush(row);
    }
    private String selfDisplayName() {
        return userRepository.findById(UUID.fromString(userId)).orElseThrow().getUsername();
    }
    private int sessionRunCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
        return count == null ? 0 : count;
    }
    private int sessionMessageCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
        return count == null ? 0 : count;
    }
    @Test
    void chat_toTheCallersOwnParticipantIsRejectedWithAnExplicitCode() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("给未来的自己留一条",
                List.of(self.getId().toString()));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                () -> "self-delivery must be refused, not accepted: " + response.getBody());
        assertEquals("PARTICIPANT_SELF_TARGET",
                java.util.Objects.requireNonNull(response.getBody()).get("code"));
        assertEquals(0, sessionRunCount(), "the refusal happens before any run row exists");
        assertEquals(0, sessionMessageCount(), "and before the user message is persisted");
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "nobody was notified — least of all the caller");
    }
    @Test
    void chat_toSelfTogetherWithAnAgentTargetRefusesTheWholeRequest() {
        String[] pair = seedMentionPair("ToSelfPlusAgentI");
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("通知一个智能体，顺便通知自己",
                List.of(self.getId().toString(), pair[1]));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                () -> "a mixed self+agent set is refused whole: " + response.getBody());
        assertEquals("PARTICIPANT_SELF_TARGET",
                java.util.Objects.requireNonNull(response.getBody()).get("code"));
        assertEquals(0, sessionRunCount(), "no partial delivery: the agent target gets no run either");
        assertEquals(0, wakeDispatchRows(pair[1], "notify"));
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"));
    }
    @Test
    void chat_asTheAgentWhoseRowIsAlsoTheTarget_staysAccepted() {
        String[] pair = seedMentionPair("ToSelfAgentOwnerK");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("以 Primary 身份发给 Primary",
                List.of(pair[0]));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "as == TO[0] for an AGENT is the normal shape: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals(1, runIds(body).size());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId));
    }
    @Test
    void chat_mentioningOwnNameDoesNotNotifyTheCaller() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 10, true);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetSelfJ");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 20);
        SessionParticipant self = seedSelfHumanMember(0);
        stubAgentSuccessReply();
        ResponseEntity<Map> response =
                postChat("@" + selfDisplayName() + " @" + member.getName() + " 先记一下");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "a display name in the body is text, not an error: " + response.getBody());
        assertWakeRunAndReply(member.getId().toString());
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "no durable notify for the person who wrote the message");
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "skipped_muted"));
    }
    @Test
    void chat_ccOwnParticipantIsIgnoredInsteadOfNotifyingTheCaller() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCc("抄送给自己",
                List.of(self.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "cc stays lenient: " + response.getBody());
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "cc to yourself carries no information — it must not become a notify row");
    }
    @Test
    void chat_absentTo_persistsMessageWithoutCreatingARun() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        ResponseEntity<Map> response = postChatWithTo("普通消息谁答", null);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNotNull(body.get("messageId"));
        assertNull(body.get("runId"), "message-only carries no Run id");
        assertEquals(0, sessionRunCount(), "an absent TO field must not create a Run");
        assertEquals(1, sessionMessageCount(), "the ordinary message is still persisted");
    }
    @Test
    void chat_messageOnlyDoesNotConsultLlmReadiness() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setModelProvider(null);
        session.setModelName(null);
        session.setProviderConnectionId(null);
        session.setConnectionRevision(null);
        sessionRepository.saveAndFlush(session);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            ResponseEntity<Map> response = postChatWithTo("no model needed for message-only", null);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
            assertEquals("message_only", response.getBody().get("status"));
            assertNull(response.getBody().get("runId"));
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
    @Test
    void chat_messageOnlyDoesNotRequireAContextTemplateBinding() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setContextTemplateLayer(null);
        session.setContextTemplateId(null);
        session.setContextTemplateVersion(null);
        sessionRepository.saveAndFlush(session);
        ResponseEntity<Map> response = postChatWithTo("message-only without a context template", null);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("message_only", response.getBody().get("status"));
        assertNull(response.getBody().get("runId"));
        assertEquals(1, sessionMessageCount(), "the user message is still persisted");
    }
    @Test
    void chat_pureChatWithoutTo_persistsMessageOnly() {
        String pureSessionId = UUID.randomUUID().toString();
        Session pure = new Session(null, userId, "Pure Chat");
        pure.setId(UUID.fromString(pureSessionId));
        pure.setConfigSnapshot(objectMapper.createObjectNode());
        ChatBindingTestSupport.bind(pure, chatConnection(), apiRequestTemplates);
        sessionRepository.save(pure);
        bindPrimaryParticipant(pureSessionId, sessionPrincipal.getId().toString());
        clearDefaultTo(pureSessionId);
        String pureBranchId = branchPathService.ensureRootBranchId(pureSessionId);
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", pureSessionId);
        request.put("content", "纯 chat 无 TO 面");
        request.put("userId", userId);
        request.put("branchId", pureBranchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNotNull(body.get("messageId"));
        assertNull(body.get("runId"), "message-only carries no Run id");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                        Integer.class, pureSessionId),
                "pure-chat with no TO must not create a Run");
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ?",
                        Integer.class, pureSessionId),
                "the ordinary message is still persisted");
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
    }
    private void stubAgentSuccessReply() {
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
    private String[] seedMentionPair(String memberName) {
        String primaryParticipantId = seedAgentParticipant(primaryPrincipal(),
                SessionParticipant.ROLE_MEMBER, SessionParticipant.RESPOND_ALWAYS, 0, true);
        AgentPrincipal member = seedMentionablePrincipal(memberName);
        String memberParticipantId = seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        return new String[] {primaryParticipantId, memberParticipantId, member.getId().toString()};
    }
    private void assertWakeRunAndReply(String memberPrincipalId) {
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
    private void assertRunAndReply(String runId, String memberPrincipalId) {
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
    @Test
    void chat_withoutTo_mentioningAnother_treatsTheMentionAsTheTurnTarget() {
        String[] pair = seedMentionPair("MentionTargetG");
        clearDefaultTo();
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetG 你来答这个");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertNotNull(body.get("runId"), "the mentioned Agent owns the turn");
        assertRunAndReply((String) body.get("runId"), pair[2]);
        assertEquals(2, sessionMessageCount(), "user message + the mentioned Agent's reply");
    }
    @Test
    void chat_whenTheHandoffCannotBeEnqueued_fallsBackToAnsweringInsteadOfLosingTheMessage() {
        seedMentionPair("MentionTargetH");
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.skipped("no_recipients"));
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("@MentionTargetH 你来答这个");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNull(body.get("terminalOutcome"),
                "a hand-off that could not be enqueued must not suppress the answer");
    }
    @Test
    void mentionRosterFailureIsLoggedWithCorrelationAndDispatchStillAccepted() {
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        try {
            doThrow(new RuntimeException("roster-down"))
                    .when(sessionParticipantService)
                    .list(anyString(), anyString(), anyString());
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat",
                    HttpMethod.POST,
                    chatEntity(Map.of("sessionId", sessionId, "branchId", branchId,
                            "content", "@Ghost 看一下", "workspaceId", workspaceId,
                            "userId", userId), headers),
                    Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                    "roster 故障必须降级放行，不能 500");
            assertTrue(appender.list.stream().anyMatch(event -> {
                String message = event.getFormattedMessage();
                return message.contains("event=participant_roster_unavailable")
                        && message.contains("sessionId=" + sessionId)
                        && message.contains("requestId=")
                        && !message.contains("requestId=null");
            }), () -> "warn 缺失或不带关联 id: " + appender.list);
        } finally {
            controllerLogger.detachAppender(appender);
            reset(sessionParticipantService);
        }
    }
}
