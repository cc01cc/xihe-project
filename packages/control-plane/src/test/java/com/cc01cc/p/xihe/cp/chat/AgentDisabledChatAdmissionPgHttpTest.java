package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.service.BranchPathService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

/**
 * task-1984: the real PostgreSQL + HTTP acceptance lane for "a disabled Agent cannot be addressed
 * through {@code POST /api/v1/chat}".
 *
 * <p>{@code AgentLifecyclePgHttpSseTest} proves the lifecycle side by inserting its running run
 * through the repository. That is not admission: it says nothing about what a real submission does
 * once {@code agent_principals.disabled_at} is set, nor about the durable-cancellation-before-SSE
 * order for a run that admission actually created. This class drives every case through the public
 * chat route, reads {@code chat_runs} / {@code messages} / {@code approval_requests} back from the
 * migrated PostgreSQL schema, and reads lifecycle frames from a real SSE socket.</p>
 */
class AgentDisabledChatAdmissionPgHttpTest extends AbstractIntegrationTest {

    private static final long WAIT_MS = 15_000L;

    private static HttpServer agentServer;
    /** When true the fake Agent holds its stream open, so the admitted run stays in flight. */
    private static final AtomicBoolean HOLD_CHAT_STREAM = new AtomicBoolean(false);
    private static volatile CountDownLatch releaseHold = new CountDownLatch(1);

    @DynamicPropertySource
    static void configureAgentServer(DynamicPropertyRegistry registry) {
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
                            releaseHold.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        output.write("event: done\ndata: {\"type\":\"done\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    return;
                }
                byte[] response = ("event: token\ndata: {\"content\":\"disabled-admission-reply\"}\n\n"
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
                        + "\"configRevision\":\"disabled-admission-test\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            agentServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "disabled-admission-agent");
                thread.setDaemon(true);
                return thread;
            }));
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-url", () -> "http://localhost:" + agentServer.getAddress().getPort()
                + "/internal/v1/agent/chat");
        registry.add("cp.chat.run.lease-ttl-seconds", () -> "1800");
    }

    @Autowired private UserRepository users;
    @Autowired private SessionRepository sessions;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private ChatRunRepository runs;
    @Autowired private MessageRepository messages;
    @Autowired private ProviderConnectionRepository connections;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private WorkspaceFixture workspaces;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ApiRequestTemplateService requestTemplates;
    @Autowired private AgentTemplateService agentTemplates;
    @Autowired private AgentPrincipalService agentPrincipals;
    @Autowired private AgentRunTokenService runTokens;
    @Autowired private ChatSubmissionService chatSubmissionService;
    @Autowired private HealthMonitor healthMonitor;
    @Autowired private JdbcTemplate jdbc;

    private final List<SseStream> openStreams = new CopyOnWriteArrayList<>();

    private String ownerToken;
    private String userId;
    private String workspaceId;
    private String agentId;
    private String sessionId;
    private String primaryParticipantId;
    private String humanMemberParticipantId;

    @AfterEach
    void tearDown() {
        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        for (SseStream stream : openStreams) {
            stream.close();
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
    void disabledAgentIsRefusedAtRealChatAdmissionWithZeroRunMessageAndApprovalRows() {
        fixture("refusal");
        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode(), "disable answers 204");
        long beforeMessages = userMessageCount();

        ResponseEntity<Map> explicitTarget = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.FORBIDDEN, explicitTarget.getStatusCode(), String.valueOf(explicitTarget.getBody()));
        assertEquals("PARTICIPANT_DISABLED", explicitTarget.getBody().get("code"),
                "the roster gate names the disabled Agent participant, not a generic 403");
        assertAdmissionWroteNothing(beforeMessages, "explicit TO to a disabled Agent");

        ResponseEntity<Map> speakAs = postChat(Map.of("asParticipantId", primaryParticipantId));
        assertEquals(HttpStatus.FORBIDDEN, speakAs.getStatusCode(), String.valueOf(speakAs.getBody()));
        assertEquals("PARTICIPANT_DISABLED", speakAs.getBody().get("code"));
        assertAdmissionWroteNothing(beforeMessages, "speak-as a disabled Agent");
    }

    /**
     * Defense-in-depth: the lifecycle writer always flags the principal AND every participant
     * projection in the same transaction, so the roster gates above refuse first. This pins the
     * race-safe recheck — the state a request can still see if the disable commits between the
     * request-thread authorization and admission. The HTTP request is refused by the roster gate;
     * the already-authorized admission is then driven directly (not a repository insert) and must
     * answer the Agent-level code before writing anything.
     */
    @Test
    void admissionRecheckAnswersAgentPrincipalDisabledWhenOnlyThePrincipalFlagIsSet() throws Exception {
        fixture("principal-flag-only");
        jdbc.update("UPDATE agent_principals SET disabled_at = now() WHERE CAST(id AS VARCHAR) = ?",
                agentId);
        long beforeMessages = userMessageCount();

        ResponseEntity<Map> viaHttp = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.FORBIDDEN, viaHttp.getStatusCode(), String.valueOf(viaHttp.getBody()));
        assertEquals("PARTICIPANT_DISABLED", viaHttp.getBody().get("code"),
                "the roster row is still enabled here, so the principal check is what refuses");
        assertAdmissionWroteNothing(beforeMessages, "principal-only disabled flag");

        // The request-thread gate already passed (the roster row is enabled); a disable landing
        // before admission must still be refused, with the Agent-level code, and write nothing.
        CpApiException refused = assertThrows(CpApiException.class, () ->
                chatSubmissionService.create(UUID.randomUUID().toString(), sessionId, userId,
                        workspaceId, branchPathService.ensureRootBranchId(sessionId), null,
                        "0".repeat(64), "smoke", "smoke", "none", null, null, null, "task-1984-race",
                        "race window probe", null, List.of(), primaryParticipantId));
        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("AGENT_PRINCIPAL_DISABLED", refused.getCode(),
                "the Agent-level admission gate owns the stable code");
        assertAdmissionWroteNothing(beforeMessages, "post-authorization admission recheck");
    }

    /**
     * task-1365 keeps an ordinary message legal when the Session has no addressee: disabling the
     * Agent must not turn "just say something in this conversation" into a refusal. The same holds
     * for the explicit-empty-TO suppression (D-1273): it never dispatches a model, so it keeps its
     * terminal {@code suppressed_no_responder} outcome instead of 409.
     */
    @Test
    void ordinaryMessageAndExplicitSuppressionStillPersistWithTheAgentDisabled() {
        fixture("message-only");
        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode());
        long beforeMessages = userMessageCount();

        ResponseEntity<Map> ordinary = postChat(Map.of());
        assertEquals(HttpStatus.ACCEPTED, ordinary.getStatusCode(), String.valueOf(ordinary.getBody()));
        assertEquals("message_only", ordinary.getBody().get("status"));
        assertNull(ordinary.getBody().get("runId"));
        assertEquals(beforeMessages + 1, userMessageCount());
        assertTrue(chatRuns().isEmpty(), "an ordinary message must never create a Run");

        ResponseEntity<Map> suppressed = postChat(Map.of("toParticipantIds", List.of()));
        assertEquals(HttpStatus.ACCEPTED, suppressed.getStatusCode(), String.valueOf(suppressed.getBody()));
        assertEquals("primary_suppressed", suppressed.getBody().get("reason"),
                "explicit-empty TO keeps its D-1273 suppression instead of 409");
        assertEquals("suppressed_no_responder", suppressed.getBody().get("terminalOutcome"));
        assertEquals(beforeMessages + 2, userMessageCount(),
                "the suppression still persists the user Message");
        String suppressedRunId = String.valueOf(suppressed.getBody().get("runId"));
        ChatRun suppressedRun = runs.findById(UUID.fromString(suppressedRunId)).orElseThrow();
        assertEquals("succeeded", suppressedRun.getStatus(),
                "the suppression Run is terminal with no Agent dispatched to the disabled principal");
    }

    /**
     * task-1994: an omitted TO stays an ordinary message even when the roster includes an ALWAYS
     * Agent member. It must not create a Run for that disabled Agent.
     */
    @Test
    void noToRemainsMessageOnlyWithDisabledAlwaysAgentMember() {
        fixture("always-member");
        AgentPrincipal alwaysMember = createAgent("AlwaysMember",
                "always" + UUID.randomUUID().toString().replace("-", ""));
        SessionParticipant alwaysParticipant = participants.saveAndFlush(new SessionParticipant(
                UUID.fromString(sessionId),
                SessionParticipant.KIND_AGENT, alwaysMember.getId(), SessionParticipant.ROLE_MEMBER,
                20, SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS));
        assertEquals(HttpStatus.NO_CONTENT, disableParticipant(alwaysMember.getId()).getStatusCode());
        long beforeMessages = userMessageCount();
        int beforeRuns = chatRuns().size();

        ResponseEntity<Map> messageOnly = postChat(Map.of("content", "task-1994 no TO message"));
        assertEquals(HttpStatus.ACCEPTED, messageOnly.getStatusCode(), String.valueOf(messageOnly.getBody()));
        assertEquals("message_only", messageOnly.getBody().get("status"));
        assertNull(messageOnly.getBody().get("runId"));
        assertEquals(beforeMessages + 1, userMessageCount());
        assertEquals(beforeRuns, chatRuns().size(),
                "an omitted TO never fans out to RESPOND_ALWAYS members");
        assertNotNull(alwaysParticipant.getId());
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from chat_runs where cast(agent_principal_id as varchar) = ?",
                Integer.class, alwaysMember.getId().toString()));
    }

    /**
     * task-1994 requirement 4: TO=[human] is a notification, not an Agent invocation. Even when the
     * Session's PRIMARY Agent is disabled, the send still answers 202 suppressed_no_responder and
     * creates no Agent run.
     */
    @Test
    void toHumanOnlyStaysAcceptedWithoutAnAgentRunWhenTheAgentIsDisabled() {
        fixture("to-human");
        seedHumanMember("HumanTarget", 40);
        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode());
        long beforeMessages = userMessageCount();

        ResponseEntity<Map> toHuman = postChat(Map.of(
                "toParticipantIds", List.of(humanMemberParticipantId)));
        assertEquals(HttpStatus.ACCEPTED, toHuman.getStatusCode(), String.valueOf(toHuman.getBody()));
        assertEquals("primary_suppressed", toHuman.getBody().get("reason"));
        assertEquals("suppressed_no_responder", toHuman.getBody().get("terminalOutcome"));
        assertEquals(beforeMessages + 1, userMessageCount(),
                "the human-targeted message is still persisted");
        String runId = String.valueOf(toHuman.getBody().get("runId"));
        ChatRun run = runs.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals("succeeded", run.getStatus());
        assertNull(run.getAgentPrincipalId(),
                "a HUMAN-only TO must not leave an Agent attribution, even after the disable");
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from approval_requests where cast(session_id as varchar) = ?",
                Integer.class, sessionId));
    }

    /**
     * task-1994: hold the target participant row so the real disable endpoint obtains the Agent row
     * lock and waits while updating its roster row. The chat request can pass preflight and commit
     * its user Message, then blocks on the same Agent row lock at admission. Releasing the
     * participant lock lets disable commit first; admission must wake, observe disabled, and record
     * a failed submission without creating a dispatchable Run.
     */
    @Test
    void disableCommitsWhileAdmissionIsBlockedBeforeTheRunInsert() throws Exception {
        fixture("race-window");
        long beforeMessages = userMessageCount();
        int beforeRuns = chatRuns().size();
        try (ExecutorService requests = executor();
             Connection blocker = holdPrincipalRowLock(UUID.fromString(agentId))) {
            Future<ResponseEntity<Map>> disableRequest = requests.submit(this::disable);
            awaitLockWaiters("agent_principals", 1);
            Future<ResponseEntity<Map>> blockedAdmission = requests.submit(() -> postChat(Map.of(
                    "content", "task-1994 race window",
                    "toParticipantIds", List.of(primaryParticipantId))));
            await().atMost(Duration.ofMillis(WAIT_MS))
                    .pollInterval(Duration.ofMillis(50))
                    .until(() -> blockedAdmission.isDone()
                            || lockWaiterCount("agent_principals") >= 2);
            if (blockedAdmission.isDone()) {
                ResponseEntity<Map> early = blockedAdmission.get(WAIT_MS, TimeUnit.MILLISECONDS);
                fail("chat finished before the expected admission lock wait: status="
                        + early.getStatusCode() + " body=" + early.getBody());
            }

            blocker.commit();
            ResponseEntity<Map> disabled = disableRequest.get(WAIT_MS, TimeUnit.MILLISECONDS);
            assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(),
                    "disable owns the principal row before admission's locked recheck");
            ResponseEntity<Map> result = blockedAdmission.get(WAIT_MS, TimeUnit.MILLISECONDS);
            assertEquals(HttpStatus.CONFLICT, result.getStatusCode(), String.valueOf(result.getBody()));
            assertEquals("AGENT_PRINCIPAL_DISABLED", result.getBody().get("code"));
        }
        long newMessages = userMessageCount() - beforeMessages;
        int newRuns = chatRuns().size() - beforeRuns;
        assertEquals(1, newMessages,
                "the HTTP trace transaction commits the user Message before admission");
        assertEquals(1, newRuns,
                "a committed user Message must have its failed submission trace");
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from chat_runs where cast(session_id as varchar) = ?"
                        + " and status = 'failed' and error_code = 'AGENT_PRINCIPAL_DISABLED'"
                        + " and terminal_at is not null",
                Integer.class, sessionId));
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from chat_runs where cast(session_id as varchar) = ?"
                        + " and terminal_at is null",
                Integer.class, sessionId),
                "no dispatchable nonterminal Run may survive the disable race");
    }

    @Test
    void enableRestoresAdmissionButTheOldRunTokenStaysDead() throws Exception {
        fixture("enable");
        HOLD_CHAT_STREAM.set(true);
        ResponseEntity<Map> admitted = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.ACCEPTED, admitted.getStatusCode(), String.valueOf(admitted.getBody()));
        String runId = String.valueOf(admitted.getBody().get("runId"));

        ChatRun run = runs.findById(UUID.fromString(runId)).orElseThrow();
        var token = runTokens.issue(run.getId(), UUID.fromString(sessionId), UUID.fromString(workspaceId),
                UUID.fromString(agentId), AgentRunTokenService.ISSUER_DISPATCH);
        assertEquals(AgentRunTokenService.Status.VALID, runTokens.verify(token.token()).status(),
                "the held run is still live when the token is minted");

        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode());
        HOLD_CHAT_STREAM.set(false);
        releaseHold.countDown();
        awaitTerminal(runId);
        // Lifecycle revokes only runs that are still non-terminal at disable time; this one was
        // still live, so the revoke is durable. (The endpoint returns after the after-commit
        // cancellation batch, so the row is already revoked here.)
        Object revokedAt = jdbc.queryForObject(
                "select revoked_at from agent_run_tokens where run_id = ?", Object.class, run.getId());
        assertNotNull(revokedAt, "disable revokes the live run credential in the durable store;"
                + " tokenRow=" + jdbc.queryForObject(
                        "select count(*) from agent_run_tokens where run_id = ?", Integer.class, run.getId())
                + " status=" + runs.findById(run.getId()).orElseThrow().getStatus()
                + " verify=" + runTokens.verify(token.token()).status());
        long afterDisableMessages = userMessageCount();
        int beforeSilencedRuns = chatRuns().size();
        ResponseEntity<Map> refused = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatusCode(), String.valueOf(refused.getBody()));
        assertEquals("PARTICIPANT_DISABLED", refused.getBody().get("code"));
        assertAdmissionWroteNothing(afterDisableMessages, beforeSilencedRuns,
                "disabled Agent after a real admitted run");

        assertEquals(HttpStatus.NO_CONTENT, enable().getStatusCode());
        ResponseEntity<String> internal = restClient.exchange(
                url("/internal/v1/context/" + sessionId + "/events/latest"), HttpMethod.GET,
                new HttpEntity<>(agentRunTokenHeaders(token.token())), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, internal.getStatusCode(),
                "enable clears admission only; the old run token stays dead");
        assertTrue(internal.getBody() != null && internal.getBody().contains("\"code\":\"RUN_TOKEN_"),
                String.valueOf(internal.getBody()));

        ResponseEntity<Map> readmitted = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.ACCEPTED, readmitted.getStatusCode(), String.valueOf(readmitted.getBody()));
        String newRunId = String.valueOf(readmitted.getBody().get("runId"));
        awaitTerminal(newRunId);
        assertEquals("succeeded", runs.findById(UUID.fromString(newRunId)).orElseThrow().getStatus(),
                "a new run starts and completes after enable");
        assertEquals("cancelled", runs.findById(run.getId()).orElseThrow().getStatus(),
                "the pre-disable run is not resurrected");
    }

    /**
     * The SSE notice is a notification, not an authority: it must arrive after the run row is
     * terminal. This run is created by the real admission route (held open by the fake Agent), so the
     * ordering claim no longer rests on a repository-inserted row.
     */
    @Test
    void lifecycleFrameArrivesAfterTheDurableCancellationOfAnAdmittedRun() throws Exception {
        fixture("sse-order");
        HOLD_CHAT_STREAM.set(true);
        ResponseEntity<Map> admitted = postChat(Map.of(
                "toParticipantIds", List.of(primaryParticipantId)));
        assertEquals(HttpStatus.ACCEPTED, admitted.getStatusCode(), String.valueOf(admitted.getBody()));
        String runId = String.valueOf(admitted.getBody().get("runId"));
        SseStream stream = openStreams.get(0);

        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode());
        SseFrame frame = waitForFrame(stream, candidate ->
                "agent_principal_disabled".equals(candidate.event())
                        && candidate.data().contains("\"principalId\":\"" + agentId + "\""),
                "agent_principal_disabled frame");
        ChatRun cancelled = runs.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals("cancelled", cancelled.getStatus(),
                "the run row is terminal when the frame is observed");
        assertNotNull(cancelled.getTerminalAt());
        assertTrue(frame.receivedAt().isAfter(cancelled.getTerminalAt()),
                "frame=" + frame.receivedAt() + " terminal=" + cancelled.getTerminalAt());
        assertTrue(frame.data().contains("\"cancellationFailures\":[]"),
                "a clean cancellation reports no failures: " + frame.data());
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from chat_run_history where run_id = ?", Integer.class,
                UUID.fromString(runId)), "exactly one durable terminal transition");
    }

    // ------------------------------------------------------------------ fixtures / helpers

    private void fixture(String label) {
        // A latch is one-shot: every test needs its own, otherwise a prior test's release leaks
        // into this one and the "held" run finishes before the assertion.
        HOLD_CHAT_STREAM.set(false);
        releaseHold = new CountDownLatch(1);
        String slug = label.replaceAll("[^a-z0-9]", "");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String email = "disabled-admission-" + unique + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD,
                        "DisabledAdmission" + slug, "da" + unique),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(), "registration succeeds");
        ownerToken = registered.getBody().getAccessToken();
        userId = registered.getBody().getUser().getId();
        UUID ownerId = UUID.fromString(userId);
        Workspace workspace = workspaces.ensureOwnedWorkspace(ownerId, "task-1984 " + label);
        workspaceId = workspace.getId().toString();
        workspaces.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);

        JsonNode template = agentTemplates.resolveForCreation(userId, workspaceId, null).snapshot();
        AgentPrincipal agent = agentPrincipals.createPrincipal(
                userId, "DisabledAgent" + slug, null, template);
        agentId = agent.getId().toString();
        workspaceAgents.saveAndFlush(new WorkspaceAgent(agentId, workspaceId,
                agent.getTemplateSnapshot().get("permissions").deepCopy()));

        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connections, "USER", userId, "disabled-admission-" + UUID.randomUUID());
        connection.setMaxInflight(null);
        ProviderConnection unlimited = connections.saveAndFlush(connection);

        Session session = new Session(workspaceId, userId, label + " session");
        session.setId(UUID.randomUUID());
        ChatBindingTestSupport.bind(session, unlimited, requestTemplates);
        Session saved = sessions.saveAndFlush(session);
        sessionId = saved.getId().toString();
        bindPrimaryParticipant(sessionId, agentId);
        branchPathService.ensureRootBranchId(sessionId);
        primaryParticipantId = participants.findBySessionIdOrderByOrderIndexAsc(saved.getId()).stream()
                .filter(row -> SessionParticipant.ROLE_PRIMARY.equals(row.getRole()))
                .findFirst().orElseThrow().getId().toString();

        healthMonitor.pollHealth();
        assertTrue(healthMonitor.isAgentUp(), "the fake Agent must be up before admission");
        // Run-bearing admission requires a live subscription (SSE_SUBSCRIPTION_REQUIRED otherwise).
        try {
            openSse("fixture-" + label);
        } catch (Exception failed) {
            throw new IllegalStateException("cannot open the fixture SSE stream", failed);
        }
    }

    private AgentPrincipal createAgent(String name, String slug) {
        JsonNode template = agentTemplates.resolveForCreation(userId, workspaceId, null).snapshot();
        AgentPrincipal agent = agentPrincipals.createPrincipal(userId, name + slug, null, template);
        workspaceAgents.saveAndFlush(new WorkspaceAgent(agent.getId().toString(), workspaceId,
                agent.getTemplateSnapshot().get("permissions").deepCopy()));
        return agent;
    }

    private void seedHumanMember(String name, int orderIndex) {
        String email = "disabled-human-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, name,
                        "dh" + UUID.randomUUID().toString().substring(0, 8)),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(), "human member registers");
        String memberUserId = registered.getBody().getUser().getId();
        workspaces.bindWorkspaceRole(workspaceId, memberUserId, WorkspaceRole.VIEWER);
        SessionParticipant human = new SessionParticipant(UUID.fromString(sessionId),
                SessionParticipant.KIND_HUMAN, UUID.fromString(memberUserId),
                SessionParticipant.ROLE_MEMBER, orderIndex,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        humanMemberParticipantId = participants.saveAndFlush(human).getId().toString();
    }

    private ResponseEntity<Map> disableParticipant(UUID principalId) {
        return restClient.exchange(url("/api/v1/agent-principals/" + principalId + "/disable"),
                HttpMethod.POST, new HttpEntity<>(null, headers()), Map.class);
    }

    /** Hold the Agent row so the lifecycle request queues before the submission admission recheck. */
    private Connection holdPrincipalRowLock(UUID principalId) throws Exception {
        Connection connection = jdbc.getDataSource().getConnection();
        connection.setAutoCommit(false);
        try (PreparedStatement statement = connection.prepareStatement(
                "select id from agent_principals where id = ? for update")) {
            statement.setObject(1, principalId);
            ResultSet rows = statement.executeQuery();
            assertTrue(rows.next(), "the Agent row must exist before the race probe locks it");
        }
        return connection;
    }

    private void awaitLockWaiters(String queryFragment, int expected) {
        try {
            await().atMost(Duration.ofMillis(WAIT_MS))
                    .pollInterval(Duration.ofMillis(50))
                    .untilAsserted(() -> assertTrue(expected <= lockWaiterCount(queryFragment),
                            "expected at least " + expected + " request(s) waiting on " + queryFragment));
        } catch (org.awaitility.core.ConditionTimeoutException timeout) {
            List<Map<String, Object>> lockWaits = jdbc.queryForList(
                    "select state, wait_event_type, wait_event, query from pg_stat_activity"
                            + " where pid <> pg_backend_pid() and wait_event_type = 'Lock'");
            fail("lock waiters for " + queryFragment + " expected " + expected
                    + "; actual=" + lockWaits, timeout);
        }
    }

    private int lockWaiterCount(String queryFragment) {
        Integer count = jdbc.queryForObject(
                "select count(*) from pg_stat_activity where wait_event_type = 'Lock'"
                        + " and query ilike ? and pid <> pg_backend_pid()",
                Integer.class, "%" + queryFragment + "%");
        return count == null ? 0 : count;
    }

    private static java.util.concurrent.ExecutorService executor() {
        return Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "disabled-admission-race");
            thread.setDaemon(true);
            return thread;
        });
    }

    private ResponseEntity<Map> postChat(Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("branchId", branchPathService.ensureRootBranchId(sessionId));
        body.put("content", "task-1984 admission probe");
        body.put("toolMode", "none");
        body.putAll(extra);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId);
        return restClient.exchange(url("/api/v1/chat"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> disable() {
        return lifecycle("disable");
    }

    private ResponseEntity<Map> enable() {
        return lifecycle("enable");
    }

    private ResponseEntity<Map> lifecycle(String action) {
        return restClient.exchange(url("/api/v1/agent-principals/" + agentId + "/" + action),
                HttpMethod.POST, new HttpEntity<>(null, headers()), Map.class);
    }

    private HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId);
        return headers;
    }

    private HttpHeaders agentRunTokenHeaders(String agentRunToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(agentRunToken);
        return headers;
    }

    private List<ChatRun> chatRuns() {
        return runs.findBySessionIdOrderByCreatedAtDescIdDesc(sessionId, PageRequest.of(0, 10));
    }

    /**
     * Only user-visible Messages matter here — the same predicate the suspicious-payload scan
     * asserts ({@code SessionMultiToRunDerivationTest}: {@code role='USER' and visibility='user'}).
     * A cancelled run can still land its partial assistant reply (the fake Agent emits one token
     * before it is stopped), and internal wake/suppression rows never render as user turns, so
     * neither may be mistaken for a refused submission writing something.
     */
    private long userMessageCount() {
        Long count = jdbc.queryForObject(
                "select count(*) from messages where CAST(session_id AS VARCHAR) = ?"
                        + " and role = 'USER' and visibility = 'user'",
                Long.class, sessionId);
        return count == null ? 0L : count;
    }

    /**
     * A refusal must leave nothing behind. Callers that already admitted a run pass its count, so
     * "zero new runs" is stated against the pre-probe snapshot instead of "the session never had one".
     */
    private void assertAdmissionWroteNothing(long expectedMessageCount, String what) {
        assertAdmissionWroteNothing(expectedMessageCount, 0, what);
    }

    private void assertAdmissionWroteNothing(long expectedMessageCount, int expectedRunCount,
                                             String what) {
        assertEquals(expectedMessageCount, userMessageCount(),
                what + ": a refused submission must not persist the user Message");
        assertEquals(expectedRunCount, chatRuns().size(),
                what + ": a refused submission must not create a chat_run");
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from approval_requests where CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId), what + ": a refused submission must leave zero approvals");
    }

    private void awaitTerminal(String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            Integer terminal = jdbc.queryForObject(
                    "select count(*) from chat_runs where CAST(id AS VARCHAR) = ? and terminal_at is not null",
                    Integer.class, runId);
            if (terminal != null && terminal > 0) {
                return;
            }
            Thread.sleep(50L);
        }
        fail("run " + runId + " never reached a terminal state");
    }

    private SseStream openSse(String connectionId) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(baseUrl + "/api/v1/events?sessionId="
                + sessionId + "&connectionId=" + connectionId).toURL().openConnection();
        connection.setRequestProperty("Authorization", "Bearer " + ownerToken);
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.setRequestProperty("X-XH-SSE-Connection-Id", connectionId);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout((int) WAIT_MS);
        SseStream stream = new SseStream(connection);
        openStreams.add(stream);
        Thread.ofPlatform().start(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                String currentEvent = null;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        stream.record(currentEvent, line.substring(5).trim());
                    } else if (line.startsWith("event:")) {
                        currentEvent = line.substring("event:".length()).trim();
                    } else if (line.isEmpty()) {
                        currentEvent = null;
                    }
                }
            } catch (Exception ignored) {
                // The test closes the stream; a closed socket is not a lifecycle failure.
            }
        });
        waitForFrame(stream, frame -> frame.data().contains("\"type\":\"connected\""),
                "SSE connected frame");
        return stream;
    }

    private SseFrame waitForFrame(SseStream stream, java.util.function.Predicate<SseFrame> condition,
                                  String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < deadline) {
            Optional<SseFrame> match = stream.frames.stream().filter(condition).findFirst();
            if (match.isPresent()) {
                return match.get();
            }
            Thread.sleep(50L);
        }
        fail("timed out waiting for " + what + "; frames=" + stream.frames);
        return null;
    }

    private static final class SseStream {
        private final HttpURLConnection connection;
        private final List<SseFrame> frames = new CopyOnWriteArrayList<>();

        private SseStream(HttpURLConnection connection) {
            this.connection = connection;
        }

        private void record(String event, String data) {
            frames.add(new SseFrame(event, data, Instant.now()));
        }

        private void close() {
            connection.disconnect();
        }
    }

    private record SseFrame(String event, String data, Instant receivedAt) {
    }
}
