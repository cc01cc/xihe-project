package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2130 / task-2131: reuse lifecycle against real PostgreSQL.
 *
 * <p>The unit suites pin argument parsing and each refusal shape. This class pins the two facts
 * a mock cannot: a reused child run settles against the round that spawned it (not the Session's
 * creation provenance), and both the snapshot refusal and a reuse-target refusal leave a durable
 * {@code agent_spawn_refused} row after the business transaction rolls back.</p>
 */
class SpawnReuseLifecycleTest extends AbstractIntegrationTest {

    @Autowired private ChatSubmissionService submissionService;
    @Autowired private ChatRunTerminalService terminalService;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private McpInvocationRepository invocations;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnections;
    @Autowired private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private String userId;
    private String workspaceId;
    private UUID principalId;
    private final List<String> fixtureRunIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(invocations, jdbc, workspaceId, fixtureRunIds);
            deleteWorkspaceData();
        }
        if (principalId != null && workspaceId != null
                && workspaceAgents.existsById(
                        new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgents.deleteById(
                    new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            principals.deleteById(principalId);
        }
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbc, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            users.deleteById(UUID.fromString(userId));
        }
        userId = null;
        workspaceId = null;
        principalId = null;
        fixtureRunIds.clear();
    }

    @Test
    void continueReuseOpensASecondRunInTheSameChildAndSettlesAgainstTheCurrentRound()
            throws Exception {
        ParentFixture parent = fixture("{\"prompt\":\"round one\"}");
        ChatSubmissionService.SpawnResult first =
                spawnDirect(parent.parentRunId(), parent.toolCallId());
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalize(first.runId()).outcome());

        Session parentSession = sessions.findById(
                UUID.fromString(parent.parentSessionId())).orElseThrow();
        String secondParentRunId = saveRun(parentSession, "running");
        String secondCallId = UUID.randomUUID().toString();
        seedInvocation(parent.parentSessionId(), secondParentRunId, secondCallId,
                "{\"prompt\":\"round two\",\"targetSessionId\":\"" + first.sessionId()
                        + "\",\"contextMode\":\"continue\"}");
        ChatSubmissionService.SpawnResult second =
                spawnDirect(secondParentRunId, secondCallId);

        assertEquals(first.sessionId(), second.sessionId(),
                "continue reuse must not create a second Session");
        assertNotEquals(first.runId(), second.runId(),
                "continue reuse opens a second run in the existing child Session");
        assertEquals(2, sessionCount(), "parent + one reused child is the whole tree");

        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminalize(second.runId()).outcome(),
                "a reused child run must settle against the run that spawned this round");
        assertEquals("queued", runStatus(secondParentRunId),
                "the current parent round wakes, not the creation round");
        JsonNode terminalEvent = terminalEventPayload(second.runId());
        assertEquals(secondParentRunId, terminalEvent.path("parentRunId").asText(),
                "the durable terminal fact names the round that spawned this reused run");
        assertEquals(1, jdbc.queryForObject(
                        "SELECT count(*) FROM chat_run_child_joins WHERE child_run_id = ? "
                                + "AND state = 'joined'",
                        Integer.class, UUID.fromString(second.runId())),
                "the reused child run is settled in the fan-out projection");

        JsonNode audit = auditDetail("agent_spawn_created", second.sessionId());
        assertEquals("continue", audit.path("contextMode").asText(), audit.toString());
        assertEquals(first.sessionId(), audit.path("targetSessionId").asText(), audit.toString());
        assertTrue(audit.path("reusedSession").asBoolean(), audit.toString());
        assertEquals(0, audit.path("injectedAmount").asInt(), audit.toString());
    }

    @Test
    void snapshotContextModeFailsClosedBeforeApprovalAndKeepsTheRefusalAudit() throws Exception {
        ParentFixture parent = fixture(
                "{\"prompt\":\"snapshot\",\"contextMode\":\"snapshot\","
                        + "\"snapshotId\":\"snap-2026-12-09\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        CpApiException refused = assertThrows(CpApiException.class,
                () -> submissionService.prepareSpawnInvocation(
                        parent.parentRunId(), parent.toolCallId()));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("SPAWN_CONTEXT_MODE_UNSUPPORTED", refused.getCode());
        assertEquals(sessionsBefore, sessionCount(), "no child Session may be written");
        assertEquals(runsBefore, runCount(), "no child Run may be written");
        JsonNode audit = auditDetail("agent_spawn_refused", parent.parentRunId());
        assertEquals("context_mode_unsupported", audit.path("reason").asText(), audit.toString());
        assertEquals("snapshot", audit.path("contextMode").asText(), audit.toString());
        assertEquals("snap-2026-12-09", audit.path("snapshotId").asText(), audit.toString());
    }

    @Test
    void unresolvedRefsRollBackWithoutRowsAndKeepTheRefusalAudit() throws Exception {
        String refId = UUID.randomUUID().toString();
        ParentFixture parent = fixture("{\"prompt\":\"refs\",\"contextMode\":\"refs\","
                + "\"contextRefs\":[\"task:" + refId + "\"]}");
        ChatSubmissionService.SpawnInvocation invocation = submissionService.prepareSpawnInvocation(
                parent.parentRunId(), parent.toolCallId());
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        CpApiException refused = assertThrows(CpApiException.class,
                () -> submissionService.createSpawnFromParent(
                        parent.parentRunId(), parent.toolCallId(),
                        new ChatSubmissionService.SpawnAuthorization(
                                invocation.authorizationBody(), null, null)));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("SPAWN_CONTEXT_REFS_UNRESOLVED", refused.getCode());
        assertEquals(sessionsBefore, sessionCount(), "an unresolved refs spawn writes no Session");
        assertEquals(runsBefore, runCount(), "an unresolved refs spawn writes no Run");
        JsonNode audit = auditDetail("agent_spawn_refused", parent.parentRunId());
        assertEquals("context_refs_unresolved", audit.path("reason").asText(), audit.toString());
        assertEquals("refs", audit.path("contextMode").asText(), audit.toString());
        assertEquals("task:" + refId, audit.path("contextRefs").get(0).asText(),
                audit.toString());
        assertEquals(0, audit.path("injectedAmount").asInt(), audit.toString());
    }

    @Test
    void unknownReuseTargetKeepsARejectionAuditAfterTheSpawnTransactionRollsBack()
            throws Exception {
        String missingTarget = UUID.randomUUID().toString();
        ParentFixture parent = fixture("{\"prompt\":\"reuse\",\"targetSessionId\":\""
                + missingTarget + "\",\"contextMode\":\"continue\"}");
        ChatSubmissionService.SpawnInvocation invocation = submissionService.prepareSpawnInvocation(
                parent.parentRunId(), parent.toolCallId());
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        CpApiException refused = assertThrows(CpApiException.class,
                () -> submissionService.createSpawnFromParent(
                        parent.parentRunId(), parent.toolCallId(),
                        new ChatSubmissionService.SpawnAuthorization(
                                invocation.authorizationBody(), null, null)));

        assertEquals(HttpStatus.NOT_FOUND, refused.getStatus());
        assertEquals("SPAWN_TARGET_SESSION_NOT_FOUND", refused.getCode());
        assertEquals(sessionsBefore, sessionCount(), "a rejected reuse must not create a Session");
        assertEquals(runsBefore, runCount(), "a rejected reuse must not create a Run");
        JsonNode audit = auditDetail("agent_spawn_refused", parent.parentRunId());
        assertEquals("target_session_not_found", audit.path("reason").asText(), audit.toString());
        assertEquals(missingTarget, audit.path("targetSessionId").asText(), audit.toString());
    }

    private ChatRunTerminalService.TerminalResult terminalize(String runId) {
        return terminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                runId, List.of("accepted"), "succeeded", "success", null, null, 0, 0,
                ChatRunTerminalService.TerminalSource.STREAM, null));
    }

    private ChatSubmissionService.SpawnResult spawnDirect(String parentRunId, String toolCallId) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parentRunId, toolCallId);
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(
                parentRunId, toolCallId, new ChatSubmissionService.SpawnAuthorization(
                        invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }

    private ParentFixture fixture(String argumentsPreview) {
        ensureWorkspace();
        Session parentSession = new Session(workspaceId, userId,
                "Reuse parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        tools.jackson.databind.node.ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        parentSession.setConfigSnapshot(snapshot);
        ChatBindingTestSupport.bindNewChatConnection(
                parentSession, providerConnections, apiRequestTemplates, userId);
        sessions.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String parentRunId = saveRun(parentSession, "running");
        String toolCallId = UUID.randomUUID().toString();
        seedInvocation(parentSession.getId().toString(), parentRunId, toolCallId, argumentsPreview);
        return new ParentFixture(parentSession.getId().toString(), parentRunId, toolCallId);
    }

    private void seedInvocation(String sessionId, String runId, String toolCallId,
                                String argumentsPreview) {
        SpawnTestSupport.seedAgentInvocation(invocations, sessionId, runId, workspaceId,
                userId, toolCallId, ChatSubmissionService.SPAWN_TOOL_NAME, argumentsPreview);
    }

    private String saveRun(Session session, String status) {
        String runId = UUID.randomUUID().toString();
        chatRuns.saveAndFlush(new ChatRun(runId, session.getId().toString(), userId, workspaceId,
                "spawn-reuse-" + runId, "spawn-reuse-hash-" + runId,
                "provider", "model", "workspace", status));
        jdbc.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) "
                + "WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }

    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = users.save(new User("spawn-reuse-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn reuse test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn reuse test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn reuse principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = principals.saveAndFlush(principal);
        principalId = principal.getId();
        var cap = objectMapper.createArrayNode();
        cap.addObject().put("actionClass", "read");
        workspaceAgents.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId, cap));
        jdbc.update("""
                INSERT INTO grant_preset_bindings
                  (id, role_id, subject_type, subject_id, scope_type, scope_id,
                   granted_by, is_seed, granted_at)
                SELECT gen_random_uuid(), r.id, 'agent_principal', CAST(? AS UUID),
                       'workspace', CAST(? AS UUID), CAST(? AS UUID), true, now()
                FROM grant_presets r
                WHERE r.name = 'WS_EDITOR'
                """, principalId.toString(), workspaceId, userId);
    }

    private JsonNode auditDetail(String action, String resourceId) throws Exception {
        String detail = jdbc.queryForObject("SELECT details FROM audit_logs "
                        + "WHERE action = ? AND resource_id = ? "
                        + "ORDER BY created_at DESC LIMIT 1",
                String.class, action, resourceId);
        assertNotNull(detail, "missing durable audit row " + action + " for " + resourceId);
        return objectMapper.readTree(detail);
    }

    private JsonNode terminalEventPayload(String runId) throws Exception {
        String payload = jdbc.queryForObject("SELECT payload::text FROM trigger_events "
                        + "WHERE event_key = ?",
                String.class, "chat.run.terminal:" + runId);
        assertNotNull(payload, "missing durable terminal event for " + runId);
        return objectMapper.readTree(payload);
    }

    private String runStatus(String runId) {
        return chatRuns.findById(UUID.fromString(runId)).orElseThrow().getStatus();
    }

    private int sessionCount() {
        return jdbc.queryForObject("SELECT count(*) FROM sessions "
                + "WHERE CAST(workspace_id AS VARCHAR) = ?", Integer.class, workspaceId);
    }

    private int runCount() {
        return jdbc.queryForObject("SELECT count(*) FROM chat_runs "
                + "WHERE CAST(workspace_id AS VARCHAR) = ?", Integer.class, workspaceId);
    }

    private void deleteWorkspaceData() {
        try {
            Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                    .until(() -> {
                        try {
                            TestWorkspaceCleanup.deleteWorkspaceData(jdbc, workspaceId);
                            return true;
                        } catch (PessimisticLockingFailureException retry) {
                            return false;
                        }
                    });
        } catch (org.awaitility.core.ConditionTimeoutException timeout) {
            throw new AssertionError(
                    "workspace session cleanup did not converge under capture/lock contention",
                    timeout);
        }
    }

    private record ParentFixture(String parentSessionId, String parentRunId, String toolCallId) {
    }
}
