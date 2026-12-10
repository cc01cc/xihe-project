package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.ChatRunTerminalService;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.event.TriggerTypes.ActionKind;
import com.cc01cc.p.xihe.cp.event.TriggerTypes.EventType;
import com.cc01cc.p.xihe.cp.event.TriggerTypes.HandlerKind;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-1980 / task-1710: the terminal CAS writes the durable {@code chat.run.terminal} fact in its own
 * transaction, while the in-process {@code ChatRunTerminalizedEvent} keeps serving queue/wake
 * observers. The restart case uses a fresh worker instance after the terminal commit.
 */
@TestPropertySource(properties = {
        "cp.trigger.fanout-initial-delay-ms=600000",
        "cp.trigger.worker-initial-delay-ms=600000"
})
class TriggerChatTerminalIntegrationTest extends AbstractIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private ChatRunTerminalService terminalService;
    @Autowired private TriggerSubscriptionService subscriptions;
    @Autowired private TriggerFanoutService fanout;
    @Autowired private TriggerDeliveryStore deliveryStore;
    @Autowired private TriggerDeliveryActionService actionService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private String userId;
    private String workspaceId;
    private UUID principalId;

    @BeforeEach
    void createTenant() {
        User user = userRepository.save(new User("trigger-terminal-" + UUID.randomUUID() + "@test.com",
                "hash", "Trigger terminal integration test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Trigger terminal test", userId);
        workspaceId = workspace.getId().toString();

        AgentPrincipal principal = com.cc01cc.p.xihe.cp.support.TestAgentPrincipals
                .newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Trigger terminal test principal");
        principal.setCreatedByUserId(userId);
        ObjectNode template = objectMapper.createObjectNode();
        template.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(template);
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId,
                capabilitySnapshot()));
    }

    @Test
    void terminalCasPublishesOneDurableEventAndReplayDoesNotDuplicate() throws Exception {
        RunFixture root = createRun(createSession("terminal-event-root", null, null));

        assertTrue(terminalize(root, "succeeded", "success", null).committed());
        Map<String, Object> row = eventRow(root.run().getId().toString());
        assertEquals("chat.run.terminal", row.get("type"));
        assertEquals(workspaceId, row.get("workspace_id").toString());
        assertEquals("chat_run", row.get("source_kind"));
        assertEquals(root.run().getId().toString(), row.get("source_id"));
        assertEquals("system", row.get("actor_kind"));
        assertEquals("system", row.get("actor_id"));
        assertEquals("chat_run", row.get("subject_type"));
        assertEquals(root.run().getId().toString(), row.get("subject_id"));
        assertEquals("session", row.get("visibility"));

        JsonNode payload = objectMapper.readTree((String) row.get("payload_json"));
        assertEquals(root.run().getId().toString(), payload.path("runId").asText());
        assertEquals(root.session().getId().toString(), payload.path("sessionId").asText());
        assertEquals("succeeded", payload.path("status").asText());
        assertEquals("success", payload.path("terminalOutcome").asText());
        assertFalse(payload.has("parentRunId"), "a root run has no parentRunId");
        ChatRun persisted = chatRunRepository.findById(root.run().getId()).orElseThrow();
        assertEquals(persisted.getTerminalAt(), Instant.parse(payload.path("terminalAt").asText()));

        assertFalse(terminalize(root, "failed", "error", "PROVIDER_ERROR").committed());
        assertEquals(1, terminalEventCount(root.run().getId().toString()),
                "a replay must reuse the same event_key, not append a second fact");
    }

    @Test
    void spawnChildTerminalCarriesItsParentRunId() throws Exception {
        RunFixture parent = createRun(createSession("terminal-event-parent", null, null));
        RunFixture child = createSpawnChild(parent);

        assertTrue(terminalize(child, "succeeded", "success", null).committed());

        JsonNode payload = eventPayload(child.run().getId().toString());
        assertEquals(parent.run().getId().toString(), payload.path("parentRunId").asText(),
                "the spawn child's event must carry the session lineage");
    }

    @Test
    void terminalEventContinuesTheAutomationCausalChain() {
        RunFixture fixture = createRun(createSession("terminal-causality", null, null));
        UUID rootEventId = UUID.randomUUID();
        UUID causationEventId = UUID.randomUUID();
        ChatRun row = chatRunRepository.findById(fixture.run().getId()).orElseThrow();
        row.setTriggerContext(objectMapper.createObjectNode()
                .put("rootEventId", rootEventId.toString())
                .put("causationEventId", causationEventId.toString())
                .put("automationDepth", 2));
        chatRunRepository.saveAndFlush(row);

        assertTrue(terminalize(fixture, "succeeded", "success", null).committed());

        Map<String, Object> event = eventRow(fixture.run().getId().toString());
        assertEquals(rootEventId, event.get("root_event_id"));
        assertEquals(causationEventId, event.get("causation_event_id"));
        assertEquals(2, ((Number) event.get("automation_depth")).intValue());
    }

    @Test
    void parentAwaitingChildWakeDoesNotPublishASecondTerminalEvent() {
        RunFixture parent = createRun(createSession("awaiting-parent", null, null));
        RunFixture child = createSpawnChild(parent);
        ChatRun parentRow = chatRunRepository.findById(parent.run().getId()).orElseThrow();
        parentRow.setStatus("awaiting_child");
        parentRow.setAwaitingChildRunId(child.run().getId().toString());
        parentRow.setAwaitingChildToolCallId(UUID.randomUUID().toString());
        chatRunRepository.saveAndFlush(parentRow);

        assertTrue(terminalize(child, "succeeded", "success", null).committed());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals("queued", chatRunRepository.findById(parent.run().getId())
                        .orElseThrow().getStatus()));

        assertEquals(1, terminalEventCount(child.run().getId().toString()));
        assertEquals(0, terminalEventCount(parent.run().getId().toString()),
                "parent awaiting_child -> queued is not a terminal fact");
        assertNull(chatRunRepository.findById(parent.run().getId()).orElseThrow()
                .getAwaitingChildRunId());
    }

    @Test
    void aFreshWorkerAfterTerminalCommitCanClaimAndDeliver() {
        ObjectNode actionSpec = objectMapper.createObjectNode()
                .put("selector", "self")
                .put("title", "Run finished");
        subscriptions.create(UUID.fromString(workspaceId), "user", UUID.fromString(userId),
                EventType.CHAT_RUN_TERMINAL, objectMapper.createObjectNode(),
                HandlerKind.AUTOMATION, ActionKind.NOTIFY_HUMAN, actionSpec,
                "user", UUID.fromString(userId));
        RunFixture root = createRun(createSession("restart-claim-root", null, null));

        assertTrue(terminalize(root, "succeeded", "success", null).committed());
        UUID eventId = jdbc.queryForObject(
                "SELECT id FROM trigger_events WHERE event_key = ?",
                UUID.class, "chat.run.terminal:" + root.run().getId());
        fanout.fanOutOnce();
        assertEquals(TriggerTypes.DeliveryStatus.PENDING, deliveryStatus(eventId));

        TriggerDeliveryWorker restarted = new TriggerDeliveryWorker(
                deliveryStore, actionService, 30_000L, 20, "restart-worker-" + UUID.randomUUID());
        assertTrue(restarted.runOnce() >= 1);

        assertEquals(TriggerTypes.DeliveryStatus.SUCCEEDED, deliveryStatus(eventId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM human_notifications WHERE source_event_id = ?",
                Integer.class, eventId));
    }

    @Test
    void workspaceLessTerminalCommitsWithoutWorkspaceScopedEvent() {
        Session session = new Session(null, userId, "pure chat terminal");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        Session saved = sessionRepository.saveAndFlush(session);
        RunFixture root = createRun(saved, null);

        assertTrue(terminalize(root, "succeeded", "success", null).committed());

        assertEquals("succeeded", chatRunRepository.findById(root.run().getId())
                .orElseThrow().getStatus());
        assertEquals(0, terminalEventCount(root.run().getId().toString()),
                "there is no workspace tenant to publish a trigger fact into");
    }

    private RunFixture createRun(Session session) {
        return createRun(session, workspaceId);
    }

    private RunFixture createRun(Session session, String runWorkspaceId) {
        String runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, session.getId().toString(), userId, runWorkspaceId,
                "trigger-terminal-" + runId, "hash-" + runId,
                "provider", "model", "workspace", "running");
        return new RunFixture(session, chatRunRepository.saveAndFlush(run));
    }

    private RunFixture createSpawnChild(RunFixture parent) {
        Session childSession = createSession("terminal-event-child", Session.KIND_SPAWN, parent);
        RunFixture child = createRun(childSession);
        ChatRun childRow = chatRunRepository.findById(child.run().getId()).orElseThrow();
        childRow.setWaitingOnRunId(parent.run().getId().toString());
        childRow.setWaitingToolCallId(UUID.randomUUID().toString());
        chatRunRepository.saveAndFlush(childRow);
        return child;
    }

    private Session createSession(String title, String kind, RunFixture parent) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        if (kind != null) {
            session.setKind(kind);
            session.setSpawnedFromSessionId(parent.session().getId());
            session.setSpawnedFromRunId(parent.run().getId());
            session.setSpawnedAt(Instant.now());
        }
        Session saved = sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        return saved;
    }

    private ChatRunTerminalService.TerminalResult terminalize(RunFixture run, String status,
                                                              String outcome, String errorCode) {
        String detail = errorCode == null ? null : "trigger terminal test error";
        return terminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                run.run().getId().toString(), List.of(run.run().getStatus()), status, outcome,
                errorCode, detail, run.run().getTokenCount(), run.run().getAssistantChars(),
                ChatRunTerminalService.TerminalSource.STREAM, List.of()));
    }

    private Map<String, Object> eventRow(String runId) {
        return jdbc.queryForMap("""
                SELECT event_key, type, workspace_id, source_kind, source_id, actor_kind, actor_id,
                       subject_type, subject_id, visibility, occurred_at,
                       payload::text AS payload_json, causation_event_id, root_event_id,
                       automation_depth
                FROM trigger_events
                WHERE event_key = ?
                """, "chat.run.terminal:" + runId);
    }

    private JsonNode eventPayload(String runId) throws Exception {
        return objectMapper.readTree((String) eventRow(runId).get("payload_json"));
    }

    private int terminalEventCount(String runId) {
        return jdbc.queryForObject("SELECT count(*) FROM trigger_events WHERE event_key = ?",
                Integer.class, "chat.run.terminal:" + runId);
    }

    private TriggerTypes.DeliveryStatus deliveryStatus(UUID eventId) {
        return TriggerTypes.DeliveryStatus.valueOf(jdbc.queryForObject(
                "SELECT status FROM trigger_deliveries WHERE event_id = ?",
                String.class, eventId).toUpperCase());
    }

    private ArrayNode capabilitySnapshot() {
        ArrayNode caps = objectMapper.createArrayNode();
        ObjectNode read = objectMapper.createObjectNode();
        read.put("actionClass", "read");
        caps.add(read);
        return caps;
    }

    private record RunFixture(Session session, ChatRun run) {}
}
