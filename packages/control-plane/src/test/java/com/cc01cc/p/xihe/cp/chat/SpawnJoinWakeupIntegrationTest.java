package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.sun.net.httpserver.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2279: real PostgreSQL + terminal + wakeup + dispatch wiring for parent/child joins.
 *
 * <p>The Agent endpoint is a deterministic local SSE stub. That lets the real wakeup listener
 * drain the queue and dispatch the SAME parent Run while the test observes the outgoing
 * continuation envelope instead of mocking the dispatcher.</p>
 */
class SpawnJoinWakeupIntegrationTest extends AbstractIntegrationTest {

    @Autowired private ChatSubmissionService submissionService;
    @Autowired private ChatRunTerminalService terminalService;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private MessageRepository messageRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private UserRepository userRepository;
    @Autowired private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private McpInvocationRepository mcpInvocationRepository;
    @Autowired private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;
    @Autowired private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private RunDispatchQueue queue;
    @Autowired private ChatController controller;
    @Autowired private AgentGraphCheckpointService checkpoints;

    private String userId;
    private String workspaceId;
    private UUID principalId;
    private final List<String> fixtureRunIds = new java.util.ArrayList<>();
    private HttpServer agentServer;
    private String originalAgentUrl;
    private final AtomicReference<String> agentRequest = new AtomicReference<>();

    @BeforeEach
    void startAgentStub() throws Exception {
        agentRequest.set(null);
        originalAgentUrl = (String) ReflectionTestUtils.getField(controller, "agentUrl");
        agentServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agentServer.createContext("/chat", exchange -> {
            agentRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        agentServer.start();
        ReflectionTestUtils.setField(controller, "agentUrl",
                "http://127.0.0.1:" + agentServer.getAddress().getPort() + "/chat");
    }

    @AfterEach
    void cleanFixtures() {
        ReflectionTestUtils.setField(controller, "agentUrl", originalAgentUrl);
        if (agentServer != null) {
            agentServer.stop(0);
            agentServer = null;
        }
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
            deleteWorkspaceSessions();
        }
        if (principalId != null && workspaceId != null
                && workspaceAgentRepository.existsById(
                        new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
        userId = null;
        workspaceId = null;
        principalId = null;
    }

    @Test
    void childTerminalWritesSummaryInTheJoinRowAndWakeDispatchesIt() throws Exception {
        ParentFixture parent = fixture();
        createParentCheckpoint(parent);
        ChatSubmissionService.SpawnResult child = spawnDirect(parent);
        persistSummary(child, "child summary " + "x".repeat(4100));

        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(child.runId(), List.of("accepted"),
                        "succeeded", "success", null, null, 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null)).outcome());

        Map<String, Object> join = jdbcTemplate.queryForMap(
                "SELECT state, child_terminal_state, child_summary, child_summary_truncated, "
                        + "child_error_code FROM chat_run_child_joins WHERE child_run_id = ?",
                UUID.fromString(child.runId()));
        assertEquals("joined", join.get("state"));
        assertEquals("succeeded", join.get("child_terminal_state"));
        assertEquals(4000, ((String) join.get("child_summary")).length());
        assertEquals(true, join.get("child_summary_truncated"));
        assertNull(join.get("child_error_code"));

        JsonNode childResults = awaitRequest(parent.parentRunId()).path("continuation").path("childResults");
        assertEquals(1, childResults.size());
        assertEquals(child.runId(), childResults.get(0).path("childRunId").asText());
        assertEquals(child.sessionId(), childResults.get(0).path("childSessionId").asText());
        assertEquals(parent.toolCallId(), childResults.get(0).path("toolCallId").asText());
        assertEquals(4000, childResults.get(0).path("summary").asText().length());
        assertTrue(childResults.get(0).path("truncated").asBoolean());
        assertTrue(childResults.get(0).path("errorCode").isNull());
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(
                () -> assertEquals("succeeded", runStatus(parent.parentRunId())));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, parent.parentSessionId()), "wakeup must not create a second parent Run");
    }

    @Test
    void fanOutWakesOnlyAfterTheLastChildAndKeepsStableOrdering() throws Exception {
        ParentFixture parent = fixture();
        createParentCheckpoint(parent);
        ChatSubmissionService.SpawnResult first = spawnDirect(parent);
        ChatSubmissionService.SpawnResult second = spawnSecond(parent);
        persistSummary(first, "first child result");
        persistSummary(second, "second child result");

        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(first.runId(), List.of("accepted"),
                        "succeeded", "success", null, null, 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null)).outcome());
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, runStatus(parent.parentRunId()));
        assertNull(agentRequest.get(), "one live child must not dispatch the parent");

        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(second.runId(), List.of("accepted"),
                        "failed", "error", "RUN_BUDGET_EXHAUSTED", "budget", 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null)).outcome());

        JsonNode childResults = awaitRequest(parent.parentRunId()).path("continuation").path("childResults");
        assertEquals(2, childResults.size());
        assertEquals(first.runId(), childResults.get(0).path("childRunId").asText());
        assertEquals(second.runId(), childResults.get(1).path("childRunId").asText());
        assertEquals("succeeded", childResults.get(0).path("state").asText());
        assertEquals("failed", childResults.get(1).path("state").asText());
        assertEquals("first child result", childResults.get(0).path("summary").asText());
        assertEquals("RUN_BUDGET_EXHAUSTED", childResults.get(1).path("errorCode").asText());
    }

    @Test
    void unknownToolCallIdFailsClosedWithoutWakingTheParent() {
        ParentFixture parent = fixture();
        ChatSubmissionService.SpawnResult child = spawnDirect(parent);
        persistSummary(child, "child done");
        jdbcTemplate.update("UPDATE chat_run_child_joins SET tool_call_id = ? WHERE child_run_id = ?",
                UUID.randomUUID(), UUID.fromString(child.runId()));

        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(child.runId(), List.of("accepted"),
                        "succeeded", "success", null, null, 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null)).outcome());

        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, runStatus(parent.parentRunId()));
        assertNull(agentRequest.get(), "an invalid child result must never reach the Agent");
        assertFalse(queue.isParked(parent.parentSessionId(), parent.parentRunId()));
    }

    @Test
    void dispatchResumesTheSameParentRunAtItsOwnCheckpointWithChildResults() throws Exception {
        ParentFixture parent = fixture();
        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        parentRun.setStatus("queued");
        chatRunRepository.saveAndFlush(parentRun);

        String checkpointId = createParentCheckpoint(parent);

        SpawnJoinChildResult result = new SpawnJoinChildResult(
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "succeeded", "child result", null, false);
        ChatController.DispatchOutcome outcome = controller.dispatchSpawnJoinResume(
                new RunDispatchQueue.SpawnJoinResume(parent.parentRunId(), parent.parentSessionId(),
                        List.of(result)));
        assertTrue(outcome.dispatched(), outcome.reason());

        JsonNode body = awaitRequest(parent.parentRunId());
        assertEquals("", body.path("content").asText());
        JsonNode continuation = body.path("continuation");
        assertEquals("resume_pending", continuation.path("mode").asText());
        assertEquals(parent.parentRunId(), continuation.path("sourceRunId").asText());
        assertEquals(parent.parentRunId(), continuation.path("continuationRunId").asText());
        assertEquals(checkpointId, continuation.path("checkpointId").asText());
        assertEquals(objectMapper.valueToTree(result.toWire()), continuation.path("childResults").get(0));
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(
                () -> assertEquals("succeeded", runStatus(parent.parentRunId())));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, parent.parentSessionId()),
                "the original parent Run must be reused, never duplicated");
    }

    private JsonNode awaitRequest(String parentRunId) throws Exception {
        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            String raw = agentRequest.get();
            assertNotNull(raw, "the Agent request was not captured");
            assertEquals(parentRunId, objectMapper.readTree(raw).path("runId").asText());
        });
        return objectMapper.readTree(agentRequest.get());
    }

    private String createParentCheckpoint(ParentFixture parent) {
        AgentGraphCheckpointService.LineageView lineage = checkpoints.createLineage(
                new AgentGraphCheckpointService.LineageRequest(
                        parent.parentSessionId(), userId, workspaceId, parent.parentRunId(),
                        null, "task-2279-test"));
        String checkpointId = "checkpoint-" + UUID.randomUUID();
        checkpoints.putCheckpoint(lineage.threadId(), new AgentGraphCheckpointService.PutCheckpointRequest(
                parent.parentSessionId(), userId, workspaceId, "", checkpointId, null, "json",
                Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8)),
                Map.of("eventSequence", 0L)));
        return checkpointId;
    }

    private void persistSummary(ChatSubmissionService.SpawnResult child, String content) {
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        Message assistant = new Message(child.sessionId(), MessageRole.ASSISTANT, content);
        assistant.setRunId(child.runId());
        assistant.setBranchId(childRun.getBranchId());
        assistant = messageRepository.saveAndFlush(assistant);
        childRun.setAssistantMessageId(assistant.getId().toString());
        chatRunRepository.saveAndFlush(childRun);
    }

    private record ParentFixture(String parentSessionId, String parentRunId, String toolCallId) {
    }

    private ParentFixture fixture() {
        ensureWorkspace();
        Session parentSession = newParentSession(
                "Spawn join parent " + UUID.randomUUID().toString().substring(0, 8));
        ChatBindingTestSupport.bindNewChatConnection(
                parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String parentRunId = saveRun(parentSession, "running");
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parentSession.getId().toString(), parentRunId, workspaceId, userId,
                toolCallId, ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"join child\"}");
        return new ParentFixture(parentSession.getId().toString(), parentRunId, toolCallId);
    }

    private ChatSubmissionService.SpawnResult spawnDirect(ParentFixture parent) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), parent.toolCallId());
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(
                parent.parentRunId(), parent.toolCallId(),
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }

    private ChatSubmissionService.SpawnResult spawnSecond(ParentFixture parent) {
        String secondCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parent.parentSessionId(), parent.parentRunId(), workspaceId, userId,
                secondCallId, ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"second child\"}");
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), secondCallId);
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(
                parent.parentRunId(), secondCallId,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }

    private String saveRun(Session session, String status) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                runId, session.getId().toString(), userId, workspaceId,
                "spawn-join-submit-" + runId, "spawn-join-hash-" + runId,
                "provider", "model", "workspace", status));
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) "
                + "WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }

    private Session newParentSession(String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        tools.jackson.databind.node.ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        return session;
    }

    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("spawn-join-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn join test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn join test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn join principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId, capNode()));
    }

    private tools.jackson.databind.node.ArrayNode capNode() {
        tools.jackson.databind.node.ArrayNode cap = objectMapper.createArrayNode();
        tools.jackson.databind.node.ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", "read");
        cap.add(atom);
        return cap;
    }

    private void deleteWorkspaceSessions() {
        Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    try {
                        TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
                        return true;
                    } catch (org.springframework.dao.PessimisticLockingFailureException retry) {
                        return false;
                    }
                });
    }

    private String runStatus(String runId) {
        return chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus();
    }
}
