package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Message;
import com.cc01cc.p.xihe.cp.entity.MessageRole;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.repository.FileRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import com.cc01cc.p.xihe.cp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.service.BranchPathService;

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
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.repository.ProviderConnectionRepository providerConnectionRepository;

    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService apiRequestTemplates;

    /** PLAN-0660 T5.6 / BL-273：roster 读面故障时 warn 必须可观测（本类唯一注入点）。 */
    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.service.SessionParticipantService sessionParticipantService;

    /** task-134 A1: 用来把「读健康快照」与「入队」之间的窗口撑开（见交错③的用例）。 */
    @MockitoSpyBean
    private ChatSubmissionService chatSubmissionService;

    private com.cc01cc.p.xihe.cp.entity.ProviderConnection chatConnection;

    private com.cc01cc.p.xihe.cp.entity.ProviderConnection chatConnection() {
        if (chatConnection == null) {
            chatConnection = ChatBindingTestSupport.ensureChatConnection(
                    providerConnectionRepository, "USER", userId, "chat-controller");
        }
        return chatConnection;
    }

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private FileRepository fileRepository;

    @Autowired
    private ChatRunRepository chatRunRepository;

    /** PLAN-0660 T5.11: the relay's durable side. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.repository.UserQuestionRepository userQuestionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.status.RequestQueue requestQueue;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository configJpaRepository;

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

    /** task-448 wave / D-1295: the governor slot count is the mechanism quantity for "no admission leak". */
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.ResourceGovernor resourceGovernor;

    @MockitoSpyBean
    private AnswererChain answererChain;

    @MockitoSpyBean
    private ApprovalAgentClient approvalAgentClient;

    /** PLAN-0338: terminal transitions must request a Run slice capture. */
    @MockitoSpyBean
    private com.cc01cc.p.xihe.cp.service.RunCheckpointService runCheckpointService;

    /** PLAN-0648 D1: the suppression branch must still fan out the mention wake. */
    @MockitoSpyBean
    private WakeFanOutService wakeFanOutService;

    @Autowired
    private com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository sessionParticipantRepository;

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
        // PLAN-eff/task-13 M1: 与 application-test.properties 的
        // `cp.attachments-base-path=...attachments-${surefire.forkNumber:0}` 保持同一表达式，
        // 否则 2-shard 时会去清一个不存在的目录（并漏清本 fork 的现场）。
        String basePath = System.getProperty("java.io.tmpdir") + "/xihe-test/attachments-"
                + System.getProperty("surefire.forkNumber", "0");
        Path root = Path.of(basePath);
        if (Files.exists(root)) {
            Files.walk(root).sorted((a, b) -> -a.compareTo(b)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // ignore cleanup errors
                }
            });
        }
        if (agentServer != null) {
            try {
                agentServer.removeContext("/internal/v1/agent/chat");
            } catch (IllegalArgumentException e) {
                // context may not exist; ignore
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
        var snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) apiRequestTemplates.admissionSnapshot(session);
        ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot.path("template")).put("bodySource", """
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

        // task-1365: a Session without an Agent principal is a legal conversation. With no TO/CC
        // selection the submission persists a message and does not create a Run.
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
        // PLAN-0439: a bound Session takes its provider/model from the binding,
        // so reuse detection keys on the always-hashed request fields.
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
        java.io.File tempFile = java.io.File.createTempFile("chat", ".txt");
        Files.write(tempFile.toPath(), "attachment content".getBytes());
        com.cc01cc.p.xihe.cp.entity.File file = new com.cc01cc.p.xihe.cp.entity.File(userId, "chat.txt", tempFile.getAbsolutePath());
        file.setWorkspaceId(workspaceId);
        file.setSessionId(sessionId);
        file.setMimeType("text/plain");
        file.setSizeBytes(tempFile.length());
        file = fileRepository.save(file);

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
                "attachments", List.of(file.getId())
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

        // Wait for async persistence
        List<Message> messages = pollMessages(5000);
        assertFalse(messages.isEmpty());
        Message userMsg = messages.stream().filter(m -> m.getRole() == MessageRole.USER).findFirst().orElseThrow();
        assertEquals("Message with attachment", userMsg.getContent());
        assertNotNull(userMsg.getAttachments());
        assertTrue(userMsg.getAttachments().contains(file.getId().toString()));

        com.cc01cc.p.xihe.cp.entity.File updated = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(userMsg.getId().toString(), updated.getMessageId());

        Message assistantMsg = messages.stream().filter(m -> m.getRole() == MessageRole.ASSISTANT).findFirst().orElse(null);
        assertNotNull(assistantMsg, "Assistant reply should be persisted");
        assertEquals("hello", assistantMsg.getContent());
        // task-118 (DSD-1502): the terminal commits the run status right after the assistant message,
        // so one immediate read raced on the PG lane (this body never executed on H2: setUp threw).
        // Await the same terminal state the class pins elsewhere, then keep every downstream assertion.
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
        // PLAN-0464 T1.1: ChatRun is the only root — the submit response carries
        // no operationId and the terminal writes exactly one history row.
        assertNull(response.getBody().get("operationId"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, run.getId().toString()), "the terminal must write exactly one chat_run_history row");
    }

    // ── PLAN-0645 M2 T2.1: run-level relayed events always carry the dispatch runId ─────────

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

    // ── PLAN-0645 V8 (D45-08): run attribution never crosses under concurrent runs ──────────

    /**
     * Two runs in one session with different responders, three relayed token events interleaved
     * across them: every SSE envelope must carry the participant of the run that produced it, and
     * the payload keeps the producing runId (PLAN-0645 M2 T2.1 stamping).
     *
     * <p>The agent stream is held open on purpose: `runParticipants` (the run → responder map) is
     * cleared when a run terminates, so a finished run would attribute {@code null} and the test
     * would prove nothing. Both runs stay non-terminal while the assertions run.</p>
     */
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
                // the teardown closes the socket or interrupts the handler; the run is over anyway
                Thread.currentThread().interrupt();
            }
        });

        try {
            ResponseEntity<Map> first = postChat("attribution A");
            ResponseEntity<Map> second = postChat("attribution B", pair[1]);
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

            // Interleave: A, B, A — attribution must follow the producing run, not the arrival order.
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

    /**
     * PLAN-0660 T5.11: the {@code session_question_asked} relay writes the durable row, pushes a user-channel
     * hint — and <b>never</b> puts the question (or its body) on the session stream. A second ask for
     * the same run is refused as {@code QUESTION_ALREADY_PENDING} without duplicating the row or
     * breaking the relay.
     */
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
                List.of(com.cc01cc.p.xihe.cp.entity.UserQuestion.STATE_PENDING));
        assertEquals(1, pending.size(), "the relay writes exactly one durable question");
        assertEquals(questionBody, pending.getFirst().getPrompt());
        assertEquals(userId, pending.getFirst().getAddresseeUserId().toString(),
                "the addressee is the run owner (v1)");
        org.mockito.Mockito.verify(sseEmitterManager, org.mockito.Mockito.never())
                .send(eq(sessionId), eq("session_question_asked"), any(), any());

        // The real 409 trigger: a second question for a run that still has one pending.
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId,
                "session_question_asked", "{\"question\":\"second question\"}", runUuid.toString(),
                "req-uq-2", userId, workspaceId, null);
        assertEquals(1, userQuestionRepository.findByRunIdAndStateIn(runUuid,
                        List.of(com.cc01cc.p.xihe.cp.entity.UserQuestion.STATE_PENDING)).size(),
                "QUESTION_ALREADY_PENDING is refused at the relay instead of duplicating the row");
    }

    // ── PLAN-0507: session monitor aggregate ──────────────────────────────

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

    // ── PLAN-0508 T2.2/T3.2: transport attempt relay persistence + read surface ──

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

        // Run terminal commit reconciles attempt3 (no summary) to partial; the
        // after-commit hook and the read poll tolerate async ordering. The
        // malformed progress event is dropped at parse time and never inserts.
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
        // The int provider HTTP status surfaces through the single error slot.
        assertEquals(429, ((Number) second.get("errorCode")).intValue());

        Map<String, Object> third = rows.get(2);
        assertEquals(attempt3, third.get("attemptId"));
        assertEquals("terminal", third.get("status"));
        assertEquals("partial", third.get("outcome"));
        // No summary → duration/chunks stay null (no cross-process clock math).
        assertNull(third.get("durationMs"));
        assertNull(third.get("chunkCount"));
        assertEquals("first_chunk", third.get("lastProgressStage"));
        assertEquals(140, ((Number) third.get("lastProgressElapsedMs")).intValue());

        // Provider/model/connection identity projects from the ChatRun snapshot.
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

        // task-118: a real user row for the foreign run. A random UUID satisfied H2 (create-drop has
        // no fk_chat_runs_user) and PostgreSQL refuses it with
        // "insert or update on table \"chat_runs\" violates foreign key constraint \"fk_chat_runs_user\"".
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
            // This test only proves "排进去"; clearing here is teardown, not the assertion. The
            // matching "排出来" evidence lives in chat_queuedRunIsRedeliveredAfterTheAgentRecovers,
            // which asserts the queue empties itself and never clears it (task-131).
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

    /**
     * task-134 T1（守卫对撞）: reconciliation may terminalize a parked run first; the recovery drain
     * then meets the same entry and must lose cleanly — one terminal history row, no second frame,
     * and the loser's suppression code is the guard's own ({@code CHAT_IN_PROGRESS}), never
     * {@code AGENT_UNAVAILABLE} (that would mean the drain still owns TTL expiry).
     *
     * <p>本条钉的是**压制日志信号**（{@code event=chat_run_terminal_emit_suppressed} +
     * {@code errorCode=CHAT_IN_PROGRESS}，值班实际读的运维面）——删了它，日志字段一改就没有用例会红；
     * 帧级不变式（败者不发 error/done 帧）见 {@code ChatRunTerminalCollisionTest}。</p>
     */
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

            // The reconciler's own entry point, with the request shape it builds (T2 covers its
            // decision; here we only need its effect on the row).
            chatRunTerminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                    runId, java.util.List.of("queued"), "ambiguous", "ambiguous", "QUEUE_EXPIRED",
                    "The queued chat request expired before the agent recovered", 0, 0,
                    ChatRunTerminalService.TerminalSource.RECONCILIATION, null, null));
            assertEquals("ambiguous", jdbcTemplate.queryForObject(
                    "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId));

            // The loser: the recovery edge drains the entry that belongs to the now-terminal run.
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
            // The loser's second terminal write is refused inside transitionRun, i.e. BEFORE
            // sseManager.send: the suppression line is the frame-level evidence that no second
            // frame left the process, and its code must be the guard's own.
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

    /**
     * task-134 交错③（A 路径）: a request that reads the cached health snapshot <b>before</b> the
     * agent recovers, and only reaches {@code enqueue} <b>after</b> the recovery drain already ran,
     * must still be delivered.
     *
     * <p>Sequence pinned here (all through product code, no direct {@code drain} call):</p>
     * <ol>
     *   <li>agent is down ⇒ the submit samples {@code transportOnlyFailure=true} (ChatController:816);</li>
     *   <li>the submit blocks inside {@code persistRunStatus("queued")} (spy latch) ⇒ window open;</li>
     *   <li>agent recovers ⇒ {@code HealthMonitor} fires {@code onServiceRecovered} ⇒ drain runs on an
     *       <b>empty</b> queue, returns immediately, logs nothing;</li>
     *   <li>the submit resumes, persists {@code queued}, and enqueues <b>after</b> the drain exited;</li>
     *   <li>agent stays up ⇒ no further down→up ⇒ without a source-side trigger nobody drains it.</li>
     * </ol>
     */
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

            // The agent recovers exactly now: the recovery drain sees an empty queue.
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

    /**
     * task-131 (source runtime-1 task-127 shape ①): a run parked for transport recovery must be
     * <b>delivered</b> when the agent comes back, not buried as CHAT_IN_PROGRESS.
     *
     * <p>Three things this pins that no other test does:</p>
     * <ol>
     *   <li>it goes through the real registration chain — the down→up transition on
     *       {@code HealthMonitor} fires {@code setOnServiceRecovered("agent")}, which is where
     *       {@code ChatController:246} wires the drain. Calling {@code requestQueue.drain(...)}
     *       directly would test a path that does not exist in production;</li>
     *   <li>it asserts <b>delivery</b>, not the absence of a red status: the queued run must reach
     *       the agent (ASSISTANT reply persisted) and finish {@code succeeded};</li>
     *   <li>it leaves the queue alone in {@code finally}: the older queued-run test clears it, which
     *       is exactly why "排进去" was verified for years while "排出来" never was.</li>
     * </ol>
     */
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

            // Recovery through the product's own hook: HealthMonitor sees down→up and calls the
            // consumer registered in ChatController:246, which drains the queue.
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();

            // (2)+(3) delivery and no phantom CHAT_IN_PROGRESS, asserted together and polled: the
            // ASSISTANT row appears while the run is still streaming, so the terminal state has to be
            // awaited instead of read once (a single read of "succeeded" is a flake, not a judge).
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

            // (4) the queue emptied itself — asserted here, never cleared in finally.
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
    void chat_toolEventsCreateLedgerItemAndAgentAttempt() throws IOException, InterruptedException {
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
        // PLAN-0464 T2.2: the relay only writes the MCP execution domain now —
        // one agent invocation keyed by the canonical toolCallId plus its
        // agent_tool attempt, both settled by the tool_result event.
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
        // task-118 (DSD-1502): the ambiguous terminal is committed asynchronously after the last
        // message lands, so a single read raced on the PG lane (this body was dead on H2: setUp threw).
        // Await the same terminal state; neither expected value changes, only the read stops racing.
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
    void chat_forwardsAttachmentsToAgent() throws IOException, InterruptedException {
        java.io.File tempFile = java.io.File.createTempFile("agent", ".png");
        Files.write(tempFile.toPath(), "img".getBytes());
        com.cc01cc.p.xihe.cp.entity.File file = new com.cc01cc.p.xihe.cp.entity.File(userId, "agent.png", tempFile.getAbsolutePath());
        file.setWorkspaceId(workspaceId);
        file.setSessionId(sessionId);
        file.setMimeType("image/png");
        file.setSizeBytes(tempFile.length());
        file = fileRepository.save(file);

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
                "attachments", List.of(file.getId())
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = chatEntity(request, headers);

        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);

        // Wait for request to be captured
        long deadline = System.currentTimeMillis() + 5000;
        while (capturedBody[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertNotNull(capturedBody[0], "Agent request body should be captured");
        Map<String, Object> agentRequest = objectMapper.readValue(capturedBody[0], Map.class);
        assertTrue(agentRequest.containsKey("attachments"));
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) agentRequest.get("attachments");
        assertEquals(1, attachments.size());
        assertEquals(file.getId().toString(), attachments.get(0).get("fileId"));
        assertEquals("/api/v1/files/" + file.getId(), attachments.get(0).get("url"));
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

        // task-118: a real second Session row. A random UUID satisfied H2 (create-drop has no
        // fk_files_session), while PostgreSQL refuses the orphan attachment with
        // "insert or update on table \"files\" violates foreign key constraint \"fk_files_session\"".
        com.cc01cc.p.xihe.cp.entity.Session otherSession =
                new com.cc01cc.p.xihe.cp.entity.Session(workspaceId, userId, "Other session");
        otherSession.setId(UUID.randomUUID());
        otherSession.setConfigSnapshot(objectMapper.createObjectNode());
        UUID otherSessionId = sessionRepository.saveAndFlush(otherSession).getId();
        com.cc01cc.p.xihe.cp.entity.File otherSessionFile =
                new com.cc01cc.p.xihe.cp.entity.File(userId, "other-session.txt", "unused-path");
        otherSessionFile.setWorkspaceId(workspaceId);
        otherSessionFile.setSessionId(otherSessionId.toString());
        otherSessionFile.setMimeType("text/plain");
        otherSessionFile.setSizeBytes(1);
        otherSessionFile = fileRepository.save(otherSessionFile);
        request.put("attachments", List.of(otherSessionFile.getId().toString()));

        ResponseEntity<Map> forbidden = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());
        assertEquals("FORBIDDEN", forbidden.getBody().get("code"));
    }

    // ── PLAN-0308 M1 T1.9：run 请求 per-call 超时（`toolTimeouts`） ─────────────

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

    /**
     * PLAN-0660 T5.16 (LD-16=A): a spawned Run tells the Agent it is a child. The root-Run half is
     * asserted on the real wire in {@link #chat_forwardsPerCallToolTimeoutsToAgentPayload()}; this
     * pins the put rule (absent/blank never produce the key, a durable parent id always does).
     */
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

        // T1.9: the blocked Agent waiter is notified exactly like a user rejection...
        verify(approvalAgentClient, timeout(5000)).respond(
                eq(requestId), eq(false), eq("reject"), eq("denied by review"));
        // ...and the relay keeps going: the probe event is processed after the approval
        // event on the same relay thread, so the park decision has already been made.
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

    /**
     * task-118: {@code jsonb::text} on PostgreSQL re-inserts a space after every ':' and ',' (H2's
     * PostgreSQL mode prints the compact form), so assertions written as
     * {@code contains("\"costSource\":\"price_table\"")} silently stop matching when the class
     * moves off H2. Re-serialising through Jackson yields the same compact text the assertions were
     * written against, without loosening any of them.
     */
    private String compactJson(String raw) {
        try {
            return objectMapper.writeValueAsString(objectMapper.readTree(raw));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("payload is not JSON: " + raw, e);
        }
    }

    /** Cost as a decimal from the persisted llm.usage payload (jsonb text may render it as 6.54E-5). */
    private java.math.BigDecimal usageCost(String payload) {
        try {
            return objectMapper.readTree(payload).path("usage").path("cost").decimalValue();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("usage payload is not JSON: " + payload, e);
        }
    }

    /** PLAN-0464 T1.4: reads the run-scoped llm.usage ContextEvent written at terminal. */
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

    /**
     * A dispatched submission carries {@code runId} in the 202 body. {@code message_only}
     * carries {@code runId: null}, so callers that need a run must explicitly target a
     * participant; this helper turns a contract drift into a clear assertion instead of
     * letting {@code UUID.fromString(null)} fail later with an unrelated NPE.
     */
    private String acceptedRunId(ResponseEntity<?> response) {
        assertTrue(response.getBody() instanceof Map<?, ?>,
                "a dispatched submission must carry a JSON object body, got: " + response.getBody());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertNotNull(body.get("runId"), "a dispatched submission must carry runId: " + body);
        return String.valueOf(body.get("runId"));
    }

    @Test
    void chat_withUsageEvent_persistsExtensionAndWritesTokenCount() throws IOException {
        // PLAN-294 M1 (decisions #13/#14): the relay must intercept the
        // agent's usage event, persist it as an llm.usage ContextEvent, and
        // write chat_runs.token_count from usage.totalTokens instead of the
        // SSE chunk counter.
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
                // task-1673: an omitted TO is an ordinary message (message_only, no run).
                // This probe is about the agent usage relay, so target the PRIMARY explicitly.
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
            // Real totalTokens (150), not the SSE chunk count (1 token event).
            assertEquals(150, run.getTokenCount());

            // PLAN-0464 T1.4: the terminal writes llm.usage from the relay's
            // in-memory usageData — one run-scoped ContextEvent, no extension row.
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("source"), "usage event payload must carry source tag");
            assertTrue(payload.contains("totalTokens"), "usage event payload must carry the token counts");
        });
    }

    @Test
    void chat_withUsageEvent_mapsCostFromPricingAndRelaysToUi() throws IOException {
        // PLAN-0343 T1.2 (decisions #7/#9/#11): the relay must map cost at the
        // run-terminal snapshot (persistUsageExtension), store the enriched
        // payload verbatim, and relay the mapped usage event to the UI SSE.
        com.cc01cc.p.xihe.cp.entity.ConfigEntity pricing = new com.cc01cc.p.xihe.cp.entity.ConfigEntity();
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
            // task-118 (DSD-1502): the cost assertion used to read contains("\"cost\":0.0"), which this
            // class never exercised on the H2 lane. The real product computes 120 tok x 0.27/MTok +
            // 30 tok x 1.10/MTok = 0.0000654 and jsonb renders it as 6.54E-5, so compare numerically
            // instead of matching text: this pins the same value the price table implies, no loosening.
            assertEquals(0, new java.math.BigDecimal("0.0000654").compareTo(usageCost(payload)),
                    "mapped payload must carry the computed cost: " + payload);
            assertTrue(payload.contains("deepseek/deepseek-v4-flash"),
                    "mapped payload must carry the model key");
        });
    }

    @Test
    void chat_withUnmappedModel_writesNullCostAndUnmappedSource() throws IOException {
        // PLAN-0343 V2 (I2): no pricing entry → cost stays null (never 0),
        // costSource=unmapped; the row is still persisted (never dropped).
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

    // ── PLAN-0338：终态路径的 Run 切片捕获触发 ────────────────────────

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
                    HttpMethod.POST, new HttpEntity<>(Map.of("approved", true), headers), Map.class);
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
        // PLAN-0464 T2.2: the relayed tool fact is the execution-domain invocation.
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

        // PLAN-0416 V12/V6: these codes are raised by the Agent BEFORE any provider
        // dispatch. The run terminal and the SSE error event are driven by one
        // upstreamCode value, so asserting the persisted code also pins the wire
        // the UI reads; they must not collapse to the generic AGENT_UNAVAILABLE.
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("RAG_QUERY_FAILED", run.getErrorCode());
        });
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("error"), any(), eq(primaryParticipantId()));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("done"), any(), eq(primaryParticipantId()));
    }

    // PLAN-0591 M3: the capability gate code must survive the CP safeErrorCode
    // allowlist on the non-SSE (HTTP>=400) relay path instead of collapsing to
    // AGENT_UNAVAILABLE.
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

    // task-111: the dedicated tool-arguments-truncation code must also survive
    // the CP safeErrorCode allowlist on the HTTP>=400 relay path.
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

    // task-30 / D-1890③: the informational truncation code must survive the CP
    // safeErrorCode allowlist on the HTTP>=400 relay path (otherwise the run terminal reads
    // AGENT_UNAVAILABLE), and it must NOT enter the compaction retry arm, which is keyed on
    // CONTEXT_OVERFLOW only (ChatController:2014/2037). A retried run would POST
    // /internal/v1/agent/chat a second time, so the dispatch counter is the proof.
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
        // Exactly one agent dispatch: a CONTEXT_OVERFLOW-style compaction retry would be 2.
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
    // ── PLAN-0648 D1: mention semantics on the submission path (branch level) ─────────────

    private String seedAgentParticipant(AgentPrincipal principal, String role, String respondPolicy, int order) {
        if (SessionParticipant.ROLE_PRIMARY.equals(role)) {
            // The default fixture already carries a PRIMARY; participant-layout tests replace it.
            sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                    .stream()
                    .filter(SessionParticipant::isPrimary)
                    .forEach(sessionParticipantRepository::delete);
        }
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_AGENT, principal.getId(), role, order,
                SessionParticipant.WAKE_ALL_MESSAGES, respondPolicy);
        sessionParticipantRepository.saveAndFlush(row);
        return row.getId().toString();
    }

    /** The SSE attribution row for the default PRIMARY: PLAN-0689 A7 resolves it from the participant. */
    private String primaryParticipantId() {
        return sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .stream()
                .filter(SessionParticipant::isPrimary)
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
        // task-1673: an omitted TO is message_only. Tests using this helper need a Run,
        // so the shared helper explicitly targets the session PRIMARY participant.
        return postChatWithTo(content, List.of(primaryParticipantId()));
    }

    private ResponseEntity<Map> postChat(String content, String asParticipantId) {
        if (asParticipantId == null) {
            return postChat(content);
        }
        // "as X" answers as X; TO X keeps the as == TO[0] contract and avoids the
        // explicit speaker/target contradiction.
        return postChatWithToAs(content, List.of(asParticipantId), asParticipantId);
    }

    /** For contract tests that genuinely exercise the omitted-TO (message_only) wire shape. */
    private ResponseEntity<Map> postChatWithoutTo(String content, String asParticipantId) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        if (asParticipantId != null) {
            request.put("asParticipantId", asParticipantId);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    @Test
    void chat_mentioningAnotherParticipant_suppressesPrimaryAndCarriesTheOutcomeEverywhere() {
        String[] pair = seedMentionPair("MentionTargetB");
        // The fan-out itself is covered by WakeFanOutServiceTest; here we assert the branch calls it.
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.enqueued("wake:mention:test", 1, 0));

        // A mention only suppresses the PRIMARY on the TO-absent path. An explicit TO outranks it.
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetB 你来答这个", pair[0]);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("succeeded", body.get("status"),
                "the PRIMARY Run is terminalized as the mention-wake anchor");
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"));

        String runId = (String) body.get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("succeeded", run.getStatus());
            assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, run.getTerminalOutcome());
        });

        Mockito.verify(wakeFanOutService).fanOut(Mockito.eq(UUID.fromString(sessionId)),
                Mockito.eq(workspaceId), Mockito.eq(userId), Mockito.eq(runId),
                Mockito.contains("@MentionTargetB"), Mockito.any(), Mockito.any());
    }

    @Test
    void chat_mentioningOnlyThePrimary_doesNotSuppress() {
        AgentPrincipal primary = primaryPrincipal();
        seedAgentParticipant(primary, SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 0);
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
    // ── PLAN-0648 decision v15: the UI default as=PRIMARY must not disable @ ─────

    @Test
    void chat_withAsPrimaryAndMentionOfAnother_stillSuppressesThePrimary() {
        String primaryParticipantId = seedAgentParticipant(primaryPrincipal(),
                SessionParticipant.ROLE_PRIMARY, SessionParticipant.RESPOND_ALWAYS, 0);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetD");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.enqueued("wake:mention:test", 1, 0));

        // The UI posts every ordinary message with asParticipantId = PRIMARY; that is the default
        // shape, not an explicit re-targeting, so an @ of the member must still win.
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetD 你来答这个",
                primaryParticipantId);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"),
                "as=PRIMARY is the default form and must not disable the mention suppression");
    }

    @Test
    void chat_withAsAnotherParticipant_isAnExplicitAnswerAndIsNotSuppressed() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 0);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetE");
        String memberParticipantId = seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.enqueued("wake:mention:test", 1, 0));

        // Answering *as* that member is an explicit targeting: the mention must not suppress it.
        ResponseEntity<Map> response = postChat("@MentionTargetE 你来答这个",
                memberParticipantId);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNull(body.get("terminalOutcome"),
                "as=<member> is an explicit answer and keeps the normal lifecycle");
    }

    // ── task-443 (F-12 / D-1273): absent TO field vs explicit empty array are distinct contracts ──

    /** postChat variant that carries the raw toParticipantIds wire value (null ⇒ field omitted). */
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
    void chat_explicitEmptyTo_suppressesPrimaryWithoutFanOutOrDispatch() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 0);

        // An explicit empty array means the caller cleared every TO chip: notify nobody.
        ResponseEntity<Map> response = postChatWithTo("这条谁都不通知", List.of());

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("succeeded", body.get("status"));
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"),
                "explicit empty TO must terminalize with the suppressed-no-responder outcome");
        assertEquals("primary_suppressed", body.get("reason"));
        String runId = (String) body.get("runId");
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, jdbcTemplate.queryForObject(
                        "SELECT terminal_outcome FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                        String.class, runId),
                "the durable Run row must carry the same outcome");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                        Integer.class, runId),
                "nobody answers: the PRIMARY must not produce an assistant Message");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_run_transport_attempts WHERE CAST(run_id AS VARCHAR) = ?",
                        Integer.class, runId),
                "a suppressed submission never reaches the transport");
        // D-1295 (mechanism quantity, not the run terminal state): the suppression branch must release
        // the governor admission slots — a leaked slot would starve later submissions even though the
        // Run row already reads "succeeded".
        assertEquals(0, resourceGovernor.inflightForRun(runId),
                "suppression must release the governor admission slots (no slot leak)");
        // Unlike mention suppression, nobody is named ⇒ no fan-out at all.
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
    }

    // ── task-53: the 202 body carries the notified bucket (D-1438 precondition) ─────────────

    /**
     * task-53 judgement 2, assembly half: a notified target must appear under
     * {@code notifiedTargets[]} in the 202 body and never under {@code failedTargets[]}. Human TO is
     * still refused by {@code authorizeToTargets} (task-48 opens that guard), so the {@code notify}
     * outcome is injected at the fan-out boundary; what this test pins is the controller's copy,
     * which is exactly where this bug class lives — a bucket the service computes but the response
     * forgets to carry.
     */
    @Test
    void chat_twoTargets_carriesNotifiedBucketIn202Body() {
        String[] pair = seedMentionPair("NotifiedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1], "notify")),
                List.of(), 1);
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

    // ── task-60: the 202 body carries the suppressed bucket, with its detail token ──────────

    /**
     * task-60: a suppressed target must appear under {@code suppressedTargets[]} with its
     * {@code detail} token, and never under {@code failedTargets[]}. The token is what makes the
     * classes distinguishable on the wire — {@code reason} alone still says only
     * {@code skipped_muted}/{@code judged_no}/{@code refused}, which is exactly the granularity that
     * was not enough.
     *
     * <p>The controller log is captured as well, because the conservation identity lives in exactly
     * one place ({@code to_fanout_accounting_mismatch}) and the whole card is about levels: a
     * suppression must emit INFO and <b>no</b> WARN/ERROR. Dropping {@code suppressedTargets} from
     * that sum is a mutation this test catches (the mismatch line would appear at ERROR).</p>
     */
    @Test
    void chat_twoTargets_carriesSuppressedBucketWithDetailIn202Body() {
        String[] pair = seedMentionPair("SuppressedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1],
                        "skipped_muted", "respond_policy_muted")), 1);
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

    /** task-60: entries without a cause (deferred/notified) omit the key instead of sending null. */
    @Test
    void chat_deferredBucketOmitsAbsentDetailKey() {
        String[] pair = seedMentionPair("DeferredNoDetailE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(new WakeFanOutService.TargetedFailure(pair[1], "deferred")), List.of(),
                List.of(), 1);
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

    // ── task-65: TO a HUMAN is delivery, not speak-as (D-1438 兑现②) ────────────────────────

    /** A HUMAN roster row — TO/CC targets may be humans since task-65. */
    private SessionParticipant seedHumanMember(String respondPolicy) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.randomUUID(), SessionParticipant.ROLE_MEMBER, 5,
                SessionParticipant.WAKE_MENTION, respondPolicy);
        return sessionParticipantRepository.saveAndFlush(row);
    }

    /** Number of durable {@code wake_dispatch} rows for one participant with one outcome. */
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
        // task-1673: CC rides an accepted Run; an omitted TO would make this message_only.
        request.put("toParticipantIds", List.of(primaryParticipantId()));
        request.put("cc", ccParticipantIds); // wire field name is `cc` (ChatController:529)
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
        // The AGENT target still answers with its own run; TO runs are user-triggered (origin
        // 'user_submission'), so origin=scheduled would be the wrong assertion here.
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

    /**
     * task-87 judgement 1: the SAME target set must produce the SAME answer in both orders. Before
     * this change the Run owner was derived from toParticipantIds[0] unconditionally, so a HUMAN
     * first target walked the speak-as gate and answered 403 PARTICIPANT_CAP_DENIED while the very
     * same set answered 202 with the agent listed first — one set, two answers.
     */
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

        // The answering run belongs to the AGENT in both orders; the human is only notified.
        assertEquals(1, runIds(humanFirst.getBody()).size(),
                "the AGENT target answers exactly once: " + humanFirst.getBody().get("runIds"));
        assertNull(humanFirst.getBody().get("failedTargets"), "a human target is never a failure");
        assertEquals(1, notifiedTargets(humanFirst.getBody()).size());
        assertEquals(human.getId().toString(),
                notifiedTargets(humanFirst.getBody()).get(0).get("participantId"));
        assertEquals("notify", notifiedTargets(humanFirst.getBody()).get(0).get("reason"));
        // Same shape as the agent-first request: one run, one notified target.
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

    /**
     * task-87: a TO set with no AGENT target has no responder at all — the named humans are notified
     * and the Run is terminalized explicitly instead of silently answered by the PRIMARY.
     */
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

    /**
     * task-87: an explicit as may not contradict the explicit TO selection (PLAN-0665 Q1). Pinned
     * here on purpose: task-87 moved this validation while refactoring the Run-owner derivation and
     * the guard was dropped for a moment — 224 tests stayed green, so the coverage did not exist.
     */
    @Test
    void chat_asContradictingTheFirstToTargetIsRejected() {
        String[] pair = seedMentionPair("ToConflictAsE");
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_ALWAYS);
        stubAgentSuccessReply();

        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", "as 与 TO 首目标不一致");
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        request.put("toParticipantIds", List.of(pair[1]));
        request.put("asParticipantId", human.getId().toString());
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_REQUEST",
                java.util.Objects.requireNonNull(response.getBody()).get("code"));
    }

    // ── task-66②: 人在 composer 里打错名字 ⇒ 既有 durable 行，又有可见投影 ────────────────────

    /**
     * task-66② (D-1884-B) 的反例锚点，**人路径自备**，不搭 ①（agent 路径）的绿。
     *
     * <p>改之前：人写「这件事我交给 @GhostWriterZ 处理吧」，而花名册里没有这个名字 ⇒ 平台只留一行
     * 日志（{@code WakeFanOutService.runSerial} 的 {@code wake_mention_unresolved}），消息照发、
     * 界面什么都不说 ⇒ 发送者看着自己写下了一次不存在的送达。</p>
     *
     * <p>现在两侧必须同时成立：</p>
     * <ul>
     *   <li><b>可见面</b>：刚发出去的那条 <b>user 消息自己</b>的 {@code delivery} 里出现
     *       {@code unresolved} 含原文 token —— 与 ① 同一个格子、同一份投影代码（同一个方法）。</li>
     *   <li><b>durable 面</b>：{@code context_events} 里出现
     *       {@code wake_dispatch{outcome=refused, reason=mention_unresolved, triggerSource=mention}}，
     *       {@code participantId} 为空串（未解析的 token 点名不了任何人），且 payload <b>不含</b>原文
     *       token —— 事件流会被喂回上下文，task-63 划的边界在这里同样成立。</li>
     * </ul>
     */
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

    /**
     * 反向（同一个改动面，另一个方向）：点名一个**真实存在**的成员 ⇒ 两边都不许出现 unresolved，
     * 尤其不许留一个空数组占位（「没有 miss」和「miss 集合为空」是两件事，后者是新造的空标记）。
     */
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

        // 等这一轮 fan-out 真的跑过（有行落地）再判「没有拒绝行」，否则这条断言只是在和时间赛跑。
        await().atMost(java.time.Duration.ofSeconds(20))
                .until(() -> !wakeDispatchPayloads().isEmpty());
        assertTrue(wakeDispatchPayloads().stream().noneMatch(p -> p.contains("mention_unresolved")),
                "没有 miss ⇒ 不许留下 mention_unresolved 行");
    }

    // ── task-104: delivering to YOURSELF is refused at the delivery gate (cp-1 task-100 ①) ─────

    /**
     * A HUMAN roster row that IS the authenticated caller.
     *
     * <p>task-103 §A measured that {@code GET /sessions/{id}/participants} returns every row of the
     * session with no caller filter, so such a row really does reach the UI TO candidates. It only
     * exists when someone explicitly added the caller (or a workspace-less default roster listed
     * them) — the reachability is conditional, the hole is not: a direct API client needs no UI at
     * all. Hence the guard on the delivery gate, not on the composer.</p>
     */
    private SessionParticipant seedSelfHumanMember(int orderIndex) {
        SessionParticipant row = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.fromString(userId),
                SessionParticipant.ROLE_MEMBER, orderIndex, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED);
        return sessionParticipantRepository.saveAndFlush(row);
    }

    /** The roster shows a HUMAN participant by {@code users.username} (SessionParticipantService:937). */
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

    private ResponseEntity<Map> postChatWithToAs(String content, List<String> toParticipantIds,
                                                 String asParticipantId) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("branchId", branchId);
        request.put("toParticipantIds", toParticipantIds);
        request.put("asParticipantId", asParticipantId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
    }

    /**
     * task-104 judgement ①: naming your own participant row as a TO target is refused with its own
     * code — not silently dropped (a dropped target would turn the caller's explicit intent into a
     * request that answers something else) and not accepted (the notification would tell the author
     * about the message the author just wrote, and a self-only set can only ever reach the
     * human-only suppression: 202 + suppressed_no_responder, i.e. "accepted, nobody will answer").
     */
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

    /**
     * task-104 judgement ②: a self target mixed with a real one refuses the WHOLE request. Partial
     * delivery (notify the agent, drop the self silently) is exactly the "silent drop" the card
     * forbids — the same rule §5b already states for failed pre-checks.
     */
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

    /**
     * task-104 judgement ③ (the over-blocking half): an AGENT target that equals the speaker is the
     * NORMAL fan-out shape — task-87 derives {@code as} from the first AGENT target and every TO run
     * belongs to a target. A blanket "as must not be a target" rule would refuse this request, so the
     * guard is stated over the CALLER's identity only. Pinned, because a future "as ∈ TO is
     * suspicious" cleanup would break fan-out silently (the same way task-87's dropped guard did).
     */
    @Test
    void chat_asTheAgentWhoseRowIsAlsoTheTarget_staysAccepted() {
        String[] pair = seedMentionPair("ToSelfAgentOwnerK");
        stubAgentSuccessReply();

        ResponseEntity<Map> response = postChatWithToAs("以 Primary 身份发给 Primary",
                List.of(pair[0]), pair[0]);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "as == TO[0] for an AGENT is the normal shape: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals(1, runIds(body).size());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId));
    }

    /**
     * task-104, @-self half: the caller's own row is dropped from the mention roster (task-103 §A
     * made "@ yourself" conditionally reachable), so mentioning your own name never creates a
     * self-notification — and never suppresses the answer either, because a message that merely
     * contains its author's name is not an addressing act.
     */
    @Test
    void chat_mentioningOwnNameDoesNotNotifyTheCaller() {
        // Order matters: the caller's own row sits FIRST in roster order, so a round that still
        // contained it would have written its notify row before the mentioned agent's run could even
        // start. That makes "0 notify rows for self" a deterministic assertion instead of a race
        // against the wake pool (D-1455: an assertion that can pass for the wrong reason is not one).
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 10);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetSelfJ");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 20);
        SessionParticipant self = seedSelfHumanMember(0);
        stubAgentSuccessReply();

        ResponseEntity<Map> response =
                postChat("@" + selfDisplayName() + " @" + member.getName() + " 先记一下");

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "a display name in the body is text, not an error: " + response.getBody());
        // Settle probe: the mention hand-off really happened (this is not a "nothing was enqueued"
        // green). Once this agent owns its wake run, the earlier recipient (self, order 0) — had it
        // been a recipient at all — would already have its durable row.
        assertWakeRunAndReply(member.getId().toString());
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "no durable notify for the person who wrote the message");
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "skipped_muted"));
    }

    /** task-104, cc half: cc to yourself resolves against the same self-filtered roster ⇒ ignored. */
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

    // ── task-110: as = my own participant + TO absent is a dead letter, refused at admission ───────

    /**
     * task-110 judgement ①: naming your own participant as the speaker while giving TO no target used
     * to be ACCEPTED and then die asynchronously: responder = HUMAN ⇒ {@code agent_principal_id = NULL}
     * ⇒ {@code resolveSystemInstructionsForRun(null)} ⇒ {@code AgentPrincipalService.parseUuid(null)}
     * throws {@code INVALID_AGENT_PRINCIPAL} ⇒ the Agent never received an HTTP request, while the user
     * message stayed persisted and the error code pointed at principal configuration. Asserting the
     * message count is what separates "refused before persistence" from "accepted, then failed".
     */
    @Test
    void chat_asOwnParticipantWithoutTo_isRefusedBeforeAnyRun() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();

        ResponseEntity<Map> response = postChatWithoutTo("我自己说一句，但没指定谁来答",
                self.getId().toString());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                () -> "as=self + no TO must be refused at admission: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals("AS_SELF_WITHOUT_TARGET", body.get("code"));
        // The old failure mode still surfaced a code — the point is that it named the WRONG thing.
        assertNotEquals("INVALID_AGENT_PRINCIPAL", body.get("code"),
                "the new refusal must never borrow the principal-configuration code");
        assertEquals(0, sessionMessageCount(), "the refusal precedes persistence");
        assertEquals(0, sessionRunCount(), "and no run row exists to die later");
    }

    /**
     * task-110 judgement ② (do-not-break): an EXPLICIT {@code toParticipantIds: []} keeps its D-1273
     * meaning even when `as` names the caller — "I deliberately asked for no answer" is a designed
     * terminal state, and it never reaches dispatch, so there is no dead letter to fix here.
     */
    @Test
    void chat_asOwnParticipantWithExplicitEmptyTo_staysSuppressedNoResponder() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();

        ResponseEntity<Map> response = postChatWithToAs("我说话，也不要回答", List.of(),
                self.getId().toString());

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "explicit TO=[] keeps its own meaning: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals("succeeded", body.get("status"));
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"),
                "D-1273: an explicit empty selection is a designed suppression, not the new 400");
        // The suppressed path still persists ONE user_submission run — it is terminalized, never
        // dispatched — so the proof that nothing can die later is the durable outcome + the
        // NULL responder stamp, not a zero run count.
        String runId = (String) body.get("runId");
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, jdbcTemplate.queryForObject(
                        "SELECT terminal_outcome FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                        String.class, runId),
                "the durable row carries the same outcome token");
        assertNull(jdbcTemplate.queryForObject(
                        "SELECT CAST(agent_principal_id AS VARCHAR) FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                        String.class, runId),
                "the suppressed run has no responder stamp (nothing was dispatched, so nothing dies)");
        assertEquals(0, wakeDispatchPayloads().size(), "no hand-off was attempted at all");
    }

    /**
     * task-110 judgement ③ (do-not-break): `as` naming an AGENT participant with no TO is the ordinary
     * speak-as path — the agent answers its own run. The guard is kind-agnostic over principalId, and
     * an agent principal id never equals a user id, so this must stay untouched.
     */
    @Test
    void chat_asAgentWithoutTo_stillDispatchesToThatAgent() {
        String primaryId = primaryParticipantId();
        stubAgentSuccessReply();

        ResponseEntity<Map> response = postChatWithoutTo("以 Primary 身份发言", primaryId);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "as=AGENT + no TO is the normal path: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals(1, sessionRunCount());
        String runId = (String) body.get("runId");
        assertNotNull(runId);
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT CAST(agent_principal_id AS VARCHAR) FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                String.class, runId),
                "the run belongs to the agent it dispatched to (not a NULL-responder dead letter)");
    }

    /**
     * task-110 judgement ④ (precedence): with a NON-empty TO the same speaker is already refused by
     * task-104 as PARTICIPANT_SELF_TARGET (:577-581 forces as == TO[0]). The new guard must not take
     * that cell over — two refusals for two different mistakes, each naming its own cause.
     */
    @Test
    void chat_asOwnParticipantWithTo_keepsTheSelfTargetCode() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();

        ResponseEntity<Map> response = postChatWithToAs("发给我自己",
                List.of(self.getId().toString()), self.getId().toString());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("PARTICIPANT_SELF_TARGET",
                java.util.Objects.requireNonNull(response.getBody()).get("code"),
                "the TO-facing refusal keeps its own code; the new one is only for TO-absent");
    }

    @Test
    void chat_absentTo_persistsMessageWithoutCreatingARun() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 0);

        // task-1673: an omitted TO field is an ordinary conversation message, not an implicit
        // request for the PRIMARY/ALWAYS agent to answer.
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
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_PRIMARY,
                SessionParticipant.RESPOND_ALWAYS, 0);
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
    void chat_pureChatWithoutTo_persistsMessageOnly() {
        // task-1673 also applies to a workspace-less Session: no TO/CC means no Run.
        String pureSessionId = UUID.randomUUID().toString();
        Session pure = new Session(null, userId, "Pure Chat");
        pure.setId(UUID.fromString(pureSessionId));
        pure.setConfigSnapshot(objectMapper.createObjectNode());
        ChatBindingTestSupport.bind(pure, chatConnection(), apiRequestTemplates);
        sessionRepository.save(pure);
        bindPrimaryParticipant(pureSessionId, sessionPrincipal.getId().toString());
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
    // ── PLAN-0648 task-33: suppressing the PRIMARY must hand the turn over, not swallow it ──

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

    /** {primaryParticipantId, memberParticipantId, memberPrincipalId} */
    private String[] seedMentionPair(String memberName) {
        String primaryParticipantId = seedAgentParticipant(primaryPrincipal(),
                SessionParticipant.ROLE_PRIMARY, SessionParticipant.RESPOND_ALWAYS, 0);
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

    @Test
    void chat_withAsPrimaryAndMentionOfAnother_handsTheTurnOverToTheMentionedParticipant() {
        String[] pair = seedMentionPair("MentionTargetF");
        stubAgentSuccessReply();

        // The UI sends the PRIMARY *participant* id: that is the default form (decision v15).
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetF 你来答这个", pair[0]);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"),
                "the PRIMARY Run is the mention-wake anchor and carries the suppression outcome");
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            Integer wakeRuns = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE origin = 'scheduled' "
                            + "AND CAST(session_id AS VARCHAR) = ? "
                            + "AND CAST(agent_principal_id AS VARCHAR) = ?",
                    Integer.class, sessionId, pair[2]);
            assertEquals(1, wakeRuns, "the mentioned member still gets its hand-off");
        });
    }

    @Test
    void chat_withoutAs_mentioningAnother_persistsMessageOnlyAndDoesNotHandOff() {
        String[] pair = seedMentionPair("MentionTargetG");
        stubAgentSuccessReply();

        // task-1673: absent TO + absent `as` is an ordinary conversation message. It must not
        // create a Run and must not reinterpret the @ mention as a hand-off.
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetG 你来答这个", null);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals("message_only", body.get("status"));
        assertNull(body.get("runId"), "message-only carries no Run id");
        assertEquals(0, sessionRunCount());
        assertEquals(1, sessionMessageCount());
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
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
    // ── PLAN-0648 task-34: every enqueued hand-off must drain (no "enqueued then nothing") ──

    @Test
    void chat_twoBackToBackMentions_bothHandoffsDrainAndTheMentionedAgentAnswersTwice() {
        String[] pair = seedMentionPair("MentionTargetI");
        String memberPrincipalId = pair[2];
        stubAgentSuccessReply();

        ResponseEntity<Map> first = postChatWithoutTo("@MentionTargetI 第一条", pair[0]);
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        ResponseEntity<Map> second = postChatWithoutTo("@MentionTargetI 第二条", pair[0]);
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode(), String.valueOf(second.getBody()));

        // Both submissions are suppressed (the hand-off owns the turn) and both hand-offs must end in
        // a wake run that actually answers: "enqueued then nothing" is the defect this guards.
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, first.getBody().get("terminalOutcome"));
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, second.getBody().get("terminalOutcome"));

        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(30))
                .untilAsserted(() -> {
                    Integer wakeRuns = jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM chat_runs WHERE origin = 'scheduled' "
                                    + "AND CAST(session_id AS VARCHAR) = ? "
                                    + "AND CAST(agent_principal_id AS VARCHAR) = ?",
                            Integer.class, sessionId, memberPrincipalId);
                    assertEquals(2, wakeRuns, "both rounds must own a scheduled wake run");
                    Integer replies = jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM messages WHERE role = 'ASSISTANT' "
                                    + "AND CAST(run_id AS VARCHAR) IN (SELECT CAST(id AS VARCHAR) FROM chat_runs "
                                    + "WHERE origin = 'scheduled' AND CAST(session_id AS VARCHAR) = ? "
                                    + "AND CAST(agent_principal_id AS VARCHAR) = ?)",
                            Integer.class, sessionId, memberPrincipalId);
                    assertEquals(2, replies, "the mentioned agent must answer both rounds");
                });
    }

    /**
     * PLAN-0660 T5.6 / BL-273：roster 读面故障必须**可观测**（greppable warn 带 sessionId/requestId）
     * 且**不拖垮主流程**（降级为空 @ 名单，请求仍 202，不 500）。
     *
     * <p>用 {@code ListAppender} 挂在 {@code ChatController} 的 logger 上；让
     * {@code SessionParticipantService.list(...)} 抛 {@code RuntimeException} 模拟 DB/权限故障
     * —— 这是该 warn 唯一可达路径（参数错误会先被 SSE 门 409 拦下，见 T5.6 联调结论）。</p>
     */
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
