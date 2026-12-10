package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import org.awaitility.Awaitility;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1985: real PostgreSQL failure and cleanup acceptance for Agent lifecycle disable.
 *
 * <p>No lifecycle writer is mocked here. The run row is seeded as an already in-flight run — the
 * one condition the task allows repository seeding for — and then disable goes through the public
 * HTTP route. Everything asserted afterwards is read back from the migrated schema.</p>
 *
 * <p>The cancellation-failure fixture is a run already holding the durable {@code cancelling}
 * claim. The second disable-path cancellation is {@code ALREADY_CANCELLING} and writes no terminal
 * row. Disable must still report the run in {@code cancellationFailures}, write the failure audit,
 * and leave the row non-terminal rather than pretending the cancellation succeeded.</p>
 */
class AgentLifecycleFailurePathPgTest extends AbstractIntegrationTest {

    private static final Duration SSE_TIMEOUT = Duration.ofSeconds(10);

    @Autowired private WorkspaceFixture workspaces;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private SessionRepository sessions;
    @Autowired private ChatRunRepository runs;
    @Autowired private AgentRunTokenService runTokens;
    @Autowired private ProviderConnectionRepository connections;
    @Autowired private AgentTemplateService agentTemplates;
    @Autowired private AgentPrincipalService agentPrincipals;
    @Autowired private ApiRequestTemplateService requestTemplates;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ScheduledTaskRepository scheduledTasks;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AgentAvailabilityGuard agentAvailabilityGuard;

    private String ownerToken;
    private UUID ownerId;
    private UUID workspaceId;
    private UUID agentId;
    private UUID sessionId;
    private UUID participantId;
    private final List<SseStream> openStreams = new CopyOnWriteArrayList<>();

    @AfterEach
    void clearTenant() {
        openStreams.forEach(SseStream::close);
        openStreams.clear();
        com.cc01cc.p.xihe.cp.config.TenantContext.clear();
    }

    @Test
    void disableReportsCancellationFailureAndWritesFailureAuditInsteadOfClaimingSuccess()
            throws Exception {
        fixture("failure");
        // A run already holding the durable cancelling claim cannot be terminalized by a second
        // disable-path cancellation: the real service returns ALREADY_CANCELLING without a
        // terminal write. The token is still revoked, and the row must be reported as unfinished.
        ChatRun run = newCancellingRun("failure-run");
        var token = issue(run);
        assertEquals(AgentRunTokenService.Status.VALID, runTokens.verify(token.token()).status());
        SseStream stream = openSse("lifecycle-failure");

        ResponseEntity<Map> disabled = restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/disable"), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(), String.valueOf(disabled.getBody()));
        SseFrame lifecycleFrame = waitForFrame(stream, frame ->
                "agent_principal_disabled".equals(frame.event())
                        && frame.data().contains("\"principalId\":\"" + agentId + "\""));
        assertTrue(lifecycleFrame.data().contains(
                        "\"cancellationFailures\":[\"" + run.getId() + "\"]"),
                "failure frame must name the run that did not reach a terminal state: "
                        + lifecycleFrame.data());

        // Durable revocation is the lifecycle guarantee; it is not a claim that the run row is
        // terminal. The row must stay non-terminal when the real cancellation path cannot settle it.
        assertEquals(AgentRunTokenService.Status.REVOKED, runTokens.verify(token.token()).status(),
                "disable must revoke the run credential even when cancellation fails");
        ChatRun after = runs.findById(run.getId()).orElseThrow();
        assertEquals("cancelling", after.getStatus(),
                "an already-cancelling run is not terminalized by a second disable-path attempt");
        assertNull(after.getTerminalAt(),
                "no fabricated terminal timestamp is allowed on a failed cancellation");

        Map<String, Object> failureAudit = jdbc.queryForMap(
                "select details from audit_logs where action = 'agent_principal_cancel_failed'"
                        + " and resource_id = ? and details like ?",
                agentId.toString(), "%" + run.getId() + "%");
        assertNotNull(failureAudit.get("details"));
        String details = String.valueOf(failureAudit.get("details"));
        assertTrue(details.contains("\"runIds\":[" + "\"" + run.getId() + "\"" + "]"),
                "failure audit names the failed run: " + details);

        // The failure audit and the lifecycle frame share the same failure list. The frame itself
        // is covered by AgentDisabledChatAdmissionPgHttpTest; this test pins the durable record.
        assertTrue(details.contains("\"cancellationFailures\":1"),
                "failure audit records the count: " + details);
    }

    @Test
    void disableCancelsScheduledFiringAndMissedRowsAndPendingTriggerDeliveries() throws Exception {
        fixture("cleanup");
        List<UUID> scheduledIds = seedScheduledRows();
        UUID triggerDelivery = seedPendingWakeDelivery();

        ResponseEntity<Map> disabled = restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/disable"), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(), String.valueOf(disabled.getBody()));

        for (UUID scheduledId : scheduledIds) {
            String status = jdbc.queryForObject(
                    "select status from scheduled_tasks where id = ?", String.class, scheduledId);
            assertEquals("cancelled", status,
                    "scheduled/firing/missed row must be cancelled");
            Boolean enabled = jdbc.queryForObject(
                    "select enabled from scheduled_tasks where id = ?", Boolean.class, scheduledId);
            assertEquals(Boolean.FALSE, enabled, "a cancelled scheduled row must be disabled");
            String reason = jdbc.queryForObject(
                    "select cancel_reason from scheduled_tasks where id = ?", String.class, scheduledId);
            // A session_wakeup row is first cancelled by the participant projection
            // (WakeScheduleProjectionService), then the agent-created sweep cancels it. Both are
            // valid; the row must be cancelled and disabled either way.
            assertTrue(List.of("agent_disabled", "participant_disabled").contains(reason),
                    "scheduled row carries a lifecycle cancel reason: " + reason);
        }

        String deliveryStatus = jdbc.queryForObject(
                "select status from trigger_deliveries where id = ?", String.class, triggerDelivery);
        assertEquals("cancelled", deliveryStatus,
                "a queued wake must not survive disable");
        String deliveryError = jdbc.queryForObject(
                "select last_error from trigger_deliveries where id = ?", String.class, triggerDelivery);
        assertEquals("agent_disabled", deliveryError);
    }

    @Test
    void enableDoesNotResurrectOldScheduledWakeOrRunAndNewAdmissionRunsTheGuard() throws Exception {
        fixture("enable");
        UUID scheduledId = seedScheduledRows().get(0);
        UUID deliveryId = seedPendingWakeDelivery();
        ChatRun run = newRunningRun("enable-run");

        assertEquals(HttpStatus.NO_CONTENT, disable().getStatusCode());
        assertEquals("cancelled", jdbc.queryForObject(
                "select status from scheduled_tasks where id = ?", String.class, scheduledId));
        assertEquals("cancelled", jdbc.queryForObject(
                "select status from trigger_deliveries where id = ?", String.class, deliveryId));
        assertEquals("cancelled", runs.findById(run.getId()).orElseThrow().getStatus(),
                "disable cancels the live run before enable is called");

        assertEquals(HttpStatus.NO_CONTENT, enable().getStatusCode());
        assertEquals("cancelled", jdbc.queryForObject(
                "select status from scheduled_tasks where id = ?", String.class, scheduledId),
                "enable restores admission only; it does not re-arm a cancelled wake");
        assertEquals("cancelled", jdbc.queryForObject(
                "select status from trigger_deliveries where id = ?", String.class, deliveryId),
                "enable does not revive a cancelled trigger delivery");
        assertEquals("cancelled", runs.findById(run.getId()).orElseThrow().getStatus(),
                "enable never rewrites the old run row");

        // A new admission after enable is governed by AgentAvailabilityGuard. The principal is
        // active again, so the guard returns the principal; the actual chat run path is covered by
        // task-1984. This assertion pins that enable restored the guard's source fact.
        assertNotNull(agentAvailabilityGuard.requireActive(agentId));
    }

    private ResponseEntity<Map> disable() {
        return lifecycle("disable");
    }

    private ResponseEntity<Map> enable() {
        return lifecycle("enable");
    }

    private ResponseEntity<Map> lifecycle(String action) {
        return restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/" + action), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
    }

    private void fixture(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest("lifecycle-" + label + "-" + unique + "@test.com",
                        TestDataFactory.PASSWORD, "Lifecycle " + label, "lf" + unique),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        ownerToken = registered.getBody().getAccessToken();
        ownerId = UUID.fromString(registered.getBody().getUser().getId());
        Workspace workspace = workspaces.createOwnedWorkspace("task-1985 " + label, ownerId.toString());
        workspaceId = workspace.getId();
        workspaces.bindWorkspaceRole(workspaceId.toString(), ownerId.toString(), WorkspaceRole.OWNER);

        JsonNode template = agentTemplates.resolveForCreation(ownerId.toString(),
                workspaceId.toString(), null).snapshot();
        AgentPrincipal agent = agentPrincipals.createPrincipal(ownerId.toString(),
                "LifecycleAgent" + label + unique, null, template);
        agentId = agent.getId();
        workspaceAgents.saveAndFlush(new WorkspaceAgent(agentId.toString(), workspaceId.toString(),
                agent.getTemplateSnapshot().get("permissions").deepCopy()));

        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                connections, "USER", ownerId.toString(), "task-1985-" + UUID.randomUUID());
        connection.setMaxInflight(null);
        ProviderConnection saved = connections.saveAndFlush(connection);

        Session session = new Session(workspaceId.toString(), ownerId.toString(), label + " session");
        session.setId(UUID.randomUUID());
        ChatBindingTestSupport.bind(session, saved, requestTemplates);
        Session persisted = sessions.saveAndFlush(session);
        sessionId = persisted.getId();
        bindPrimaryParticipant(sessionId.toString(), agentId.toString());
        branchPathService.ensureRootBranchId(sessionId.toString());
        participantId = participantIdForSession();
    }

    private ChatRun newCancellingRun(String key) {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), sessionId.toString(), ownerId.toString(),
                workspaceId.toString(), key + "-" + runId, "0".repeat(64), "deepseek",
                "deepseek-chat", "none", "cancelling");
        run.setAgentPrincipalId(agentId);
        return runs.saveAndFlush(run);
    }

    private ChatRun newRunningRun(String key) {
        ChatRun run = newCancellingRun(key);
        run.setStatus("running");
        return runs.saveAndFlush(run);
    }

    private AgentRunTokenService.IssuedToken issue(ChatRun run) {
        return runTokens.issue(run.getId(), sessionId, workspaceId, agentId,
                AgentRunTokenService.ISSUER_DISPATCH);
    }

    private List<UUID> seedScheduledRows() {
        List<String> statuses = List.of("scheduled", "firing", "missed");
        return statuses.stream().map(status -> {
            ScheduledTask task = ScheduledTask.create();
            task.setWorkspaceId(workspaceId);
            task.setUserId(ownerId);
            task.setAgentPrincipalId(agentId);
            task.setTriggerKind(ScheduledTask.TRIGGER_INTERVAL);
            task.setIntervalSeconds(60);
            task.setTimezone("UTC");
            task.setTargetKind(ScheduledTask.TARGET_PARTICIPANT_WAKE);
            task.setTargetSessionId(sessionId);
            task.setPayload(objectMapper.createObjectNode()
                    .put("participantId", participantId.toString()));
            task.setStatus(status);
            task.setEnabled(true);
            task.setNextFireAt(java.time.Instant.now());
            task.setOrigin(ScheduledTask.ORIGIN_SYSTEM);
            return scheduledTasks.saveAndFlush(task).getId();
        }).toList();
    }

    private UUID seedPendingWakeDelivery() {
        UUID eventId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();
        UUID participant = participantId;
        jdbc.update("""
                INSERT INTO trigger_events (id, event_key, type, workspace_id, source_kind, source_id,
                    actor_kind, actor_id, subject_type, subject_id, visibility, occurred_at, payload)
                VALUES (?, ?, 'schedule.due', ?, 'schedule', ?, 'system', ?, 'schedule', ?,
                    'workspace', NOW(), '{}'::jsonb)
                """, eventId, "task-1985:" + eventId, workspaceId, agentId.toString(),
                agentId.toString(), agentId.toString());
        jdbc.update("""
                INSERT INTO trigger_subscriptions (id, workspace_id, owner_principal_kind,
                    owner_principal_id, event_type, filter_json, handler_kind, action_kind,
                    action_spec, created_by_principal_kind, created_by_principal_id)
                VALUES (?, ?, 'agent', ?, 'schedule.due', '{}'::jsonb, 'automation', 'wake_agent',
                    jsonb_build_object('participantId', ?::text), 'agent', ?)
                """, subscriptionId, workspaceId, agentId, participant.toString(), agentId);
        jdbc.update("""
                INSERT INTO trigger_deliveries (id, event_id, subscription_id, handler_kind,
                    action_kind, status, next_attempt_at)
                VALUES (?, ?, ?, 'automation', 'wake_agent', 'pending', NOW())
                """, deliveryId, eventId, subscriptionId);
        return deliveryId;
    }

    private UUID participantIdForSession() {
        return UUID.fromString(jdbc.queryForObject(
                "select CAST(id AS VARCHAR) from session_participants where CAST(session_id AS VARCHAR) = ?"
                        + " and role = 'MEMBER'", String.class, sessionId.toString()));
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId.toString());
        return headers;
    }

    private SseStream openSse(String connectionId) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                url("/api/v1/events?sessionId=" + sessionId + "&connectionId=" + connectionId))
                .toURL().openConnection();
        connection.setRequestProperty("Authorization", "Bearer " + ownerToken);
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.setRequestProperty("X-XH-SSE-Connection-Id", connectionId);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout((int) SSE_TIMEOUT.toMillis());
        SseStream stream = new SseStream(connection);
        openStreams.add(stream);
        Thread.ofPlatform().name("agent-lifecycle-sse-" + connectionId)
                .start(stream::readFrames);
        waitForFrame(stream, frame -> frame.data().contains("\"type\":\"connected\""));
        return stream;
    }

    private SseFrame waitForFrame(SseStream stream, Predicate<SseFrame> condition) {
        return Awaitility.await().atMost(SSE_TIMEOUT).until(() -> {
            if (stream.readFailure != null) {
                throw new IllegalStateException("SSE reader failed", stream.readFailure);
            }
            Optional<SseFrame> match = stream.frames.stream().filter(condition).findFirst();
            return match.orElse(null);
        }, frame -> frame != null);
    }

    private record SseFrame(String event, String data, Instant receivedAt) {
    }

    private static final class SseStream {
        private final HttpURLConnection connection;
        private final List<SseFrame> frames = new CopyOnWriteArrayList<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile IOException readFailure;

        private SseStream(HttpURLConnection connection) {
            this.connection = connection;
        }

        private void readFrames() {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String event = null;
                StringBuilder data = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        event = line.substring("event:".length()).trim();
                    } else if (line.startsWith("data:")) {
                        if (!data.isEmpty()) {
                            data.append('\n');
                        }
                        data.append(line.substring("data:".length()).trim());
                    } else if (line.isEmpty()) {
                        if (!data.isEmpty()) {
                            frames.add(new SseFrame(event, data.toString(), Instant.now()));
                        }
                        event = null;
                        data.setLength(0);
                    }
                }
            } catch (IOException exception) {
                if (!closed.get()) {
                    readFailure = exception;
                }
            }
        }

        private void close() {
            closed.set(true);
            connection.disconnect();
        }
    }
}
