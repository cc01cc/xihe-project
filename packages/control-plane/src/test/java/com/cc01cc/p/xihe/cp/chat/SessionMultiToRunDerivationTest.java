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
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-1380：多 TO 端到端 run 派生。
 *
 * <p>会话挂两个 AGENT participant：A {@code respond_policy=ALWAYS}（同时是 PRIMARY）、
 * B {@code respond_policy=WHEN_MENTIONED}。判据不是「接口 2xx」，而是落库事实：</p>
 * <ol>
 *   <li>不带 @ 的消息 ⇒ {@code chat_runs} 恰好 1 行，{@code agent_principal_id = A}；</li>
 *   <li>@B 的消息 ⇒ {@code chat_runs} 2 行，runId 不同，且两条 run 都指向同一条触发消息；</li>
 *   <li>每条发送只落 1 条用户可见消息（{@code role=USER, visibility=user}）。</li>
 * </ol>
 *
 * <p>为什么用真 HTTP + PostgreSQL：run 派生发生在 dispatch 链路（{@code targetedFanOut} →
 * {@code SessionWakeupService}），只有真上下文才能同时覆盖 SSE 订阅门、许可/健康门与
 * {@code chat_runs}/{@code messages} 的真实写入。假 Agent 只承接 {@code /internal/v1/agent/*}
 * 的 HTTP 面，不替换任何 CP 内部 bean。</p>
 */
class SessionMultiToRunDerivationTest extends AbstractIntegrationTest {

    private static HttpServer agentServer;

    @DynamicPropertySource
    static void configureAgent(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentServer.createContext("/internal/v1/agent/chat", exchange -> {
                // Echo the runId CP sent so a reader of the SSE stream can tell WHICH run an event
                // belongs to: the fake Agent is the only place that can label the relayed payload.
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String runId = extractRunId(body);
                byte[] response = (("event: token\ndata: {\"content\":\"multi-to-reply\",\"runId\":\""
                        + runId + "\"}\n\n"
                        + "event: done\ndata: {\"type\":\"done\",\"runId\":\"" + runId + "\"}\n\n"))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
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
                        + "\"configRevision\":\"multi-to-test\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "multi-to-agent");
                thread.setDaemon(true);
                return thread;
            }));
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentServer.getAddress().getPort()
                + "/internal/v1/agent/chat");
    }

    private static final String DISPLAY_ALWAYS = "MultiToAlwaysA";
    private static final String DISPLAY_MENTIONED = "MultiToMentionedB";
    /** Bounded polling budget for the durable wake event and the two SSE streams. */
    private static final long AWAIT_MS = 20_000;

    @Autowired private UserRepository userRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ProviderConnectionRepository connectionRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ApiRequestTemplateService requestTemplates;
    @Autowired private SessionParticipantService sessionParticipantService;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private AgentTemplateService agentTemplateService;
    @Autowired private HealthMonitor healthMonitor;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<InputStream> openStreams = new ArrayList<>();
    private final ConcurrentLinkedQueue<String> sseDataLines = new ConcurrentLinkedQueue<>();
    private volatile boolean sseReaderRunning;

    private String authToken;
    private String userId;
    private String workspaceId;
    private String alwaysPrincipalId;
    private String mentionedPrincipalId;
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        healthMonitor.pollHealth();
        String email = "multi-to-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "MultiToTest"), AuthResponse.class);
        assertEquals(201, registered.getStatusCode().value());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);

        var template = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        AgentPrincipal always = agentPrincipalService.createPrincipal(
                userId, DISPLAY_ALWAYS, null, template.snapshot());
        alwaysPrincipalId = always.getId().toString();
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(alwaysPrincipalId, workspaceId,
                always.getTemplateSnapshot().get("permissions").deepCopy()));
        AgentPrincipal mentioned = agentPrincipalService.createPrincipal(
                userId, DISPLAY_MENTIONED, null, template.snapshot());
        mentionedPrincipalId = mentioned.getId().toString();
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(mentionedPrincipalId, workspaceId,
                mentioned.getTemplateSnapshot().get("permissions").deepCopy()));

        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connectionRepository, "USER", userId, "multi-to-" + UUID.randomUUID());
        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "multi-to run derivation");
        session.setId(UUID.fromString(sessionId));
        ChatBindingTestSupport.bind(session, connection, requestTemplates);
        sessionRepository.saveAndFlush(session);

        // A：PRIMARY 路径固定写 RESPOND_ALWAYS + WAKE_ALL_MESSAGES。
        bindPrimaryParticipant(sessionId, alwaysPrincipalId);
        branchPathService.ensureRootBranchId(sessionId);
        // B：第二个 AGENT participant，只在被 @ 时响应。
        var added = sessionParticipantService.add(userId, workspaceId, sessionId,
                new SessionParticipantService.AddRequest(
                        SessionParticipant.KIND_AGENT, mentionedPrincipalId,
                        SessionParticipant.ROLE_MEMBER, null,
                        SessionParticipant.RESPOND_WHEN_MENTIONED, null, null));
        assertNotNull(added.participantId());
        openSse();
    }

    @AfterEach
    void closeStreams() {
        sseReaderRunning = false;
        for (InputStream stream : openStreams) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Only the subscription needs to be dropped.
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
    void messageWithoutMentionCreatesExactlyOneRunForTheAlwaysParticipant() throws Exception {
        long visibleBefore = visibleUserMessageCount();

        ResponseEntity<Map> response = postChat("plain message, no mention");

        assertEquals(HttpStatus.ACCEPTED.value(), response.getStatusCode().value(), body(response));
        String messageId = String.valueOf(response.getBody().get("messageId"));
        assertNotNull(messageId, body(response));
        assertEquals(visibleBefore + 1, visibleUserMessageCount(),
                "one send writes exactly one user-visible message");

        List<Map<String, Object>> runs = runsForMessage(messageId);
        assertEquals(1, runs.size(), "ALWAYS-only must derive exactly one run: " + runs);
        assertEquals(alwaysPrincipalId, String.valueOf(runs.get(0).get("agent_principal_id")),
                "the single run belongs to the ALWAYS participant (PRIMARY A): " + runs);
        assertEquals(String.valueOf(response.getBody().get("runId")),
                String.valueOf(runs.get(0).get("id")),
                "the response runId is the durable row's id");
    }

    @Test
    void mentionOfWhenMentionedParticipantDerivesTwoTraceableRunsForOneVisibleMessage() throws Exception {
        long visibleBefore = visibleUserMessageCount();

        ResponseEntity<Map> response = postChat("@" + DISPLAY_MENTIONED + " please answer this");

        assertEquals(HttpStatus.ACCEPTED.value(), response.getStatusCode().value(), body(response));
        String messageId = String.valueOf(response.getBody().get("messageId"));
        String rootRunId = String.valueOf(response.getBody().get("runId"));
        assertNotNull(messageId, body(response));
        List<String> runIds = stringList(response.getBody().get("runIds"));
        assertEquals(visibleBefore + 1, visibleUserMessageCount(),
                "one send writes exactly one user-visible message");

        System.out.println("[task-1380] chat response = " + body(response));
        System.out.println("[task-1380] all runs for session = " + allRuns());
        System.out.println("[task-1380] all messages for session = " + allMessages());

        // 判据②：两条 run 落库、runId 不同、归属正确（Lead 2026-11-28 裁 A 的持久契约）。
        assertEquals(2, runIds.size(),
                "A(ALWAYS) + B(@mentioned) must derive two runs: " + body(response));
        assertNotEquals(runIds.get(0), runIds.get(1), "two derived runs must carry different runIds");
        List<Map<String, Object>> runs = runsForIds(runIds);
        assertEquals(2, runs.size(), "both runIds must exist as durable rows: " + runs);
        assertEquals(Set.of(alwaysPrincipalId, mentionedPrincipalId),
                runs.stream().map(row -> String.valueOf(row.get("agent_principal_id")))
                        .collect(Collectors.toSet()),
                "the two runs belong to A (ALWAYS/PRIMARY) and B (WHEN_MENTIONED): " + runs);

        // 判据④：根 run 指向触发消息；派生 run 经 wake_dispatch 的轮次号追到根 run。
        Map<String, Object> rootRun = runOf(runs, rootRunId);
        assertEquals(messageId, String.valueOf(rootRun.get("user_message_id")),
                "the root run owns the visible message that triggered it: " + runs);
        String derivedRunId = runIds.stream().filter(id -> !id.equals(rootRunId))
                .findFirst().orElseThrow();
        Map<String, Object> derivedRun = runOf(runs, derivedRunId);
        assertNotEquals(messageId, String.valueOf(derivedRun.get("user_message_id")),
                "the derived run carries its own INTERNAL wake message (PLAN-0630 M5b/D3): " + runs);
        assertEquals("internal", visibility(String.valueOf(derivedRun.get("user_message_id"))),
                "the wake prompt message is pipeline-only, never visible in the stream");
        Map<String, Object> wake = awaitWakeDispatch(derivedRunId);
        assertEquals("wake:to:" + rootRunId, String.valueOf(wake.get("wake_round")),
                "the durable wake row links the derived run to the root run of THIS submission");
        assertEquals("submitted", String.valueOf(wake.get("outcome")));

        // 判据⑤：两个 run 各有事件流（同一条 SSE 订阅上看到两个 runId）。
        Set<String> streamRunIds = awaitStreamedRunIds(rootRunId, derivedRunId);
        assertEquals(Set.of(rootRunId, derivedRunId), streamRunIds,
                "both derived runs must emit their own SSE events: " + streamRunIds);
    }

    /** 卡面反证：B 改成 MUTED 后，同一条 @B 消息只派生 1 个 run（A）。 */
    @Test
    void mutedParticipantIsNeverWokenSoTheSameMentionDerivesOneRun() throws Exception {
        String participantB = sessionParticipantService.list(userId, workspaceId, sessionId)
                .participants().stream()
                .filter(view -> mentionedPrincipalId.equals(String.valueOf(view.principalId())))
                .map(view -> view.participantId().toString())
                .findFirst().orElseThrow();
        sessionParticipantService.update(userId, workspaceId, sessionId, participantB,
                new SessionParticipantService.UpdateRequest(null, null,
                        SessionParticipant.RESPOND_MUTED, null, null, null));

        ResponseEntity<Map> response = postChat("@" + DISPLAY_MENTIONED + " you are muted now");

        assertEquals(HttpStatus.ACCEPTED.value(), response.getStatusCode().value(), body(response));
        String messageId = String.valueOf(response.getBody().get("messageId"));
        List<Map<String, Object>> runs = runsForMessage(messageId);
        assertEquals(1, runs.size(), "MUTED must not derive a second run: " + runs);
        assertEquals(alwaysPrincipalId, String.valueOf(runs.get(0).get("agent_principal_id")),
                "only the ALWAYS participant answers a muted target: " + runs);
        assertEquals(List.of(), stringList(response.getBody().get("runIds")).stream()
                .filter(id -> !id.equals(String.valueOf(runs.get(0).get("id")))).toList(),
                "no extra runId may be reported for a muted target: " + body(response));
    }

    // --- waits ------------------------------------------------------------------------------

    private Map<String, Object> awaitWakeDispatch(String derivedRunId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (Map<String, Object> event : wakeEvents()) {
                if (derivedRunId.equals(String.valueOf(event.get("run_id")))) {
                    return event;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no wake_dispatch row for derived run " + derivedRunId
                + "; observed=" + wakeEvents());
    }

    private Set<String> awaitStreamedRunIds(String rootRunId, String derivedRunId)
            throws InterruptedException {
        Set<String> wanted = Set.of(rootRunId, derivedRunId);
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            Set<String> seen = sseDataLines.stream()
                    .map(SessionMultiToRunDerivationTest::runIdOf)
                    .filter(java.util.Objects::nonNull)
                    .filter(wanted::contains)
                    .collect(Collectors.toSet());
            if (seen.containsAll(wanted)) {
                return seen;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the SSE stream never carried both runs' events; seen="
                + sseDataLines);
    }

    // --- fixtures ---------------------------------------------------------------------------

    private static Map<String, Object> runOf(List<Map<String, Object>> runs, String runId) {
        return runs.stream()
                .filter(row -> runId.equals(String.valueOf(row.get("id"))))
                .findFirst().orElseThrow();
    }

    private String visibility(String messageId) {
        return jdbcTemplate.queryForObject(
                "select visibility from messages where id = CAST(? AS UUID)", String.class, messageId);
    }

    private long visibleUserMessageCount() {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from messages where session_id = CAST(? AS UUID)"
                        + " and role = 'USER' and visibility = 'user'",
                Long.class, sessionId);
        return count == null ? 0 : count;
    }

    private List<Map<String, Object>> runsForMessage(String messageId) {
        return jdbcTemplate.queryForList(
                "select id, agent_principal_id, user_message_id, origin, trigger_source,"
                        + " parent_run_id, status from chat_runs"
                        + " where session_id = CAST(? AS UUID) and user_message_id = CAST(? AS UUID)"
                        + " order by created_at",
                sessionId, messageId);
    }

    private List<Map<String, Object>> runsForIds(List<String> runIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String runId : runIds) {
            rows.addAll(jdbcTemplate.queryForList(
                    "select id, agent_principal_id, user_message_id, origin, trigger_source,"
                            + " parent_run_id, status from chat_runs where id = CAST(? AS UUID)",
                    runId));
        }
        return rows;
    }

    private List<Map<String, Object>> allRuns() {
        return jdbcTemplate.queryForList(
                "select id, agent_principal_id, user_message_id, origin, trigger_source,"
                        + " parent_run_id, status from chat_runs"
                        + " where session_id = CAST(? AS UUID) order by created_at",
                sessionId);
    }

    private List<Map<String, Object>> allMessages() {
        return jdbcTemplate.queryForList(
                "select id, run_id, role, visibility, left(content, 48) as head from messages"
                        + " where session_id = CAST(? AS UUID) order by created_at",
                sessionId);
    }

    private List<Map<String, Object>> wakeEvents() {
        return jdbcTemplate.queryForList(
                "select payload->>'outcome' as outcome, payload->>'runId' as run_id,"
                        + " payload->>'wakeRoundId' as wake_round, payload->>'participantId' as participant"
                        + " from context_events where session_id = CAST(? AS UUID)"
                        + " and event_type = 'wake_dispatch' order by sequence",
                sessionId);
    }

    private void openSse() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v1/events?sessionId=" + sessionId))
                .header("Authorization", "Bearer " + authToken)
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET()
                .build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(HttpStatus.OK.value(), response.statusCode());
        openStreams.add(response.body());
        sseReaderRunning = true;
        Thread reader = new Thread(() -> drainStream(response.body()), "multi-to-sse-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** Collects only the {@code data:} lines; a closed stream ends the thread. */
    private void drainStream(InputStream stream) {
        try (java.io.BufferedReader in = new java.io.BufferedReader(
                new java.io.InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while (sseReaderRunning && (line = in.readLine()) != null) {
                if (line.startsWith("data:")) {
                    sseDataLines.add(line.substring(5).trim());
                }
            }
        } catch (IOException closed) {
            // Expected once the subscription is dropped in @AfterEach.
        }
    }

    private static String extractRunId(String json) {
        int at = json.indexOf("\"runId\":\"");
        if (at < 0) {
            return "unknown";
        }
        int start = at + "\"runId\":\"".length();
        int end = json.indexOf('"', start);
        return end < 0 ? "unknown" : json.substring(start, end);
    }

    private static String runIdOf(String dataLine) {
        int at = dataLine.indexOf("\"runId\":\"");
        if (at < 0) {
            return null;
        }
        int start = at + "\"runId\":\"".length();
        int end = dataLine.indexOf('"', start);
        return end < 0 ? null : dataLine.substring(start, end);
    }

    private ResponseEntity<Map> postChat(String content) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("branchId", branchPathService.ensureRootBranchId(sessionId));
        request.put("content", content);
        // task-1673: an omitted TO is an ordinary message and creates no Run. This lane is about
        // multi-TO derivation, so address the ALWAYS and the mentionable participant explicitly.
        request.put("toParticipantIds", List.of(
                sessionParticipantService.participantIdForPrincipal(
                        UUID.fromString(sessionId), UUID.fromString(alwaysPrincipalId)).orElseThrow().toString(),
                sessionParticipantService.participantIdForPrincipal(
                        UUID.fromString(sessionId), UUID.fromString(mentionedPrincipalId)).orElseThrow().toString()));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId);
        return restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(request, headers), Map.class);
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static String body(ResponseEntity<Map> response) {
        return String.valueOf(response.getBody());
    }
}
