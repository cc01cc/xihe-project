package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.ResourceGovernor;
import com.cc01cc.p.xihe.cp.policy.ResourceKey;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import tools.jackson.databind.JsonNode;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1200: the workspace-scoped chat-run ceiling, over the real servlet stack + PostgreSQL.
 *
 * <p>Before this card the only admission was the credential lease: with {@code maxInflight=null}
 * on a connection a workspace could start an unbounded number of runs, each holding a thread that
 * blocks on the Agent's SSE read for its whole life. This test drives the ceiling through HTTP with
 * an all-unlimited connection, so the refusal can only come from the new run admission:</p>
 * <ol>
 *   <li>second concurrent run in the same workspace ⇒ {@code 429 RESOURCE_EXHAUSTED} with
 *       {@code resourceKind=RUN} and {@code scope=run:<workspaceId>}, and <b>no</b> run row;</li>
 *   <li>the terminal owner releases the slot, so the next submit is admitted;</li>
 *   <li>while a slow provider holds a run, {@code /api/v1/health} still answers — and no platform
 *       thread named {@code xihe-chat-*} exists (the worker is virtual).</li>
 * </ol>
 */
class ChatRunAdmissionHttpTest extends AbstractIntegrationTest {

    private static HttpServer agentServer;
    private static final AtomicBoolean HOLD_CHAT_STREAM = new AtomicBoolean(false);
    /** Recreated per test: a one-shot latch shared across methods would let the held run escape. */
    private static volatile CountDownLatch releaseHold = new CountDownLatch(1);

    @DynamicPropertySource
    static void configureRunCeiling(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentServer.createContext("/internal/v1/agent/chat", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                if (HOLD_CHAT_STREAM.get()) {
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write("event: token\ndata: {\"content\":\"holding\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        try {
                            releaseHold.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        output.write("event: done\ndata: {\"type\":\"done\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    return;
                }
                byte[] response = ("event: token\ndata: {\"content\":\"run-admission-reply\"}\n\n"
                        + "event: done\ndata: {\"type\":\"done\"}\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.createContext("/internal/v1/agent/runs", exchange -> {
                byte[] response = "{\"status\":\"accepted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(202, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.createContext("/internal/v1/agent/health", exchange -> {
                byte[] response = ("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\","
                        + "\"configRevision\":\"run-admission-test\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "run-admission-agent");
                thread.setDaemon(true);
                return thread;
            }));
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentServer.getAddress().getPort()
                + "/internal/v1/agent/chat");
        // The only ceiling in this test: one run per workspace.
        registry.add("cp.chat.run.max-inflight", () -> "1");
        registry.add("cp.chat.run.lease-ttl-seconds", () -> "1800");
    }

    @Autowired private UserRepository userRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private SessionParticipantRepository sessionParticipantRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private ProviderConnectionRepository connectionRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ApiRequestTemplateService requestTemplates;
    @Autowired private HealthMonitor healthMonitor;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private AgentTemplateService agentTemplateService;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private ResourceGovernor governor;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<InputStream> openStreams = new ArrayList<>();

    private String authToken;
    private String userId;
    private String workspaceId;
    private JsonNode principalPermissions;
    private String firstSessionId;
    private String secondSessionId;

    @BeforeEach
    void setUp() throws Exception {
        restClient.setFailOnServerErrorsOnly();
        HOLD_CHAT_STREAM.set(false);
        releaseHold = new CountDownLatch(1);
        healthMonitor.pollHealth();
        String email = "run-admission-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "RunAdmissionTest"), AuthResponse.class);
        assertEquals(201, registered.getStatusCode().value());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);
        var defaultTemplate = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "RunAdmissionPrincipal", null, defaultTemplate.snapshot());
        principalPermissions = principal.getTemplateSnapshot().get("permissions");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                principal.getId().toString(), workspaceId, principalPermissions.deepCopy()));

        // Deliberately unlimited: the credential lease must NOT be the reason for any refusal here.
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connectionRepository, "USER", userId, "run-admission-" + UUID.randomUUID());
        connection.setMaxInflight(null);
        ProviderConnection unlimited = connectionRepository.saveAndFlush(connection);
        firstSessionId = createBoundSession("RunAdmissionFirst", unlimited, principal.getId().toString());
        secondSessionId = createBoundSession("RunAdmissionSecond", unlimited, principal.getId().toString());
        openSse(firstSessionId);
        openSse(secondSessionId);
    }

    @AfterEach
    void closeStreams() {
        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        for (InputStream stream : openStreams) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Only the subscription needs dropping.
            }
        }
        openStreams.clear();
    }

    @AfterAll
    static void stopAgentServer() {
        if (agentServer != null) {
            agentServer.stop(0);
        }
    }

    @Test
    void secondConcurrentRunInTheSameWorkspaceIsRefusedAtAdmissionWithNoRowBehind() throws Exception {
        HOLD_CHAT_STREAM.set(true);

        ResponseEntity<Map> first = postChat(firstSessionId, "hold the workspace run slot");
        assertEquals(HttpStatus.ACCEPTED.value(), first.getStatusCode().value(), body(first));
        String heldRunId = String.valueOf(first.getBody().get("runId"));
        assertEquals(1, governor.inflight(ResourceKey.run(workspaceId)));

        // Requirement 1 counter-proof, measured at runtime: a platform thread factory would leave a
        // thread called xihe-chat-<runId> in getAllStackTraces(); a virtual thread never appears there.
        assertFalse(Thread.getAllStackTraces().keySet().stream()
                        .anyMatch(thread -> ("xihe-chat-" + heldRunId).equals(thread.getName())),
                "the run worker must be virtual: a platform thread would be enumerable by name");

        // Requirement 3 counter-proof: a slow provider (this run is parked on the fake Agent's SSE
        // read) must not swallow the health endpoint.
        long healthStartedAt = System.nanoTime();
        ResponseEntity<String> health = restClient.getForEntity(baseUrl + "/api/v1/health", String.class);
        long healthMillis = (System.nanoTime() - healthStartedAt) / 1_000_000;
        assertEquals(HttpStatus.OK.value(), health.getStatusCode().value(), "health stays green");
        assertTrue(healthMillis < 5_000, "health must not queue behind the run worker (took "
                + healthMillis + "ms)");

        ResponseEntity<Map> refused = postChat(secondSessionId, "must be refused at admission");

        assertEquals(HttpStatus.TOO_MANY_REQUESTS.value(), refused.getStatusCode().value(),
                "the run ceiling must answer on the request thread, not as an async run failure: "
                        + body(refused));
        Map<String, Object> problem = refused.getBody();
        assertNotNull(problem);
        assertEquals("RESOURCE_EXHAUSTED", problem.get("code"));
        assertEquals("RUN", problem.get("resourceKind"));
        assertEquals("run:" + workspaceId, problem.get("scope"));
        assertTrue(((Number) problem.get("retryAfterSeconds")).intValue() >= 1);
        assertEquals(String.valueOf(problem.get("retryAfterSeconds")),
                refused.getHeaders().getFirst("Retry-After"), "header and body carry the same hint");
        assertEquals("no-store", refused.getHeaders().getFirst("Cache-Control"));
        assertFalse(chatRunRepository.existsBySessionId(secondSessionId),
                "a refused request must not leave a run row behind");
        assertEquals(1, governor.inflight(ResourceKey.run(workspaceId)),
                "the first run keeps the only slot");

        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        awaitTerminal(heldRunId);
        assertEquals(0, governor.inflight(ResourceKey.run(workspaceId)),
                "the terminal owner frees the workspace slot");

        ResponseEntity<Map> admittedAgain = postChat(secondSessionId, "after the release");
        assertEquals(HttpStatus.ACCEPTED.value(), admittedAgain.getStatusCode().value(), body(admittedAgain));
        awaitTerminal(String.valueOf(admittedAgain.getBody().get("runId")));
        assertEquals(0, governor.inflight(ResourceKey.run(workspaceId)));
    }

    @Test
    void aFinishedRunFreesTheWorkspaceSlotEvenWithNoConnectionCeiling() throws Exception {
        ResponseEntity<Map> first = postChat(firstSessionId, "finish quickly");
        assertEquals(HttpStatus.ACCEPTED.value(), first.getStatusCode().value(), body(first));
        awaitTerminal(String.valueOf(first.getBody().get("runId")));

        assertEquals(0, governor.inflight(ResourceKey.run(workspaceId)),
                "release cannot depend on a connection lease that was never borrowed");
        ResponseEntity<Map> second = postChat(secondSessionId, "next run is admitted");
        assertEquals(HttpStatus.ACCEPTED.value(), second.getStatusCode().value(), body(second));
        awaitTerminal(String.valueOf(second.getBody().get("runId")));
    }

    private String createBoundSession(String title, ProviderConnection boundConnection, String principalId) {
        String sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.fromString(sessionId));
        ChatBindingTestSupport.bind(session, boundConnection, requestTemplates);
        sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(sessionId, principalId);
        branchPathService.ensureRootBranchId(sessionId);
        return sessionId;
    }

    private void openSse(String sessionId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v1/events?sessionId=" + sessionId))
                .header("Authorization", "Bearer " + authToken)
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET()
                .build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(HttpStatus.OK.value(), response.statusCode());
        openStreams.add(response.body());
    }

    private ResponseEntity<Map> postChat(String sessionId, String content) {
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", content,
                "workspaceId", workspaceId,
                "userId", userId,
                // task-1673: an omitted TO is message_only. These cases exercise the Run ceiling,
                // so each request must target an actual responder.
                "toParticipantIds", List.of(primaryParticipantId(sessionId)));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(request, headers), Map.class);
    }

    private String primaryParticipantId(String sessionId) {
        return sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst()
                .orElseThrow()
                .getId()
                .toString();
    }

    private void awaitTerminal(String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            Integer terminal = jdbcTemplate.queryForObject(
                    "select count(*) from chat_runs where id = ? and terminal_at is not null",
                    Integer.class, UUID.fromString(runId));
            if (terminal != null && terminal > 0) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(false, "run " + runId + " never reached a terminal state");
    }

    private static String body(ResponseEntity<Map> response) {
        return String.valueOf(response.getBody());
    }
}
