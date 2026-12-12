package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DelegationBudgetSpawnIntegrationTest extends AbstractIntegrationTest {
    @Autowired
    private ChatSubmissionService submissionService;
    @Autowired
    private AgentSpawnExecutionService spawnService;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private ChatRunRepository chatRunRepository;
    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired
    private McpInvocationRepository mcpInvocationRepository;
    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;
    @Autowired
    private ApiRequestTemplateService apiRequestTemplates;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ApprovalService approvalService;
    @Autowired
    private ChatApprovalRepository approvalRepository;
    @Autowired
    private PolicyRevision policyRevision;
    private String userId;
    private String workspaceId;
    private UUID principalId;
    private final java.util.List<String> fixtureRunIds = new java.util.ArrayList<>();
    @AfterEach
    void cleanFixtures() {
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
            jdbcTemplate.update("DELETE FROM context_events WHERE session_id IN "
                    + "(SELECT id FROM sessions WHERE CAST(workspace_id AS VARCHAR) = ?)", workspaceId);
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
        }
        if (principalId != null && workspaceId != null
                && workspaceAgentRepository.existsById(
                        new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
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
    void replayOfTheSameToolCallWinsEvenWhenTheBudgetIsFull() {
        limitTo("{\"maxCount\":1,\"maxDepth\":3}");
        ParentFixture parent = fixture();
        ChatSubmissionService.SpawnResult first = spawnDirect(parent);
        assertTrue(sessionCount() >= 2, "the first spawn commits its child Session");
        ChatSubmissionService.SpawnResult replay = spawnDirect(parent);
        assertEquals(first.runId(), replay.runId(), "a retry must replay the existing child run");
        assertEquals(first.sessionId(), replay.sessionId(), "and the existing child session");
    }
    @Test
    void aBudgetRefusalDoesNotConsumeTheOneShotApproval() {
        limitTo("{\"maxCount\":1,\"maxDepth\":3}");
        ParentFixture parent = fixture();
        ParentFixture slotFiller = fixtureFrom(parent.parentSessionId(), "{\"prompt\":\"slot filler\"}");
        spawnDirect(slotFiller);
        String firstToolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parent.parentSessionId(), parent.parentRunId(), workspaceId, userId,
                firstToolCallId, "spawn_agent", "{\"prompt\":\"approval\"}");
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), firstToolCallId);
        UUID grantId = oneShotSpawnGrant(parent, invocation.authorizationBody());
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        DelegationRefusedException refused = assertThrows(DelegationRefusedException.class,
                () -> spawnService.execute(invocation,
                        new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(),
                                grantId.toString(), null)));
        assertEquals("DELEGATION_LIMIT_EXCEEDED", refused.getCode());
        assertTrue(refused.auditDetail().contains("\"reason\":\"count_exceeded\""),
                refused.auditDetail());
        assertEquals(sessionsBefore, sessionCount(), "a refusal creates no child Session");
        assertEquals(runsBefore, runCount(), "a refusal creates no child ChatRun");
        assertNull(grantConsumedAt(grantId),
                "the budget gate is BEFORE consumeApprovedGrant: a refusal must never burn the grant");
        assertTrue(approvalService.consumeApprovedGrant(grantId.toString(), userId, workspaceId,
                        parent.parentSessionId(), ChatSubmissionService.SPAWN_TOOL_NAME,
                        invocation.authorizationBody()),
                "the refused attempt left the one-shot grant untouched and still usable");
    }
    @Test
    void refusedSpawnWritesNothingButOneDurableAuditRow() {
        limitTo("{\"maxCount\":1,\"maxDepth\":3}");
        ParentFixture parent = fixture();
        ParentFixture slotFiller = fixtureFrom(parent.parentSessionId(), "{\"prompt\":\"slot filler\"}");
        spawnDirect(slotFiller);
        String firstToolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parent.parentSessionId(), parent.parentRunId(), workspaceId, userId,
                firstToolCallId, "spawn_agent", "{\"prompt\":\"refused\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int refusedAuditsBefore = refusedAuditCount();
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), firstToolCallId);
        DelegationRefusedException refused = assertThrows(DelegationRefusedException.class,
                () -> spawnService.execute(invocation,
                        new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null)));
        assertEquals("DELEGATION_LIMIT_EXCEEDED", refused.getCode());
        assertTrue(refused.auditDetail().contains("\"reason\":\"count_exceeded\""), refused.auditDetail());
        assertEquals(sessionsBefore, sessionCount(), "a refusal creates no child Session");
        assertEquals(runsBefore, runCount(), "a refusal creates no child ChatRun");
        assertEquals(refusedAuditsBefore + 1, refusedAuditCount(),
                "exactly one agent_spawn_refused row must survive the rolled-back business transaction");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE idempotency_key = ?", Integer.class, firstToolCallId),
                "no run may survive for the refused tool call");
        String detail = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'agent_spawn_refused' "
                        + "ORDER BY created_at DESC LIMIT 1", String.class);
        assertTrue(detail.contains("count_exceeded"), "the audit names the reason: " + detail);
        assertTrue(!detail.contains("refused\""), "the audit must not carry the prompt: " + detail);
    }
    @Test
    void aRefusalDoesNotPoisonTheNextSpawnTransaction() {
        limitTo("{\"maxDepth\":1}");
        ParentFixture parent = fixture();
        ChatSubmissionService.SpawnResult child = spawnDirect(parent);
        ParentFixture grandChild = fixtureFrom(child.sessionId(), "{\"prompt\":\"too deep\"}");
        int runsBefore = runCount();
        ChatSubmissionService.SpawnInvocation refusedInvocation =
                submissionService.prepareSpawnInvocation(grandChild.parentRunId(), grandChild.toolCallId());
        assertThrows(DelegationRefusedException.class,
                () -> spawnService.execute(refusedInvocation,
                        new ChatSubmissionService.SpawnAuthorization(
                                refusedInvocation.authorizationBody(), null, null)));
        assertEquals(runsBefore, runCount(), "the refused attempt left no run behind");
        limitTo("{\"maxDepth\":3}");
        ChatSubmissionService.SpawnResult allowed = spawnDirect(grandChild);
        assertEquals(runsBefore + 1, runCount(), "the follow-up spawn commits normally");
        ChatRun committed = chatRunRepository.findById(UUID.fromString(allowed.runId())).orElseThrow();
        assertEquals(grandChild.parentRunId(), committed.getWaitingOnRunId());
    }
    @Test
    void anUndeclaredNonTerminalRunStillFailsLoudBeforeCleanup() {
        ensureWorkspace();
        Session straySession = new Session(workspaceId, userId,
                "Spawn settle scope stray " + UUID.randomUUID().toString().substring(0, 8));
        straySession.setId(UUID.randomUUID());
        straySession.setConfigSnapshot(objectMapper.createObjectNode());
        sessionRepository.saveAndFlush(straySession);
        String strayRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                strayRunId, straySession.getId().toString(), userId, workspaceId,
                "spawn-settle-scope-submit-" + strayRunId, "spawn-settle-scope-hash-" + strayRunId,
                "provider", "model", "workspace", "running"));
        AssertionError error = assertThrows(AssertionError.class,
                () -> SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId,
                        java.util.List.copyOf(fixtureRunIds)),
                "an undeclared non-terminal run must still fail the cleanup gate loudly");
        assertTrue(error.getMessage().contains(strayRunId),
                "the fail-loud message must name the undeclared run, got: " + error.getMessage());
        jdbcTemplate.update("UPDATE chat_runs SET status = 'failed' WHERE id = CAST(? AS UUID)", strayRunId);
    }
    private record ParentFixture(String parentSessionId, String parentRunId, String toolCallId) {}
    private void limitTo(String policyJson) {
        ensureWorkspace();
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId).orElseThrow();
        try {
            principal.setDelegationPolicy(objectMapper.readTree(policyJson));
        } catch (Exception error) {
            throw new AssertionError("bad policy fixture: " + policyJson, error);
        }
        agentPrincipalRepository.saveAndFlush(principal);
    }
    private ParentFixture fixture() {
        ensureWorkspace();
        Session parentSession = new Session(workspaceId, userId,
                "Delegation budget parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository,
                apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String parentRunId = saveRun(parentSession);
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parentSession.getId().toString(), parentRunId, workspaceId, userId,
                toolCallId, "spawn_agent", "{\"prompt\":\"budget\"}");
        return new ParentFixture(parentSession.getId().toString(), parentRunId, toolCallId);
    }
    private ParentFixture fixtureFrom(String sessionId, String argumentsPreview) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        String parentRunId = saveRun(session);
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, sessionId, parentRunId,
                workspaceId, userId, toolCallId, "spawn_agent", argumentsPreview);
        return new ParentFixture(sessionId, parentRunId, toolCallId);
    }
    private ChatSubmissionService.SpawnResult spawnDirect(ParentFixture parent) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), parent.toolCallId());
        return spawnService.execute(invocation,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
    }
    private UUID oneShotSpawnGrant(ParentFixture parent, String authorizationBody) {
        UUID grantId = UUID.randomUUID();
        var details = objectMapper.createObjectNode();
        details.put("tool", ChatSubmissionService.SPAWN_TOOL_NAME);
        try {
            var body = objectMapper.readTree(authorizationBody);
            details.set("arguments", body.path("params").path("arguments").deepCopy());
        } catch (Exception error) {
            throw new AssertionError("bad grant fixture body", error);
        }
        ChatApproval approval = new ChatApproval(grantId.toString(), parent.parentRunId(),
                parent.parentSessionId(), userId, workspaceId, ChatSubmissionService.SPAWN_TOOL_NAME,
                "Execute " + ChatSubmissionService.SPAWN_TOOL_NAME, details.toString(), "approved",
                Instant.now().plusSeconds(300));
        approval.setApproved(true);
        approval.setDecisionKind("once");
        approval.setReuseScope("once");
        approval.setModeAtGrant("manual");
        approval.setPolicyRevision(policyRevision.current());
        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId)).orElseThrow();
        approval.setSandboxGeneration(workspace.getGeneration() == null ? 0 : workspace.getGeneration());
        approvalRepository.saveAndFlush(approval);
        return grantId;
    }
    private Timestamp grantConsumedAt(UUID grantId) {
        return jdbcTemplate.queryForObject(
                "SELECT grant_consumed_at FROM approval_requests WHERE request_id = ?",
                Timestamp.class, grantId);
    }
    private String saveRun(Session session) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                runId, session.getId().toString(), userId, workspaceId,
                "delegation-budget-submit-" + runId, "delegation-budget-hash-" + runId,
                "provider", "model", "workspace", "running"));
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }
    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("delegation-budget-" + UUID.randomUUID() + "@test.com",
                "hash", "Delegation budget test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Delegation budget test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Delegation budget principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(user.getId());
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId, capNode()));
    }
    private tools.jackson.databind.node.ArrayNode capNode() {
        var cap = objectMapper.createArrayNode();
        var atom = objectMapper.createObjectNode();
        atom.put("actionClass", "read");
        cap.add(atom);
        return cap;
    }
    private int sessionCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sessions WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }
    private int runCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }
    private int refusedAuditCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_refused'", Integer.class);
    }
}
