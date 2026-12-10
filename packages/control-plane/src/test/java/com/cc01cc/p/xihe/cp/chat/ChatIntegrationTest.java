package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRunHistory;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ChatIntegrationTest extends AbstractIntegrationTest {

    private static HttpServer agentServer;
    private static int agentPort;
    private static final ExecutorService SSE_READERS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "chat-integration-sse-reader");
        thread.setDaemon(true);
        return thread;
    });
    /** PLAN-0352：假 Agent 可被切到“持有流直到取消”模式（删除在飞 run 的终态投递证据）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean HOLD_CHAT_STREAM =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile java.util.concurrent.CountDownLatch cancelSignal =
            new java.util.concurrent.CountDownLatch(1);

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private McpInvocationRepository mcpInvocationRepository;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.chat.repository.ChatRunHistoryRepository historyRepository;

    @Autowired
    private EventStoreService eventStoreService;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    private com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection;

    private com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection() {
        if (chatConnection == null) {
            chatConnection = ChatBindingTestSupport.ensureChatConnection(
                    providerConnectionRepository, "USER", userId, "integration-chat");
        }
        return chatConnection;
    }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private AgentPrincipalService agentPrincipalService;

    @Autowired
    private AgentTemplateService agentTemplateService;

    @Autowired
    private BranchPathService branchPathService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private HealthMonitor healthMonitor;

    @Autowired
    private SseEmitterManager sseEmitterManager;

    /** PLAN-0645: the per-Session run cap is instance config; cap=1 is the rollback valve. */
    @Autowired
    private ConfigService configService;

    private String authToken;
    private String userId;
    private String workspaceId;
    private String principalId;
    private tools.jackson.databind.JsonNode principalPermissions;
    private HttpResponse<InputStream> sseResponse;
    private Future<?> sseReader;
    private final AtomicInteger doneEvents = new AtomicInteger();
    private final AtomicInteger terminalDoneBeforeCommit = new AtomicInteger();
    private final StringBuilder sseTranscript = new StringBuilder();
    private final java.util.concurrent.atomic.AtomicBoolean sseClosed =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** PLAN-0492: 假 Agent 可切到“预算耗尽”模式（RUN_BUDGET_EXHAUSTED + dimension）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean BUDGET_EXHAUSTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * PLAN-0493: 假 Agent 可切到“无进展停止”模式（tier-2 上报 RUN_NO_PROGRESS + signal，
     * 走 0492 {stop, interrupt} 同一错误事件管道，不新增 wire 状态）。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean NO_PROGRESS =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @DynamicPropertySource
    static void configureAgent(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentPort = agentServer.getAddress().getPort();
            agentServer.createContext("/internal/v1/agent/chat", exchange -> {
                if (BUDGET_EXHAUSTED.get()) {
                    byte[] response = ("event: error\n"
                            + "data: {\"code\":\"RUN_BUDGET_EXHAUSTED\",\"detail\":\"Run budget exhausted (turns)\",\"dimension\":\"turns\",\"retryable\":false,\"outcome\":\"error\",\"type\":\"error\"}\n\n"
                            + "event: done\n"
                            + "data: {\"type\":\"done\",\"outcome\":\"error\",\"errorCode\":\"RUN_BUDGET_EXHAUSTED\"}\n\n")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                    exchange.sendResponseHeaders(200, response.length);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                    return;
                }
                if (NO_PROGRESS.get()) {
                    byte[] response = ("event: error\n"
                            + "data: {\"code\":\"RUN_NO_PROGRESS\",\"detail\":\"No progress detected (repeat)\",\"signal\":\"repeat\",\"retryable\":false,\"outcome\":\"error\",\"type\":\"error\"}\n\n"
                            + "event: done\n"
                            + "data: {\"type\":\"done\",\"outcome\":\"error\",\"errorCode\":\"RUN_NO_PROGRESS\"}\n\n")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                    exchange.sendResponseHeaders(200, response.length);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                    return;
                }
                if (HOLD_CHAT_STREAM.get()) {
                    exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write("event: token\ndata: {\"content\":\"holding\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        try {
                            cancelSignal.await(15, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        output.write(("event: error\n"
                                + "data: {\"code\":\"cancelled\",\"detail\":\"Run cancelled\",\"retryable\":false,\"outcome\":\"error\",\"type\":\"error\"}\n\n"
                                + "event: done\n"
                                + "data: {\"type\":\"done\",\"outcome\":\"error\",\"errorCode\":\"cancelled\"}\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    return;
                }
                byte[] response = ("event: token\n"
                        + "data: {\"content\":\"integration-reply\"}\n\n"
                        + "event: done\n"
                        + "data: {\"type\":\"done\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.createContext("/internal/v1/agent/runs", exchange -> {
                cancelSignal.countDown();
                byte[] response = "{\"status\":\"accepted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(202, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.createContext("/internal/v1/agent/health", exchange -> {
                byte[] response = "{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            // 默认 executor 为单线程（start() 线程）：持有的流会阻塞取消请求，必须并发处理。
            agentServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "chat-integration-agent");
                thread.setDaemon(true);
                return thread;
            }));
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentPort + "/internal/v1/agent/chat");
    }

    @BeforeEach
    void setUp() {
        healthMonitor.pollHealth();
        String email = "chat-int-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, TestDataFactory.PASSWORD, "ChatIntTest");
        ResponseEntity<AuthResponse> regResponse = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        authToken = regResponse.getBody().getAccessToken();

        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);
        var defaultTemplate = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "ChatIntegrationPrincipal", null, defaultTemplate.snapshot());
        principalId = principal.getId().toString();
        principalPermissions = principal.getTemplateSnapshot().get("permissions");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                principalId, workspaceId, principalPermissions.deepCopy()));
    }

    @AfterEach
    void closeSse() throws IOException {
        HOLD_CHAT_STREAM.set(false);
        cancelSignal.countDown();
        if (sseResponse != null) {
            sseResponse.body().close();
            sseResponse = null;
        }
        if (sseReader != null) {
            sseReader.cancel(true);
            sseReader = null;
        }
    }

    @AfterAll
    static void stopAgentServer() {
        if (agentServer != null) {
            agentServer.stop(0);
        }
        SSE_READERS.shutdownNow();
    }

    @Test
    void postChatWithoutAuthReturns401() {
        Map<String, Object> request = Map.of(
                "sessionId", "aaaaaaad-0000-0000-0000-000000000000",
                "content", "Hello"
        );

        ResponseEntity<Map> response = restClient.postForEntity(
                baseUrl + "/api/v1/chat", request, Map.class);

        assertEquals(HttpStatus.UNAUTHORIZED.value(), response.getStatusCode().value());
    }

    @Test
    void postChatWithoutSessionPrincipalPersistsMessageOnlyWithoutRun() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        sessionRepository.saveAndFlush(session);
        clearPrimary(sessionId);
        openSse(sessionId);

        ResponseEntity<Map> response = postChatWithoutTarget(sessionId, "message without an agent");

        // task-1365 (user ruling 2026-11-27): "does this Session have an agent" is no longer a
        // send-time admission gate. With no TO the message is persisted alone (message_only, no
        // Run) instead of refusing the send with 403 AGENT_PRINCIPAL_MISSING.
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("message_only", response.getBody().get("status"));
        assertNull(response.getBody().get("runId"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size(),
                "the message is persisted even when no agent answers");
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatWithExplicitPrincipalOnUnboundSessionIgnoresThePrincipalAndStoresTheMessage() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        sessionRepository.saveAndFlush(session);
        clearPrimary(sessionId);
        openSse(sessionId);

        String selectedBranchId = branchPathService.ensureRootBranchId(sessionId);
        ResponseEntity<Map> response = postChatOnBranch(
                sessionId, "bind on first message", selectedBranchId, principalId, "first-bind-idem", false);

        // PLAN-0689 A4b/A7 / task-1673: no caller can name a run principal, and an omitted TO is an
        // ordinary message. The client-supplied principal is ignored, so the message is stored
        // alone and no PRIMARY/Run is created from the request.
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("message_only", response.getBody().get("status"));
        assertFalse(sessionParticipantRepository.defaultToPrincipalId(UUID.fromString(sessionId)).isPresent(),
                "no PRIMARY may be created from an explicit request principal");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size());
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatForMissingSessionDoesNotLazyCreateSessionOrRun() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        sessionRepository.deleteById(UUID.fromString(sessionId));

        ResponseEntity<Map> response = postChat(sessionId, "must not recreate");

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertFalse(sessionRepository.existsById(UUID.fromString(sessionId)));
        assertFalse(chatRunRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatWithAuthReturnsAccepted() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Hello, this is a test message",
                "toParticipantIds", List.of(primaryParticipantId(sessionId)),
                "userId", userId,
                "workspaceId", workspaceId
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(request, headers);

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);

        assertEquals(HttpStatus.ACCEPTED.value(), response.getStatusCode().value());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        assertEquals("accepted", body.get("status"));
        assertEquals(sessionId, body.get("sessionId"));
        assertNotNull(body.get("messageId"));
        assertNotNull(body.get("runId"));
    }

    @Test
    void publicChatPersistsSelectedBranchOnRunAndUserMessage() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        String rootBranchId = branchPathService.ensureRootBranchId(sessionId);

        String historyRunId = UUID.randomUUID().toString();
        ChatRun historyRun = new ChatRun(historyRunId, sessionId, userId, workspaceId,
                "branch-history-" + historyRunId, "a".repeat(64), "provider", "model", "none", "succeeded");
        historyRun.setBranchId(rootBranchId);
        historyRun.setTerminalAt(java.time.Instant.now());
        historyRun.setTerminalOutcome("success");
        historyRun = chatRunRepository.saveAndFlush(historyRun);
        Message historyUser = new Message(sessionId, MessageRole.USER, "historical prompt");
        historyUser.setRunId(historyRunId);
        historyUser.setBranchId(rootBranchId);
        historyUser = messageRepository.saveAndFlush(historyUser);
        Message historyAssistant = new Message(sessionId, MessageRole.ASSISTANT, "historical answer");
        historyAssistant.setRunId(historyRunId);
        historyAssistant.setBranchId(rootBranchId);
        historyAssistant = messageRepository.saveAndFlush(historyAssistant);
        historyRun.setUserMessageId(historyUser.getId().toString());
        historyRun.setAssistantMessageId(historyAssistant.getId().toString());
        chatRunRepository.saveAndFlush(historyRun);
        eventStoreService.append(sessionId, workspaceId, userId, "prompt.admitted",
                Map.of("message", Map.of("role", "human", "content", "historical prompt")),
                historyRunId, rootBranchId);
        eventStoreService.append(sessionId, workspaceId, userId, "assistant.responded",
                Map.of("message", Map.of("role", "ai", "content", "historical answer")),
                historyRunId, rootBranchId);

        Message anchor = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .filter(message -> message.getRole() == MessageRole.ASSISTANT)
                .reduce((first, second) -> second)
                .orElseThrow();
        ResponseEntity<Map> createdBranch = postBranch(
                sessionId, "branch-chat-create", rootBranchId, anchor.getId().toString());
        assertEquals(HttpStatus.CREATED, createdBranch.getStatusCode(), String.valueOf(createdBranch.getBody()));
        String selectedBranchId = (String) createdBranch.getBody().get("branchId");

        openSse(sessionId);
        ResponseEntity<Map> response = postChatOnBranch(
                sessionId, "write on selected branch", selectedBranchId, principalId, "branch-chat-selected");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");

        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(selectedBranchId, run.getBranchId());
        Message userMessage = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .filter(message -> runId.equals(message.getRunId()))
                .filter(message -> message.getRole() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertEquals(selectedBranchId, userMessage.getBranchId());
        awaitMessageCount(sessionId, 4);
        awaitDoneEvents(1);
    }

    @Test
    void terminalDoneSseIsEmittedOnlyAfterDurableTerminalCommit() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);

        ResponseEntity<Map> response = postChat(sessionId, "verify terminal SSE ordering");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertTrue(doneEvents.get() >= 1, "the Agent terminal event reaches the live SSE client"));
        assertEquals(0, terminalDoneBeforeCommit.get(),
                "the live SSE client must never observe done before terminal_at is durable");
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals("succeeded", run.getStatus());
        assertNotNull(run.getTerminalAt());
    }

    /**
     * PLAN-0492 T2.2/T2.3: Agent 上报 RUN_BUDGET_EXHAUSTED（带 dimension）→ ChatRun
     * `failed` 终态 + errorDetail 归因 + chat_run_history durable 记录携带维度；
     * 同 session 可继续发送（接管不依赖旧 Run 图状态）。
     */
    @Test
    void budgetExhaustedConvergesToFailedWithDurableDimension() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        BUDGET_EXHAUSTED.set(true);
        try {
            ResponseEntity<Map> response = postChat(sessionId, "loop until the budget stops me");
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            String runId = (String) response.getBody().get("runId");
            awaitDoneEvents(1);

            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("error", run.getTerminalOutcome());
            assertEquals("RUN_BUDGET_EXHAUSTED", run.getErrorCode());
            assertEquals("budgetDimension=turns", run.getErrorDetail());
            assertNotNull(run.getTerminalAt());

            List<ChatRunHistory> history = historyRepository
                    .findByRunIdOrderBySequenceAsc(UUID.fromString(runId));
            assertEquals(1, history.size());
            assertEquals("terminal", history.get(0).getEventType());
            assertEquals("failed", history.get(0).getToStatus());
            assertEquals("RUN_BUDGET_EXHAUSTED", history.get(0).getErrorCode());
            assertEquals("{\"budgetDimension\":\"turns\"}", history.get(0).getPayload());
        } finally {
            BUDGET_EXHAUSTED.set(false);
        }

        // 接管：耗尽后同一 Session 仍可继续运行（队列/新 Run 不被旧的 failed 终态阻塞）。
        ResponseEntity<Map> second = postChat(sessionId, "resume after budget exhaustion");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitDoneEvents(2);
        ChatRun resumed = chatRunRepository.findById(
                UUID.fromString((String) second.getBody().get("runId"))).orElseThrow();
        assertEquals("succeeded", resumed.getStatus());
    }

    @Test
    void noProgressConvergesToFailedAndAllowsResume() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        NO_PROGRESS.set(true);
        try {
            ResponseEntity<Map> response = postChat(sessionId, "repeat the same call until stopped");
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            String runId = (String) response.getBody().get("runId");
            awaitDoneEvents(1);

            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("error", run.getTerminalOutcome());
            assertEquals("RUN_NO_PROGRESS", run.getErrorCode());
            // 触发事实只走 errorCode；errorDetail 归 0492 预算维度专用（本终态为 null）。
            assertNull(run.getErrorDetail());
            assertNotNull(run.getTerminalAt());

            List<ChatRunHistory> history = historyRepository
                    .findByRunIdOrderBySequenceAsc(UUID.fromString(runId));
            assertEquals(1, history.size());
            assertEquals("terminal", history.get(0).getEventType());
            assertEquals("failed", history.get(0).getToStatus());
            assertEquals("RUN_NO_PROGRESS", history.get(0).getErrorCode());
        } finally {
            NO_PROGRESS.set(false);
        }

        // 接管：无进展终态不阻塞同一 Session 的新 Run（与 0492 预算终态同构）。
        ResponseEntity<Map> second = postChat(sessionId, "resume after the loop guard stopped it");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitDoneEvents(2);
        ChatRun resumed = chatRunRepository.findById(
                UUID.fromString((String) second.getBody().get("runId"))).orElseThrow();
        assertEquals("succeeded", resumed.getStatus());
    }

    @Test
    void messageIsPersistedToDatabase() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "This message must be persisted",
                "toParticipantIds", List.of(primaryParticipantId(sessionId)),
                "userId", userId,
                "workspaceId", workspaceId
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(request, headers);

        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);

        awaitMessageCount(sessionId, 2);
        List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        assertFalse(messages.isEmpty());

        Message msg = messages.stream()
                .filter(message -> message.getRole() == MessageRole.USER)
                .findFirst()
                .orElseThrow();
        assertEquals("This message must be persisted", msg.getContent());
        assertEquals(MessageRole.USER, msg.getRole());
        assertEquals(sessionId, msg.getSessionId());
        assertNotNull(msg.getId());
        assertNotNull(msg.getCreatedAt());
    }

    @Test
    void postChatTwiceAfterDoneKeepsSessionSse() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);

        ResponseEntity<Map> first = postChat(sessionId, "first message");
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        awaitMessageCount(sessionId, 2);
        awaitDoneEvents(1);

        ResponseEntity<Map> second = postChat(sessionId, "second message");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitMessageCount(sessionId, 4);
        awaitDoneEvents(2);

        List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        assertEquals(2, messages.stream().filter(message -> message.getRole() == MessageRole.USER).count());
        assertEquals(2, messages.stream().filter(message -> message.getRole() == MessageRole.ASSISTANT).count());
        synchronized (sseTranscript) {
            assertTrue(countSseEvents("token") >= 2);
            assertTrue(countSseEvents("done") >= 2);
        }
    }

    /**
     * PLAN-0645 V1（HTTP 并发）：默认 cap=2 时，同 session、不同 key+content 的两个并发 POST
     * 必须**都被接纳**，且两条 run 同时在非终态。假 Agent 在 HOLD 模式持有在飞 run，
     * 判定点稳定落在并发窗口内。
     */
    @Test
    void concurrentPostChatAdmitsTwoRunsUnderTheDefaultCap() throws Exception {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                    List.of("concurrent content A", "concurrent content B"),
                    List.of("conc-cap2-a", "conc-cap2-b"));

            assertEquals(2, countByStatus(responses, HttpStatus.ACCEPTED),
                    "both submissions must be admitted under cap=2: " + describeStatuses(responses));
            assertEquals(0, countByStatus(responses, HttpStatus.CONFLICT),
                    "no submission may conflict while a slot is free: " + describeStatuses(responses));
            assertEquals(2, countRunRows(sessionId));
            assertEquals(2, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                    .filter(message -> message.getRole() == MessageRole.USER).count());
            assertEquals(2, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                            + "AND status IN ('accepted','queued','running','streaming',"
                            + "'awaiting_approval','dispatching','cancelling')",
                    Integer.class, sessionId),
                    "both runs stay in flight while the fake agent holds the streams");
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }

    /**
     * PLAN-0645 V3（cap=1 逐项等价冻结单飞）：把回滚开关切到 cap=1 后，同 session 的两个
     * 并发 POST 必须回到「恰好一个 202、一个 409 CHAT_IN_PROGRESS、DB 一行」。
     */
    @Test
    void concurrentPostChatUnderCapOneAdmitsExactlyOneRun() throws Exception {
        configService.putLayer("instance", "agent-config",
                Map.of("maxConcurrentRunsPerSession", "1"), "test", null, null);
        String sessionId = UUID.randomUUID().toString();
        try {
            createSession(sessionId);
            openSse(sessionId);
            HOLD_CHAT_STREAM.set(true);
            cancelSignal = new java.util.concurrent.CountDownLatch(1);
            try {
                List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                        List.of("concurrent content A", "concurrent content B"),
                        List.of("conc-diff-key-a", "conc-diff-key-b"));

                assertEquals(1, countByStatus(responses, HttpStatus.ACCEPTED),
                        "exactly one submission must be admitted: " + describeStatuses(responses));
                assertEquals(1, countByStatus(responses, HttpStatus.CONFLICT),
                        "exactly one submission must conflict: " + describeStatuses(responses));
                ResponseEntity<Map> conflict = responses.stream()
                        .filter(response -> response.getStatusCode() == HttpStatus.CONFLICT)
                        .findFirst()
                        .orElseThrow();
                assertEquals("CHAT_IN_PROGRESS", conflict.getBody().get("code"));
                // task-931「失败发送留痕」（用户裁定 A：留痕）：被拒的这一次不在准入事务里插非终态
                // run，而是在独立事务补一条终态 failed run（errorCode=CHAT_IN_PROGRESS）并挂上它自己
                // 的 user Message。于是 chat_runs 是 2 行、user Message 也是 2 条——但**在飞**仍必须
                // 恰好 1 行。单飞不变量靠下面两条 SQL 断言收紧，绝不靠"把行数放宽到 2"变绿。
                assertEquals(1, countNonTerminalRunRows(sessionId),
                        "exactly one run may stay in flight under cap=1: " + runStatusSummary(sessionId));
                assertEquals(1, countFailedTraceRunRows(sessionId),
                        "the refused send must leave exactly one CHAT_IN_PROGRESS trace run: "
                                + runStatusSummary(sessionId));
                assertEquals(2, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                        .filter(message -> message.getRole() == MessageRole.USER).count(),
                        "one live turn + one durable trace for the refused send");
            } finally {
                HOLD_CHAT_STREAM.set(false);
                cancelSignal.countDown();
            }
        } finally {
            configService.deleteKey("instance", "agent-config",
                    "maxConcurrentRunsPerSession", "test", null, null);
        }
    }

    /**
     * 并发幂等：同 key+content 的两个并发 POST 状态只能 ∈ {202, 409}（绝不能 500——
     * uq_chat_runs_user_session_idempotency 的重复插入必须被锁内幂等复查挡下），
     * DB 该 session run 行数 == 1；若两者都 202 则 runId 必须相同。
     */
    @Test
    void concurrentPostChatWithSameKeyNeverProducesServerError() throws Exception {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                    List.of("same concurrent content", "same concurrent content"),
                    List.of("conc-same-key", "conc-same-key"));

            for (ResponseEntity<Map> response : responses) {
                assertTrue(response.getStatusCode() == HttpStatus.ACCEPTED
                                || response.getStatusCode() == HttpStatus.CONFLICT,
                        "only 202/409 are allowed, got " + response.getStatusCode()
                                + ": " + describeStatuses(responses));
            }
            assertEquals(1, countRunRows(sessionId));
            List<String> acceptedRunIds = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.ACCEPTED)
                    .map(response -> (String) response.getBody().get("runId"))
                    .toList();
            if (acceptedRunIds.size() == 2) {
                assertEquals(acceptedRunIds.get(0), acceptedRunIds.get(1),
                        "an idempotent replay must return the original runId");
            }
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }

    private int countByStatus(List<ResponseEntity<Map>> responses, HttpStatus status) {
        return (int) responses.stream()
                .filter(response -> response.getStatusCode() == status)
                .count();
    }

    private String describeStatuses(List<ResponseEntity<Map>> responses) {
        return responses.stream()
                .map(response -> String.valueOf(response.getStatusCode().value()))
                .toList()
                .toString();
    }

    private int countRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
    }

    /** task-1000: runs that still occupy an admission slot (mirror of the gate's non-terminal set). */
    private int countNonTerminalRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND status IN ('accepted','queued','running','streaming',"
                        + "'awaiting_approval','dispatching','cancelling')",
                Integer.class, sessionId);
    }

    /** task-931 留痕：the terminal trace row a refused submission writes (not an admitted run). */
    private int countFailedTraceRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND status = 'failed' AND error_code = 'CHAT_IN_PROGRESS'",
                Integer.class, sessionId);
    }

    /** Diagnostic only: {@code status/errorCode} of every run row on this session. */
    private String runStatusSummary(String sessionId) {
        return String.valueOf(jdbcTemplate.queryForList(
                "SELECT status || '/' || coalesce(error_code, '-') FROM chat_runs "
                        + "WHERE CAST(session_id AS VARCHAR) = ? ORDER BY created_at",
                String.class, sessionId));
    }

    private List<ResponseEntity<Map>> postChatConcurrently(String sessionId, List<String> contents,
                                                           List<String> idempotencyKeys) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>(contents.size());
        for (int i = 0; i < contents.size(); i++) {
            String content = contents.get(i);
            String idempotencyKey = idempotencyKeys.get(i);
            futures.add(executor.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return postChat(sessionId, content, null, idempotencyKey);
            }));
        }
        try {
            List<ResponseEntity<Map>> responses = new ArrayList<>(futures.size());
            for (Future<ResponseEntity<Map>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * PLAN-0352 V1（无在飞 run）：删除成功后服务端 `complete`，会话 SSE 连接结束、
     * 无重连所需的错误事件、emitter 注销。
     */
    @Test
    void deleteSessionWithoutInFlightRunClosesSse() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        assertTrue(awaitSseEventCount("connected", 1, 3000), "SSE must be connected first");

        ResponseEntity<Void> response = deleteSession(sessionId);
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());

        assertTrue(awaitSseClosed(3000), "server must complete the session SSE after delete");
        assertFalse(sseEmitterManager.hasEmitter(sessionId), "emitter must be unregistered");
        synchronized (sseTranscript) {
            assertEquals(0, countSseEvents("error"), "active delete must not emit error events");
        }
        assertTrue(sessionRepository.findById(UUID.fromString(sessionId)).isEmpty());
    }

    /**
     * PLAN-0352 V1（有在飞 run）：删除先取消 → 终态序列（error code=cancelled + done）
     * 投递到会话 SSE → relay 终结（releaseRun）后删除事务 → complete；客户端先收到
     * 终态再看到连接结束，不产生悬挂流式状态。
     */
    @Test
    void deleteSessionWithInFlightRunDeliversCancelledTerminalThenClosesSse() {
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            String sessionId = UUID.randomUUID().toString();
            createSession(sessionId);
            openSse(sessionId);
            ResponseEntity<Map> chat = postChat(sessionId, "hold this run");
            assertEquals(HttpStatus.ACCEPTED, chat.getStatusCode());
            assertTrue(awaitSseEventCount("token", 1, 5000), "relay must be in-flight before delete");

            ResponseEntity<Void> response = deleteSession(sessionId);
            assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());

            assertTrue(awaitSseEventCount("error", 1, 5000),
                    "cancelled terminal error must reach the session SSE before close");
            assertTrue(awaitSseEventCount("done", 1, 5000),
                    "terminal done must reach the session SSE before close");
            assertTrue(awaitSseClosed(5000), "connection must end after terminal delivery");
            assertFalse(sseEmitterManager.hasEmitter(sessionId), "emitter must be unregistered");
            synchronized (sseTranscript) {
                String transcript = sseTranscript.toString();
                assertTrue(transcript.contains("\"code\":\"cancelled\""), transcript);
                assertTrue(transcript.indexOf("event:error") < transcript.indexOf("event:done"),
                        "terminal sequence must be error before done: " + transcript);
            }
            assertTrue(sessionRepository.findById(UUID.fromString(sessionId)).isEmpty());
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }

    private int countSseEvents(String expectedName) {
        int count = 0;
        for (String line : sseTranscript.toString().split("\\R")) {
            if (line.startsWith("event:")
                    && expectedName.equals(line.substring("event:".length()).trim())) {
                count++;
            }
        }
        return count;
    }

    private ResponseEntity<Void> deleteSession(String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId,
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
    }

    private boolean awaitSseEventCount(String eventName, int expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            synchronized (sseTranscript) {
                if (countSseEvents(eventName) >= expected) {
                    return true;
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for SSE event " + eventName, e);
            }
        }
        synchronized (sseTranscript) {
            return countSseEvents(eventName) >= expected;
        }
    }

    private boolean awaitSseClosed(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (sseClosed.get()) {
                return true;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for SSE close", e);
            }
        }
        return sseClosed.get();
    }

    private void createSession(String sessionId) {
        Session session = new Session(workspaceId, userId, "Integration Chat");
        session.setId(UUID.fromString(sessionId));
        session.setModelProvider("custom-openai-compatible");
        session.setModelName("wire-model");
        ChatBindingTestSupport.bind(session, chatConnection(), apiRequestTemplates);
        sessionRepository.save(session);
        bindPrimaryParticipant(sessionId, principalId);
    }

    private void clearPrimary(String sessionId) {
        sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .forEach(sessionParticipantRepository::delete);
    }

    private ResponseEntity<Map> postChat(String sessionId, String content) {
        return postChat(sessionId, content, null, null);
    }

    /** Deliberately omits {@code toParticipantIds}: an ordinary message with no responder. */
    private ResponseEntity<Map> postChatWithoutTarget(String sessionId, String content) {
        String selectedBranchId = sessionRepository.existsById(UUID.fromString(sessionId))
                ? branchPathService.ensureRootBranchId(sessionId) : UUID.randomUUID().toString();
        return postChatOnBranch(sessionId, content, selectedBranchId, null, null, false);
    }

    private ResponseEntity<Map> postChat(String sessionId, String content, String requestedPrincipalId) {
        return postChat(sessionId, content, requestedPrincipalId, null);
    }

    private ResponseEntity<Map> postChat(String sessionId, String content, String requestedPrincipalId,
                                         String idempotencyKey) {
        String selectedBranchId = sessionRepository.existsById(UUID.fromString(sessionId))
                ? branchPathService.ensureRootBranchId(sessionId) : UUID.randomUUID().toString();
        return postChatOnBranch(sessionId, content, selectedBranchId, requestedPrincipalId, idempotencyKey);
    }

    private ResponseEntity<Map> postChatOnBranch(String sessionId, String content, String branchId,
                                                  String requestedPrincipalId, String idempotencyKey) {
        return postChatOnBranch(sessionId, content, branchId, requestedPrincipalId, idempotencyKey, true);
    }

    private ResponseEntity<Map> postChatOnBranch(String sessionId, String content, String branchId,
                                                  String requestedPrincipalId, String idempotencyKey,
                                                  boolean withAgentTarget) {
        Map<String, Object> request = new java.util.HashMap<>();
        request.put("sessionId", sessionId);
        request.put("branchId", branchId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        if (withAgentTarget) {
            // task-1673: an omitted TO is an ordinary message and never creates a Run. Tests that
            // assert Run admission must address the Session's primary agent participant.
            request.put("toParticipantIds", List.of(primaryParticipantId(sessionId)));
        }
        if (requestedPrincipalId != null) {
            request.put("agentPrincipalId", requestedPrincipalId);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(request, headers), Map.class);
    }

    private String primaryParticipantId(String sessionId) {
        return sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId)).stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst()
                .map(participant -> participant.getId().toString())
                // The unbound-session probe deliberately has no participant; any stable,
                // non-empty id still selects the explicit-response path so the 403 guard runs.
                .orElse(principalId);
    }

    private ResponseEntity<Map> postBranch(String sessionId, String idempotencyKey,
                                           String sourceBranchId, String anchorMessageId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        Map<String, Object> request = Map.of(
                "sourceBranchId", sourceBranchId,
                "anchorMessageId", anchorMessageId);
        return restClient.exchange(baseUrl + "/api/v1/sessions/" + sessionId + "/branches",
                HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
    }

    private void openSse(String sessionId) {
        try {
            doneEvents.set(0);
            terminalDoneBeforeCommit.set(0);
            sseClosed.set(false);
            synchronized (sseTranscript) {
                sseTranscript.setLength(0);
            }
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/events?sessionId=" + sessionId))
                    .header("Authorization", "Bearer " + authToken)
                    .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE)
                    .GET()
                    .build();
            sseResponse = HttpClient.newHttpClient()
                    .sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                    .get(5, TimeUnit.SECONDS);
            assertEquals(HttpStatus.OK.value(), sseResponse.statusCode());
            InputStream stream = sseResponse.body();
            sseReader = SSE_READERS.submit(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        synchronized (sseTranscript) {
                            sseTranscript.append(line).append('\n');
                        }
                        if (line.startsWith("event:")
                                && "done".equals(line.substring("event:".length()).trim())) {
                            int terminalRows = jdbcTemplate.queryForObject(
                                    "SELECT count(*) FROM chat_runs WHERE session_id = ? AND terminal_at IS NOT NULL",
                                    Integer.class, UUID.fromString(sessionId));
                            if (terminalRows == 0) {
                                terminalDoneBeforeCommit.incrementAndGet();
                            }
                            doneEvents.incrementAndGet();
                        }
                    }
                } catch (IOException ignored) {
                    // The test closes the stream after assertions.
                } finally {
                    sseClosed.set(true);
                }
            });
        } catch (Exception e) {
            throw new AssertionError("SSE connection should be established", e);
        }
    }

    private void awaitDoneEvents(int expected) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (doneEvents.get() >= expected) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for SSE done event", e);
            }
        }
        fail("Expected at least " + expected + " SSE done events, got " + doneEvents.get());
    }

    private void awaitMessageCount(String sessionId, int expected) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size() >= expected) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for messages", e);
            }
        }
        fail("Expected at least " + expected + " messages");
    }

    /** The atom names of a cap/snapshot document ({@code [{"actionClass":"read"}, …]}). */
    private static java.util.Set<String> actionClasses(tools.jackson.databind.JsonNode permissions) {
        java.util.Set<String> atoms = new java.util.TreeSet<>();
        if (permissions != null) {
            permissions.forEach(atom -> atoms.add(atom.path("actionClass").asText("")));
        }
        return atoms;
    }
}
