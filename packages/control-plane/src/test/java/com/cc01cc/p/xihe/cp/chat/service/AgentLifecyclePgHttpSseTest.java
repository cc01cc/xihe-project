package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * task-1855: the real PostgreSQL + HTTP + SSE acceptance lane for Agent lifecycle.
 *
 * <p>This class deliberately uses no mocks. Disable/enable run through the public HTTP faces,
 * the run token reaches {@code /internal/v1/**} through {@link com.cc01cc.p.xihe.cp.config.InternalTokenFilter},
 * {@code chat_runs} is read back from the migrated PostgreSQL schema, and SSE frames are read
 * from an actual socket.</p>
 */
class AgentLifecyclePgHttpSseTest extends AbstractIntegrationTest {

    private static final long WAIT_MS = 10_000L;

    @Autowired private WorkspaceFixture workspaces;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private ChatRunRepository runs;
    @Autowired private AgentRunTokenService runTokens;
    @Autowired private ProviderConnectionRepository connections;
    @Autowired private JdbcTemplate jdbc;

    private final List<SseStream> openStreams = new CopyOnWriteArrayList<>();
    private AuthResponse owner;
    private String ownerToken;
    private UUID ownerId;
    private UUID workspaceId;
    private UUID agentId;
    private UUID sessionId;

    @AfterEach
    void closeStreams() {
        for (SseStream stream : openStreams) {
            stream.close();
        }
        openStreams.clear();
    }

    @Test
    void disableRevokesLiveTokenCancelsRunOnceAndPushesTheLifecycleFrame() throws Exception {
        fixture("disable");
        ChatRun run = newRunningRun();
        AgentRunTokenService.IssuedToken token = issue(run);
        assertEquals(AgentRunTokenService.Status.VALID, runTokens.verify(token.token()).status());

        SseStream stream = openSse("lifecycle-tab");
        ResponseEntity<Map> disabled = restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/disable"), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(), String.valueOf(disabled.getBody()));

        assertEquals(AgentRunTokenService.Status.REVOKED, runTokens.verify(token.token()).status(),
                "disable revokes the live run token in the durable store");
        ResponseEntity<String> internal = exchange("/internal/v1/context/" + sessionId + "/events/latest",
                HttpMethod.GET, token.token(), null);
        assertEquals(HttpStatus.UNAUTHORIZED, internal.getStatusCode(),
                "the revoked Agent run token is refused by the real internal filter");
        assertTrue(internal.getBody() != null && internal.getBody().contains("\"code\":\"RUN_LEASE_"),
                String.valueOf(internal.getBody()));

        ChatRun cancelled = runs.findById(run.getId()).orElseThrow();
        assertEquals("cancelled", cancelled.getStatus());
        assertNotNull(cancelled.getTerminalAt(), "the cancellation writes the terminal timestamp");
        assertEquals(1, historyRows(run.getId()), "exactly one cancellation history row");
        assertEquals("cancelled", historyTerminalStatus(run.getId()),
                "the history row records the one terminal transition");
        SseFrame lifecycleFrame = waitForFrame(stream, frame ->
                "agent_principal_disabled".equals(frame.event())
                        && frame.data().contains("\"principalId\":\"" + agentId + "\"")
                        && frame.data().contains("\"reason\":\"agent_disabled\""),
                "agent_principal_disabled frame");
        assertEquals("cancelled", runStatusAtFrameArrival(run.getId(), stream),
                "the SSE notification is observed after the durable cancellation");
        assertTrue(lifecycleFrame.receivedAt().isAfter(cancelled.getTerminalAt()),
                "the lifecycle notification arrives after the durable terminal timestamp; frame="
                        + lifecycleFrame.receivedAt() + " terminal=" + cancelled.getTerminalAt());
    }

    @Test
    void enableRestoresAdmissionButTheOldTokenStaysDeadAndANewSessionCanBindAgain() throws Exception {
        fixture("enable");
        ChatRun run = newRunningRun();
        AgentRunTokenService.IssuedToken token = issue(run);
        ResponseEntity<Map> disabled = restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/disable"), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(), String.valueOf(disabled.getBody()));
        assertEquals("cancelled", runs.findById(run.getId()).orElseThrow().getStatus());
        ResponseEntity<Map> enabled = restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/enable"), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.NO_CONTENT, enabled.getStatusCode(), String.valueOf(enabled.getBody()));
        assertEquals(AgentRunTokenService.Status.REVOKED, runTokens.verify(token.token()).status(),
                "enable clears admission only; the old run credential remains revoked");
        assertNull(principals.findById(agentId).orElseThrow().getDisabledAt());
        ResponseEntity<String> internal = restClient.exchange(
                url("/internal/v1/context/" + sessionId + "/events/latest"), HttpMethod.GET,
                new HttpEntity<>(runLeaseHeaders(token.token())), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, internal.getStatusCode(),
                "enable does not revive the old run token");
        assertTrue(internal.getBody() != null && internal.getBody().contains("\"code\":\"RUN_LEASE_"),
                String.valueOf(internal.getBody()));

        UUID newSessionId = createSessionThroughHttp("enable-new-session");
        List<SessionParticipant> newRows = participants.findBySessionIdOrderByOrderIndexAsc(newSessionId);
        SessionParticipant primary = newRows.stream()
                .filter(row -> SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind()))
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst().orElseThrow();
        assertEquals(agentId, primary.getPrincipalId(),
                  "the enabled Agent is bound as the default TO of a new Session");
        assertEquals(1L, newRows.stream()
                .filter(row -> SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())
                        && row.hasDefaultTo())
                  .count(), "exactly one Agent default-TO row");
        assertEquals("cancelled", runs.findById(run.getId()).orElseThrow().getStatus(),
                "the old run is never resurrected by enable");
    }

    private void fixture(String label) throws Exception {
        owner = register(label + "-owner");
        ownerToken = owner.getAccessToken();
        ownerId = UUID.fromString(owner.getUser().getId());
        workspaceId = workspaces.createOwnedWorkspace("task-1855 " + label, ownerId.toString()).getId();

        AgentPrincipal agent = new AgentPrincipal();
        agent.setName("task-1855 " + label + " agent");
        agent.setCreatedByUserId(ownerId.toString());
        agent.setAgentOwnerUserId(ownerId);
        agentId = principals.saveAndFlush(agent).getId();
        workspaceAgents.saveAndFlush(new WorkspaceAgent(agentId.toString(), workspaceId.toString(),
                tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode()));

        sessionId = createSessionThroughHttp("task-1855 " + label + " session");
    }

    private ChatRun newRunningRun() {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), sessionId.toString(), ownerId.toString(),
                workspaceId.toString(), "idem-" + runId, "0".repeat(64), "deepseek",
                "deepseek-chat", "none", "running");
        run.setAgentPrincipalId(agentId);
        return runs.saveAndFlush(run);
    }

    private AgentRunTokenService.IssuedToken issue(ChatRun run) {
        return runTokens.issue(run.getId(), UUID.fromString(run.getSessionId()), workspaceId, agentId,
                AgentRunTokenService.ISSUER_DISPATCH);
    }

    private UUID createSessionThroughHttp(String title) throws Exception {
        ProviderConnection connection = fixtureConnection();
        Map<String, Object> body = Map.of(
                "workspaceId", workspaceId.toString(),
                "title", title,
                "agentPrincipalId", agentId.toString(),
                "modelProvider", connection.getProviderId(),
                "modelName", "deepseek-chat",
                "providerConnectionId", connection.getId().toString());
        ResponseEntity<Map> response = restClient.exchange(url("/api/v1/sessions"), HttpMethod.POST,
                new HttpEntity<>(body, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        Object id = response.getBody().get("id");
        assertNotNull(id, "session create returns its id");
        return UUID.fromString(id.toString());
    }

    private AuthResponse register(String label) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new com.cc01cc.p.xihe.cp.auth.RegisterRequest(
                        label.replaceAll("[^a-z0-9]", "") + "-" + UUID.randomUUID() + "@test.com",
                        TestDataFactory.PASSWORD, label),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        return response.getBody();
    }

    private ProviderConnection fixtureConnection() {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(ownerId.toString());
        connection.setProviderId("custom-openai-compatible");
        connection.setConnectionKey("task-1855-" + UUID.randomUUID());
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel("task-1855 fixture " + UUID.randomUUID());
        connection.setModelDiscovery("remote-models");
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(1L);
        return connections.saveAndFlush(connection);
    }

    private ResponseEntity<String> exchange(String path, HttpMethod method, String token, Object body) {
        return restClient.exchange(url(path), method,
                new HttpEntity<>(body, runLeaseHeaders(token)), String.class);
    }

    private HttpHeaders runLeaseHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-xh-run-lease", token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId.toString());
        return headers;
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId.toString());
        return headers;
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

    private SseFrame waitForFrame(SseStream stream,
                                  java.util.function.Predicate<SseFrame> condition, String what)
            throws InterruptedException {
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

    private int historyRows(UUID runId) {
        Integer count = jdbc.queryForObject(
                "select count(*) from chat_run_history where run_id = ?", Integer.class, runId);
        return count == null ? 0 : count;
    }

    private String historyTerminalStatus(UUID runId) {
        return jdbc.queryForObject(
                "select to_status from chat_run_history where run_id = ?", String.class, runId);
    }

    private String runStatusAtFrameArrival(UUID runId, SseStream stream) {
        assertTrue(stream.frames.stream().anyMatch(frame ->
                        "agent_principal_disabled".equals(frame.event())),
                "the lifecycle frame must exist before reading the run");
        return runs.findById(runId).orElseThrow().getStatus();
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
