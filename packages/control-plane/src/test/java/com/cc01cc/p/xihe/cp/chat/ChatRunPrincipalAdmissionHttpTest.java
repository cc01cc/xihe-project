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
 * task-1239: the per-principal chat-run ceiling over the real servlet stack + PostgreSQL.
 *
 * <p>The workspace ceiling of task-1200 bounds one tenant; nothing bounded one <b>subject</b>, so a
 * single agent could take a whole workspace's run budget. This test drives the principal layer with
 * the workspace layer deliberately wide open (16) and an all-unlimited credential, so a refusal can
 * only come from the principal layer:</p>
 * <ol>
 *   <li>same principal, second concurrent run ⇒ {@code 429 RESOURCE_EXHAUSTED} with
 *       {@code scope=run:principal:agent:<id>} and <b>no</b> run row (checklist R2: refuse first,
 *       persist never);</li>
 *   <li>a different principal in the same workspace is still admitted while the first one is
 *       parked, which also proves the workspace layer was never the one refusing;</li>
 *   <li>the terminal owner frees the principal slot, so the same principal can run again.</li>
 * </ol>
 *
 * <p>Note on the "null means never refuse" counter-proof: it is NOT attempted here. With
 * {@code cp.chat.run.principal.max-inflight} absent or non-positive the governor falls back to a
 * finite default (task-1239 requirement 5), so configuration cannot produce an unlimited principal
 * layer at all — that counter-proof lives in the unit test, where the seam can reach
 * {@code null}. Claiming it over HTTP would have been a reading of a different layer.</p>
 */
class ChatRunPrincipalAdmissionHttpTest extends AbstractIntegrationTest {

    private static HttpServer agentServer;
    private static final AtomicBoolean HOLD_CHAT_STREAM = new AtomicBoolean(false);
    /** Recreated per test: a one-shot latch shared across methods would let the held run escape. */
    private static volatile CountDownLatch releaseHold = new CountDownLatch(1);

    @DynamicPropertySource
    static void configureRunCeilings(DynamicPropertyRegistry registry) {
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
                byte[] response = ("event: token\ndata: {\"content\":\"principal-admission-reply\"}\n\n"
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
                        + "\"configRevision\":\"principal-admission-test\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "principal-admission-agent");
                thread.setDaemon(true);
                return thread;
            }));
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentServer.getAddress().getPort()
                + "/internal/v1/agent/chat");
        // The workspace layer is wide open on purpose: the refusal under test must be attributable
        // to the principal layer and to nothing else.
        registry.add("cp.chat.run.max-inflight", () -> "16");
        registry.add("cp.chat.run.principal.max-inflight", () -> "1");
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
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private AgentTemplateService agentTemplateService;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private ResourceGovernor governor;
    /** Not on the base class: each HTTP test declares its own (same as ChatRunAdmissionHttpTest). */
    @Autowired private JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<InputStream> openStreams = new ArrayList<>();

    private String authToken;
    private String userId;
    private String workspaceId;
    private JsonNode principalPermissions;
    private String firstPrincipalId;
    private String secondPrincipalId;
    private String firstSessionId;
    private String secondSessionId;
    private String otherPrincipalSessionId;

    @BeforeEach
    void setUp() throws Exception {
        restClient.setFailOnServerErrorsOnly();
        HOLD_CHAT_STREAM.set(false);
        releaseHold = new CountDownLatch(1);
        healthMonitor.pollHealth();
        String email = "principal-admission-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "PrincipalAdmissionTest"), AuthResponse.class);
        assertEquals(201, registered.getStatusCode().value());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);
        var defaultTemplate = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        AgentPrincipal first = agentPrincipalService.createPrincipal(
                userId, "PrincipalAdmissionFirst", null, defaultTemplate.snapshot());
        AgentPrincipal second = agentPrincipalService.createPrincipal(
                userId, "PrincipalAdmissionSecond", null, defaultTemplate.snapshot());
        principalPermissions = first.getTemplateSnapshot().get("permissions");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                first.getId().toString(), workspaceId, principalPermissions.deepCopy()));
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                second.getId().toString(), workspaceId, principalPermissions.deepCopy()));
        firstPrincipalId = first.getId().toString();
        secondPrincipalId = second.getId().toString();

        // Deliberately unlimited: the credential lease must NOT be the reason for any refusal here.
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connectionRepository, "USER", userId, "principal-admission-" + UUID.randomUUID());
        connection.setMaxInflight(null);
        ProviderConnection unlimited = connectionRepository.saveAndFlush(connection);
        // Two sessions for the SAME principal (the refusal pair), one for a DIFFERENT principal
        // (the no-collateral-damage pair). Same workspace throughout.
        firstSessionId = createBoundSession("PrincipalAdmissionA1", unlimited, firstPrincipalId);
        secondSessionId = createBoundSession("PrincipalAdmissionA2", unlimited, firstPrincipalId);
        otherPrincipalSessionId = createBoundSession("PrincipalAdmissionB1", unlimited, secondPrincipalId);
        openSse(firstSessionId);
        openSse(secondSessionId);
        openSse(otherPrincipalSessionId);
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
    void secondConcurrentRunOfTheSamePrincipalIsRefusedAtAdmissionWithNoRowBehind() throws Exception {
        HOLD_CHAT_STREAM.set(true);

        ResponseEntity<Map> first = postChat(firstSessionId, "hold the principal run slot");
        assertEquals(HttpStatus.ACCEPTED.value(), first.getStatusCode().value(), body(first));
        String heldRunId = String.valueOf(first.getBody().get("runId"));
        ResourceKey principalKey = ResourceKey.runPrincipal("agent:" + firstPrincipalId);
        assertEquals(1, governor.inflight(principalKey), "the held run occupies the principal bucket");
        assertEquals(1, governor.inflight(ResourceKey.run(workspaceId)),
                "the workspace layer admits freely here (ceiling 16), so any refusal is the principal one");

        ResponseEntity<Map> refused = postChat(secondSessionId, "must be refused by the principal ceiling");

        assertEquals(HttpStatus.TOO_MANY_REQUESTS.value(), refused.getStatusCode().value(),
                "the principal ceiling must answer on the request thread, not as an async run failure: "
                        + body(refused));
        Map<String, Object> problem = refused.getBody();
        assertNotNull(problem);
        assertEquals("RESOURCE_EXHAUSTED", problem.get("code"));
        assertEquals("RUN", problem.get("resourceKind"), "the kind stays RUN; the layer is named by scope");
        assertEquals("run:principal:agent:" + firstPrincipalId, problem.get("scope"),
                "the scope must name the principal bucket, not the workspace one");
        assertTrue(((Number) problem.get("retryAfterSeconds")).intValue() >= 1);
        assertEquals(String.valueOf(problem.get("retryAfterSeconds")),
                refused.getHeaders().getFirst("Retry-After"), "header and body carry the same hint");
        assertFalse(chatRunRepository.existsBySessionId(secondSessionId),
                "requirement 3: a refused request must not leave a run row behind");
        assertEquals(1, governor.inflight(principalKey),
                "counter-proof 3: the refusal did not leak a second slot");
        assertEquals(1, governor.inflight(ResourceKey.run(workspaceId)),
                "counter-proof 3: the workspace slot borrowed before the refusal was released again");

        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        awaitTerminal(heldRunId);
        assertEquals(0, governor.inflight(principalKey), "the terminal owner frees the principal slot");

        ResponseEntity<Map> admittedAgain = postChat(secondSessionId, "after the release");
        assertEquals(HttpStatus.ACCEPTED.value(), admittedAgain.getStatusCode().value(), body(admittedAgain));
        awaitTerminal(String.valueOf(admittedAgain.getBody().get("runId")));
    }

    @Test
    void anotherPrincipalInTheSameWorkspaceIsStillAdmittedWhileTheFirstIsParked() throws Exception {
        HOLD_CHAT_STREAM.set(true);

        ResponseEntity<Map> parked = postChat(firstSessionId, "park principal A");
        assertEquals(HttpStatus.ACCEPTED.value(), parked.getStatusCode().value(), body(parked));
        String parkedRunId = String.valueOf(parked.getBody().get("runId"));
        assertEquals(1, governor.inflight(ResourceKey.runPrincipal("agent:" + firstPrincipalId)));

        // Same workspace, different subject: must NOT be starved by principal A's full budget.
        ResponseEntity<Map> other = postChat(otherPrincipalSessionId, "principal B runs alongside");
        assertEquals(HttpStatus.ACCEPTED.value(), other.getStatusCode().value(),
                "counter-proof 2: one principal filling its ceiling must not block another: " + body(other));
        assertEquals(1, governor.inflight(ResourceKey.runPrincipal("agent:" + secondPrincipalId)));
        assertEquals(2, governor.inflight(ResourceKey.run(workspaceId)),
                "both occupy the workspace bucket (ceiling 16), so the workspace layer is not the limiter");

        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        awaitTerminal(parkedRunId);
        awaitTerminal(String.valueOf(other.getBody().get("runId")));
        assertEquals(0, governor.inflight(ResourceKey.runPrincipal("agent:" + firstPrincipalId)));
        assertEquals(0, governor.inflight(ResourceKey.runPrincipal("agent:" + secondPrincipalId)));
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
