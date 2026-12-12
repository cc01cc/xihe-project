package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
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
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DelegationTimeoutPropagationIntegrationTest extends AbstractIntegrationTest {
    @Autowired
    private ChatSubmissionService submissionService;
    @Autowired
    private ChatRunCancellationService cancellationService;
    @Autowired
    private ChatRunTerminalService terminalService;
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
                        new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(principalId,
                                UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(
                    new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(principalId,
                            UUID.fromString(workspaceId)));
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
    void parentRunTimeoutLeavesSpawnedChildRunInFlight() {
        ensureWorkspace();
        ParentFixture parent = spawnFixture();
        ChatSubmissionService.SpawnResult child = spawnDirect(parent);
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        childRun.setStatus("running");
        chatRunRepository.saveAndFlush(childRun);
        assertEquals(parent.parentRunId(), childRun.getWaitingOnRunId());
        ChatRunTerminalService.TerminalResult result = terminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(
                        parent.parentRunId(),
                        ChatRunRepository.ACTIVE_LEASE_STATUSES,
                        "ambiguous", "ambiguous", "AGENT_TIMEOUT",
                        "Agent request timed out after 30 seconds",
                        0, 0, ChatRunTerminalService.TerminalSource.STREAM, null));
        assertTrue(result.committed(), "the parent run must commit its timeout terminal: " + result);
        assertEquals("ambiguous", runStatus(parent.parentRunId()));
        ChatRun childAfter = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals("running", childAfter.getStatus(),
                "the parent timeout terminal must not propagate a cancel into the spawned child run "
                        + "(design D30-10: timeout does not propagate)");
        assertNull(childAfter.getTerminalAt(), "no terminal write reached the child run");
        assertEquals(parent.parentRunId(), childAfter.getWaitingOnRunId(),
                "the child's waiting link survives untouched — nothing settled or claimed it");
        assertTrue(sessionRepository.findById(UUID.fromString(child.sessionId())).isPresent(),
                "timeout never deletes or disturbs the child session");
    }
    @Test
    void explicitParentCancelStillPropagatesToSpawnedChildRun() {
        ensureWorkspace();
        ParentFixture parent = spawnFixture();
        ChatSubmissionService.SpawnResult child = spawnDirect(parent);
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        childRun.setStatus("running");
        chatRunRepository.saveAndFlush(childRun);
        ChatRunCancellationService.CancelClaim claim = cancellationService.cancelSerialized(
                parent.parentRunId(), parent.parentSessionId, userId, workspaceId, "user_request");
        assertEquals(ChatRunCancellationService.CancelOutcome.CLAIMED, claim.outcome());
        assertEquals("cancelled", runStatus(parent.parentRunId()), "the stopped root reaches terminal");
        assertEquals("cancelled", runStatus(child.runId()),
                "explicit cancel still chain-cancels the active spawn child (D30-10 contrast)");
        assertTrue(sessionRepository.findById(UUID.fromString(child.sessionId())).isPresent(),
                "cancel never deletes sessions");
    }
    private record ParentFixture(String parentSessionId, String parentRunId, String toolCallId) {}
    private ParentFixture spawnFixture() {
        Session parentSession = new Session(workspaceId, userId,
                "delegation timeout parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository,
                apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String parentRunId = saveRun(parentSession, "running");
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parentSession.getId().toString(), parentRunId, workspaceId, userId,
                toolCallId, "spawn_agent", "{\"prompt\":\"timeout\"}");
        return new ParentFixture(parentSession.getId().toString(), parentRunId, toolCallId);
    }
    private ChatSubmissionService.SpawnResult spawnDirect(ParentFixture parent) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), parent.toolCallId());
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(
                parent.parentRunId(), parent.toolCallId,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }
    private String saveRun(Session session, String status) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                runId, session.getId().toString(), userId, workspaceId,
                "delegation-timeout-run-" + runId, "delegation-timeout-hash-" + runId,
                "provider", "model", "workspace", status));
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }
    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("delegation-timeout-" + UUID.randomUUID() + "@test.com",
                "hash", "Delegation timeout test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Delegation timeout test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId,
                com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Delegation timeout principal");
        principal.setCreatedByUserId(userId);
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId,
                objectMapper.createArrayNode()));
    }
    private String runStatus(String runId) {
        return chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus();
    }
}
