package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import static org.junit.jupiter.api.Assertions.fail;

abstract class ChatIntegrationTestBase extends AbstractIntegrationTest {
    static HttpServer agentServer;

    static int agentPort;

    static final ExecutorService SSE_READERS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "chat-integration-sse-reader");
        thread.setDaemon(true);
        return thread;
    });

    static final java.util.concurrent.atomic.AtomicBoolean HOLD_CHAT_STREAM =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static volatile java.util.concurrent.CountDownLatch cancelSignal =
            new java.util.concurrent.CountDownLatch(1);

    @Autowired
    MessageRepository messageRepository;

    @Autowired
    McpInvocationRepository mcpInvocationRepository;

    @Autowired
    ChatRunRepository chatRunRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.repository.ChatRunHistoryRepository historyRepository;

    @Autowired
    EventStoreService eventStoreService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection;

    com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection() {
        if (chatConnection == null) {
            chatConnection = ChatBindingTestSupport.ensureChatConnection(
                    providerConnectionRepository, "USER", userId, "integration-chat");
        }
        return chatConnection;
    }

    @Autowired
    UserRepository userRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    AgentPrincipalService agentPrincipalService;

    @Autowired
    AgentTemplateService agentTemplateService;

    @Autowired
    BranchPathService branchPathService;

    @Autowired
    JwtTokenProvider jwtTokenProvider;

    @Autowired
    HealthMonitor healthMonitor;

    @Autowired
    SseEmitterManager sseEmitterManager;

    @Autowired
    ConfigService configService;

    String authToken;

    String userId;

    String workspaceId;

    String principalId;

    tools.jackson.databind.JsonNode principalPermissions;

    HttpResponse<InputStream> sseResponse;

    Future<?> sseReader;

    final AtomicInteger doneEvents = new AtomicInteger();

    final AtomicInteger terminalDoneBeforeCommit = new AtomicInteger();

    final StringBuilder sseTranscript = new StringBuilder();

    final java.util.concurrent.atomic.AtomicBoolean sseClosed =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static final java.util.concurrent.atomic.AtomicBoolean BUDGET_EXHAUSTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static final java.util.concurrent.atomic.AtomicBoolean NO_PROGRESS =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @DynamicPropertySource
    static void configureAgent(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentPort = agentServer.getAddress().getPort();
            agentServer.createContext("/internal/v1/agent/chat", exchange -> {
                if (BUDGET_EXHAUSTED.get()) {
                    byte[] response = ("event: error\n"
                            + "data: {\"code\":\"RUN_BUDGET_EXHAUSTED\",\"detail\":\"Run budget exhausted (turns)\","
                            + "\"dimension\":\"turns\",\"retryable\":false,\"outcome\":\"error\",\"type\":\"error\"}\n\n"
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

    int countByStatus(List<ResponseEntity<Map>> responses, HttpStatus status) {
        return (int) responses.stream()
                .filter(response -> response.getStatusCode() == status)
                .count();
    }

    String describeStatuses(List<ResponseEntity<Map>> responses) {
        return responses.stream()
                .map(response -> String.valueOf(response.getStatusCode().value()))
                .toList()
                .toString();
    }

    int countRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
    }

    int countNonTerminalRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND status IN ('accepted','queued','running','streaming',"
                        + "'awaiting_approval','dispatching','cancelling')",
                Integer.class, sessionId);
    }

    int countFailedTraceRunRows(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND status = 'failed' AND error_code = 'CHAT_IN_PROGRESS'",
                Integer.class, sessionId);
    }

    String runStatusSummary(String sessionId) {
        return String.valueOf(jdbcTemplate.queryForList(
                "SELECT status || '/' || coalesce(error_code, '-') FROM chat_runs "
                        + "WHERE CAST(session_id AS VARCHAR) = ? ORDER BY created_at",
                String.class, sessionId));
    }

    List<ResponseEntity<Map>> postChatConcurrently(String sessionId, List<String> contents,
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

    int countSseEvents(String expectedName) {
        int count = 0;
        for (String line : sseTranscript.toString().split("\\R")) {
            if (line.startsWith("event:")
                    && expectedName.equals(line.substring("event:".length()).trim())) {
                count++;
            }
        }
        return count;
    }

    ResponseEntity<Void> deleteSession(String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId,
                HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
    }

    boolean awaitSseEventCount(String eventName, int expected, long timeoutMs) {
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

    boolean awaitSseClosed(long timeoutMs) {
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

    void createSession(String sessionId) {
        Session session = new Session(workspaceId, userId, "Integration Chat");
        session.setId(UUID.fromString(sessionId));
        session.setModelProvider("custom-openai-compatible");
        session.setModelName("wire-model");
        ChatBindingTestSupport.bind(session, chatConnection(), apiRequestTemplates);
        sessionRepository.save(session);
        bindPrimaryParticipant(sessionId, principalId);
    }

    void clearPrimary(String sessionId) {
        sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .forEach(sessionParticipantRepository::delete);
    }

    ResponseEntity<Map> postChat(String sessionId, String content) {
        return postChat(sessionId, content, null, null);
    }

    ResponseEntity<Map> postChatWithoutTarget(String sessionId, String content) {
        String selectedBranchId = sessionRepository.existsById(UUID.fromString(sessionId))
                ? branchPathService.ensureRootBranchId(sessionId) : UUID.randomUUID().toString();
        return postChatOnBranch(sessionId, content, selectedBranchId, null, null, false);
    }

    ResponseEntity<Map> postChat(String sessionId, String content, String requestedPrincipalId) {
        return postChat(sessionId, content, requestedPrincipalId, null);
    }

    ResponseEntity<Map> postChat(String sessionId, String content, String requestedPrincipalId,
                                         String idempotencyKey) {
        String selectedBranchId = sessionRepository.existsById(UUID.fromString(sessionId))
                ? branchPathService.ensureRootBranchId(sessionId) : UUID.randomUUID().toString();
        return postChatOnBranch(sessionId, content, selectedBranchId, requestedPrincipalId, idempotencyKey);
    }

    ResponseEntity<Map> postChatOnBranch(String sessionId, String content, String branchId,
                                                  String requestedPrincipalId, String idempotencyKey) {
        return postChatOnBranch(sessionId, content, branchId, requestedPrincipalId, idempotencyKey, true);
    }

    ResponseEntity<Map> postChatOnBranch(String sessionId, String content, String branchId,
                                                  String requestedPrincipalId, String idempotencyKey,
                                                  boolean withAgentTarget) {
        Map<String, Object> request = new java.util.HashMap<>();
        request.put("sessionId", sessionId);
        request.put("branchId", branchId);
        request.put("content", content);
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        if (withAgentTarget) {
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

    String primaryParticipantId(String sessionId) {
        return sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId)).stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst()
                .map(participant -> participant.getId().toString())
                .orElse(principalId);
    }

    ResponseEntity<Map> postBranch(String sessionId, String idempotencyKey,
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

    void openSse(String sessionId) {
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
                } finally {
                    sseClosed.set(true);
                }
            });
        } catch (Exception e) {
            throw new AssertionError("SSE connection should be established", e);
        }
    }

    void awaitDoneEvents(int expected) {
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

    void awaitMessageCount(String sessionId, int expected) {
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

    static java.util.Set<String> actionClasses(tools.jackson.databind.JsonNode permissions) {
        java.util.Set<String> atoms = new java.util.TreeSet<>();
        if (permissions != null) {
            permissions.forEach(atom -> atoms.add(atom.path("actionClass").asText("")));
        }
        return atoms;
    }
}
