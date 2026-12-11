package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

class AgentSpawnPrincipalContractTest extends AbstractIntegrationTest {

    private static final String RUN_LEASE_HEADER = "x-xh-run-lease";

    @Autowired
    private com.cc01cc.p.xihe.cp.config.ConfigService configService;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    private com.cc01cc.p.xihe.cp.chat.service.SessionGrantService sessionGrants;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceRootRepository workspaceRootRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private ApprovalService approvalService;

    @Autowired
    private AgentSpawnExecutionService executionService;

    @Autowired
    private ChatApprovalRepository chatApprovalRepository;

    @Autowired
    private McpProxyController mcpProxyController;

    @Autowired
    private com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository mcpInvocationRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;

    @MockitoSpyBean
    private ChatController chatController;

    @MockitoBean
    private ApprovalAgentClient approvalAgentClient;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String userId;
    private String workspaceId;
    private UUID principalId;

    /**
     * task-97: the chat runs this fixture created (parent runs are inserted {@code running} on
     * purpose and one test even walks one to {@code completed}, which is not terminal). They are the
     * explicitly declared wait scope handed to the cleanup gate; a non-terminal run outside this list
     * still fails the gate loudly.
     */
    private final java.util.List<String> fixtureRunIds = new java.util.ArrayList<>();
    private final List<UUID> restrictedPrincipalIds = new java.util.ArrayList<>();
    private final List<UUID> additionalWorkspaceIds = new java.util.ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        for (UUID additionalWorkspaceId : additionalWorkspaceIds) {
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, additionalWorkspaceId.toString());
        }
        if (workspaceId != null) {
            // Child-first fixed order (PLAN-0710): MCP invocations before the session cascade, and
            // the utility deletes chat_runs -> sessions with a 40P01 deadlock retry.
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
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
        for (UUID restrictedPrincipalId : restrictedPrincipalIds) {
            WorkspaceAgentId bindingId = new WorkspaceAgentId(restrictedPrincipalId, UUID.fromString(workspaceId));
            if (workspaceAgentRepository.existsById(bindingId)) {
                workspaceAgentRepository.deleteById(bindingId);
            }
            agentPrincipalRepository.deleteById(restrictedPrincipalId);
        }
        restrictedPrincipalIds.clear();
        for (UUID additionalWorkspaceId : additionalWorkspaceIds) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, additionalWorkspaceId);
        }
        additionalWorkspaceIds.clear();
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
    }

    @BeforeEach
    void readErrorResponsesInsteadOfThrowing() {
        restClient.setFailOnServerErrorsOnly();
    }

    @Test
    void spawnRouteDerivesIdentityFromDurableParentAndCreatesChildInOneTransaction() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"build the widget\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int grantsBefore = grantCount();
        doAnswer(invocation -> {
            String dispatchedRunId = invocation.getArgument(0);
            ChatRun committedChild = chatRunRepository.findById(UUID.fromString(dispatchedRunId)).orElseThrow();
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(id AS VARCHAR) = ? "
                            + "AND waiting_on_run_id IS NOT NULL AND waiting_tool_call_id IS NOT NULL",
                    Integer.class, dispatchedRunId), "dispatch must observe the committed parent waiting link");
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created' AND resource_id = ?",
                    Integer.class, committedChild.getSessionId()), "dispatch must observe the committed audit row");
            return ChatController.DispatchOutcome.ok();
        }).when(chatController).dispatchSpawnRunDetailed(anyString());

        ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        assertEquals(workspaceId, body.get("workspaceId"));
        assertEquals(principalId.toString(), body.get("principalId"));

        Session child = sessionRepository
                .findById(UUID.fromString((String) body.get("sessionId"))).orElseThrow();
        assertEquals(Session.KIND_SPAWN, child.getKind());
        assertEquals(parent.parentSessionId, child.getSpawnedFromSessionId().toString());
        assertEquals(parent.parentRunId, child.getSpawnedFromRunId().toString());
        assertNotNull(child.getSpawnedAt());
        assertEquals(principalId,
                sessionParticipantRepository.defaultToPrincipalId(child.getId()).orElse(null),
                "PLAN-0689 A7: the spawn child's identity is its PRIMARY participant");
        // task-1373: sessions.agent_permissions_snapshot is gone (V193) — the child's cap is resolved
        // live from its own principal + binding, so there is no per-session copy left to compare.
        Session parentSession = sessionRepository
                .findById(UUID.fromString(parent.parentSessionId)).orElseThrow();
        assertEquals(parentSession.getTitle(), child.getTitle());

        ChatRun spawnRun = chatRunRepository
                .findById(UUID.fromString((String) body.get("runId"))).orElseThrow();
        // task-97: the spawn route created this child run for the fixture parent and nothing here
        // drives it to a terminal state, so the fixture declares it as deliberately unsettled.
        fixtureRunIds.add(spawnRun.getId().toString());
        assertEquals(ChatRun.ORIGIN_SPAWN, spawnRun.getOrigin());
        assertEquals(child.getId().toString(), spawnRun.getSessionId());
        assertEquals(workspaceId, spawnRun.getWorkspaceId());
        // PLAN-0464 T1.1/T2.1: the spawn idempotency key is the canonical tool call
        // id, the child run has no operation root, and the waiting link lives here.
        assertEquals(parent.toolCallId, spawnRun.getIdempotencyKey());
        assertEquals(parent.parentRunId, spawnRun.getWaitingOnRunId());
        assertEquals(parent.toolCallId, spawnRun.getWaitingToolCallId());

        List<Message> childMessages = messageRepository
                .findBySessionIdOrderByCreatedAtAsc(child.getId().toString());
        assertEquals(1, childMessages.size());
        assertEquals("build the widget", childMessages.get(0).getContent());

        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parent.parentRunId)).orElseThrow();
        // task-1592 / V191: the parent-side mirror is written in the same transaction as the child,
        // so the only live state after a successful spawn is awaiting_child, not running.
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentRun.getStatus());
        assertEquals(spawnRun.getId().toString(), parentRun.getAwaitingChildRunId());
        assertEquals(parent.toolCallId, parentRun.getAwaitingChildToolCallId());
        assertNull(parentRun.getWaitingOnRunId(), "the child run owns the waiting link");
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
        assertEquals(grantsBefore, grantCount());
        verify(chatController).dispatchSpawnRunDetailed(spawnRun.getId().toString());
    }

    @Test
    void spawnRouteRejectsBadBearerAndUnknownReferencesWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"unknown reference test\"}");
        assertNoWrites(() -> {
            ResponseEntity<Map> wrongToken = spawnRequest(parent.parentRunId, parent.toolCallId, "wrong-token");
            assertEquals(HttpStatus.UNAUTHORIZED, wrongToken.getStatusCode());
            ResponseEntity<Map> noBearer = spawnRequest(parent.parentRunId, parent.toolCallId, null);
            assertEquals(HttpStatus.UNAUTHORIZED, noBearer.getStatusCode());
        });

        assertNoWrites(() -> {
            ResponseEntity<Map> unknownParent = postSpawnWithLease(
                    Map.of("parentRunId", UUID.randomUUID().toString(), "toolCallId", parent.toolCallId),
                    parent.lease(), null);
            assertEquals(HttpStatus.NOT_FOUND, unknownParent.getStatusCode());
            assertEquals("SPAWN_PARENT_RUN_NOT_FOUND", unknownParent.getBody().get("code"));
        });

        assertNoWrites(() -> {
            ResponseEntity<Map> unknownItem = postSpawnWithLease(
                    Map.of("parentRunId", parent.parentRunId, "toolCallId", UUID.randomUUID().toString()),
                    parent.lease(), null);
            assertEquals(HttpStatus.NOT_FOUND, unknownItem.getStatusCode());
            assertEquals("SPAWN_EVENT_NOT_FOUND", unknownItem.getBody().get("code"));
        });
    }

    @Test
    void spawnRequiresExplicitGrantBeforeCreatingApprovalOrChild() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"requires explicit grant\"}");
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", principalId));

        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId),
                "grant denial happens before durable approval creation");
    }

    @Test
    void spawnAcceptsLegacyEnvelopePreviewReachingTheGrantGate() {
        // BL-220：CP MCP 代理侧曾把整条 JSON-RPC 信封写进 arguments_preview，与 Agent 事件侧
        // 的纯参数双形状并存；deriveSpawnContent 只认纯参数 ⇒ 授权/预算闸永远到不了
        // （0649 两次真栈实证为硬阻塞）。读侧现在容忍信封：本用例钉"信封不再
        // SPAWN_ARGUMENTS_INVALID，而是正常走到授权闸"。
        String envelope = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\"envelope child\"}}}";
        ParentFixture parent = fixture("spawn_agent", envelope);
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", principalId));

        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId),
                "envelope preview must reach the grant gate, not die as SPAWN_ARGUMENTS_INVALID");
    }

    @Test
    void spawnManualApprovalConsumesMatchingGrantWithChildAndWaitingLink() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"approve this child\"}");
        Session parentSession = sessionRepository.findById(UUID.fromString(parent.parentSessionId)).orElseThrow();
        parentSession.setApprovalMode("manual");
        sessionRepository.saveAndFlush(parentSession);
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        ResponseEntity<Map> pending = spawnWithLease(parent, parent.toolCallId);
        assertEquals(HttpStatus.CONFLICT, pending.getStatusCode());
        assertEquals("APPROVAL_REQUIRED", pending.getBody().get("code"));
        assertEquals(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, pending.getBody().get("retryHeader"));
        String approvalId = (String) pending.getBody().get("approvalRequestId");
        assertNotNull(approvalId);
        assertEquals("awaiting_approval", chatRunRepository.findById(UUID.fromString(parent.parentRunId))
                .orElseThrow().getStatus());
        assertEquals(sessionsBefore, sessionCount());
        assertEquals(runsBefore, runCount());

        approvalService.decide(approvalId, userId, workspaceId, ApprovalDecision.once());
        assertEquals("running", chatRunRepository.findById(UUID.fromString(parent.parentRunId))
                .orElseThrow().getStatus());

        ResponseEntity<Map> approved = postSpawnWithLease(
                Map.of("parentRunId", parent.parentRunId, "toolCallId", parent.toolCallId),
                parent.lease(), approvalId);
        assertEquals(HttpStatus.OK, approved.getStatusCode());
        String childRunId = (String) approved.getBody().get("runId");
        String childSessionId = (String) approved.getBody().get("sessionId");
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
        ChatRun approvedChild = chatRunRepository.findById(UUID.fromString(childRunId)).orElseThrow();
        assertEquals(parent.parentRunId, approvedChild.getWaitingOnRunId());
        assertEquals(parent.toolCallId, approvedChild.getWaitingToolCallId());
        assertNotNull(chatApprovalRepository.findById(UUID.fromString(approvalId)).orElseThrow()
                .getGrantConsumedAt(), "the one-shot grant is consumed by the child transaction");

        ResponseEntity<Map> replay = postSpawnWithLease(
                Map.of("parentRunId", parent.parentRunId, "toolCallId", parent.toolCallId),
                parent.lease(), approvalId);
        assertEquals(HttpStatus.OK, replay.getStatusCode(), String.valueOf(replay.getBody()));
        assertEquals(childRunId, replay.getBody().get("runId"));
        assertEquals(childSessionId, replay.getBody().get("sessionId"));
        assertEquals(sessionsBefore + 1, sessionCount(), "approval replay must not create another child");
        assertEquals(runsBefore + 1, runCount(), "approval replay must not create another Run");
    }

    @Test
    void spawnRejectsTruncatedPreviewBeforeAuthorization() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"" + "x".repeat(5000) + "\"}");

        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertEquals("SPAWN_ARGUMENTS_INVALID", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId));
    }

    // task-1373: `spawnChildSnapshotTakesCurrentBindingCapIntersection` is deleted with the column it
    // asserted. A child session no longer freezes the parent's cap; its run resolves the cap live from
    // the child principal's current binding (see GrantAuthorizationService), so the narrowing contract
    // is exercised by the delegation-cap tests instead of a per-session snapshot comparison.

    @Test
    void mcpSpawnInvocationMatchesDurableToolCallAndCarriesInvocationId() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"mcp child task\"}");
        HttpHeaders headers = spawnContextHeaders(parent);
        String mismatchedBody = mcpSpawnBody("different task");

        assertNoWrites(() -> {
            CpApiException mismatch = assertThrows(CpApiException.class,
                    () -> executionService.prepareMcpInvocation(mismatchedBody, headers,
                            parent.parentSessionId, userId, workspaceId));
            assertEquals("SPAWN_ARGUMENTS_CHANGED", mismatch.getCode());
        });

        ChatSubmissionService.SpawnInvocation invocation = executionService.prepareMcpInvocation(
                mcpSpawnBody("mcp child task"), headers, parent.parentSessionId, userId, workspaceId);
        assertEquals(parent.parentRunId, invocation.parentRunId());
        assertEquals(parent.toolCallId, invocation.toolCallId());
        assertNotNull(invocation.mcpInvocationId());
        assertNotEquals(invocation.mcpInvocationId().toString(), invocation.toolCallId());

        ChatSubmissionService.SpawnResult child = executionService.execute(invocation,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        ChatRun waitingChild = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals(parent.parentRunId, waitingChild.getWaitingOnRunId());
        assertEquals(parent.toolCallId, waitingChild.getWaitingToolCallId());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created' AND resource_id = ?",
                Integer.class, child.sessionId()));
    }

    @Test
    void spawnRouteRejectsNonSpawnAndCrossParentItemsWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"non spawn test\"}");
        String sameParentNonSpawnCallId = appendToolCall(parent, "read_file", "agent");
        assertNoWrites(() -> {
            ResponseEntity<Map> nonSpawn = spawnWithLease(parent, sameParentNonSpawnCallId);
            assertEquals(HttpStatus.FORBIDDEN, nonSpawn.getStatusCode());
            assertEquals("FORBIDDEN", nonSpawn.getBody().get("code"));
        });

        ParentFixture secondParent = fixture("spawn_agent", "{\"prompt\":\"cross parent test\"}");
        String crossParentCallId = secondParent.toolCallId;
        assertNoWrites(() -> {
            ResponseEntity<Map> crossParent = spawnWithLease(parent, crossParentCallId);
            assertEquals(HttpStatus.FORBIDDEN, crossParent.getStatusCode());
            assertEquals("FORBIDDEN", crossParent.getBody().get("code"));
        });

        ParentFixture userSourced = fixture("spawn_agent", "{}", "ui");
        String userSourcedCallId = userSourced.toolCallId;
        assertNoWrites(() -> {
            ResponseEntity<Map> wrongSource = spawnWithLease(userSourced, userSourcedCallId);
            // PLAN-0464 T2.1: a direct-user invocation never resolves as an agent
            // spawn call, so the lookup reports "not found", not "forbidden".
            assertEquals(HttpStatus.NOT_FOUND, wrongSource.getStatusCode());
            assertEquals("SPAWN_EVENT_NOT_FOUND", wrongSource.getBody().get("code"));
        });
    }

    @Test
    void spawnRouteRejectsInjectedIdentityFieldsWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"identity injection test\"}");

        assertNoWrites(() -> {
            Map<String, Object> injected = Map.of(
                    "parentRunId", parent.parentRunId,
                    "toolCallId", parent.toolCallId,
                    "principalId", UUID.randomUUID().toString(),
                    "userId", UUID.randomUUID().toString(),
                    "workspaceId", UUID.randomUUID().toString(),
                    "sessionId", UUID.randomUUID().toString(),
                    "grants", List.of(Map.of("actionClass", "action:read"))
            );
            ResponseEntity<Map> response = postSpawnWithLease(injected, parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertEquals("INVALID_REQUEST", response.getBody().get("code"));
        });

        assertNoWrites(() -> {
            ResponseEntity<Map> malformed = postSpawnWithLease(
                    Map.of("parentRunId", "not-a-uuid", "toolCallId", parent.toolCallId),
                    parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
            assertEquals("INVALID_REQUEST", malformed.getBody().get("code"));
        });

        assertNoWrites(() -> {
            ResponseEntity<Map> missing = postSpawnWithLease(
                    Map.of("parentRunId", parent.parentRunId), parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
            assertEquals("INVALID_REQUEST", missing.getBody().get("code"));
        });
    }

    @Test
    void spawnRouteReplaysIdempotentlyAndRejectsHashConflict() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"same spawn\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        ResponseEntity<Map> first = spawnWithLease(parent, parent.toolCallId);
        assertEquals(HttpStatus.OK, first.getStatusCode());
        ResponseEntity<Map> second = spawnWithLease(parent, parent.toolCallId);
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(first.getBody().get("sessionId"), second.getBody().get("sessionId"));
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());

        jdbcTemplate.update("UPDATE chat_runs SET request_hash = ? WHERE CAST(id AS VARCHAR) = ?",
                "f".repeat(64), (String) first.getBody().get("runId"));
        ResponseEntity<Map> conflicting = spawnWithLease(parent, parent.toolCallId);
        assertEquals(HttpStatus.CONFLICT, conflicting.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", conflicting.getBody().get("code"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
    }

    /**
     * task-1889: an Agent that opts out of being a spawn target refuses an explicit-target spawn
     * before any approval row or child is written. The fixture's caller already holds SPAWN_AGENT +
     * clone, so the only failing input is the target's own consent. The default-true target in the
     * next test proves the opt-in default did not silently disable existing delegation.
     */
    @Test
    void explicitTargetThatOptsOutRefusesBeforeApprovalAndChildWrites() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"delegate to target\",\"agentPrincipalId\":\"TARGET_ID\"}");
        AgentPrincipal target = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        target.setName("Opted-out target " + UUID.randomUUID().toString().substring(0, 8));
        target.setCreatedByUserId(userId);
        target.setAgentOwnerUserId(UUID.fromString(userId));
        target.setAcceptsDelegation(false);
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        target.setTemplateSnapshot(snapshot);
        target = agentPrincipalRepository.saveAndFlush(target);
        restrictedPrincipalIds.add(target.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(target.getId().toString(), workspaceId,
                expectedSessionCapNode()));
        String toolCallId = spawnInvocationWithTarget(parent, target.getId().toString());
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int approvalsBefore = approvalCount(parent.parentSessionId);
        int refusedBefore = refusedAuditCount(toolCallId);

        ResponseEntity<Map> response = spawnWithLease(parent, toolCallId);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("TARGET_REFUSED", response.getBody().get("code"));
        assertEquals(sessionsBefore, sessionCount(), "a target refusal must create no child Session");
        assertEquals(runsBefore, runCount(), "a target refusal must create no child Run");
        assertEquals(approvalsBefore, approvalCount(parent.parentSessionId),
                "a target refusal must create no approval row");
        assertEquals(refusedBefore + 1, refusedAuditCount(toolCallId),
                "exactly one durable agent_spawn_refused row survives the transaction");
        String detail = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'agent_spawn_refused' "
                        + "ORDER BY created_at DESC LIMIT 1", String.class);
        assertNotNull(detail);
        assertTrue(detail.contains("\"reason\":\"target_refused\""), detail);
        assertTrue(detail.contains("\"errorCode\":\"TARGET_REFUSED\""), detail);
        assertTrue(detail.contains("\"targetPrincipalId\":\"" + target.getId() + "\""), detail);
    }

    /**
     * Counter-proof: a target that never opted out (the column default) keeps the historical
     * delegation behaviour. Without this case, a gate that refused every target would pass the
     * opt-out test above.
     */
    @Test
    void defaultTargetConsentStillCreatesTheChild() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"delegate to default target\",\"agentPrincipalId\":\"TARGET_ID\"}");
        AgentPrincipal target = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        target.setName("Default target " + UUID.randomUUID().toString().substring(0, 8));
        target.setCreatedByUserId(userId);
        target.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        target.setTemplateSnapshot(snapshot);
        target = agentPrincipalRepository.saveAndFlush(target);
        restrictedPrincipalIds.add(target.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(target.getId().toString(), workspaceId,
                expectedSessionCapNode()));
        String toolCallId = spawnInvocationWithTarget(parent, target.getId().toString());

        ResponseEntity<Map> response = spawnWithLease(parent, toolCallId);

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody().get("sessionId"));
        assertEquals(target.getId().toString(), response.getBody().get("principalId"));
    }

    @Test
    void spawnRouteRejectsParentWithoutPrincipalOrWorkspaceBindingWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"unbound parent test\"}");
        // task-1373: with the per-session cap column gone (V193), "the parent Session has no bound
        // agent identity" is exactly "it has no PRIMARY participant row" — that is the gate
        // SpawnSubmissionCoordinator now reads. Remove the row (and its cursor) to express it.
        UUID parentSessionId = UUID.fromString(parent.parentSessionId);
        SessionParticipant primary = sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(parentSessionId).stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst().orElseThrow();
        jdbcTemplate.update("DELETE FROM session_participant_cursors WHERE participant_id = ?", primary.getId());
        sessionParticipantRepository.delete(primary);
        sessionParticipantRepository.flush();

        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });

        // Restore the identity, then drop only the workspace binding: the second gate must still fire.
        bindPrimaryParticipant(parent.parentSessionId, principalId.toString());
        workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));

        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId);
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
    }

    @Test
    void concurrentSpawnRequestsCreateExactlyOneChild() throws Exception {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"concurrent spawn\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<ResponseEntity<Map>> firstFuture = executor.submit(() -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent spawn test did not release start barrier");
            }
            return spawnWithLease(parent, parent.toolCallId);
        });
        Future<ResponseEntity<Map>> secondFuture = executor.submit(() -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent spawn test did not release start barrier");
            }
            return spawnWithLease(parent, parent.toolCallId);
        });
        assertTrue(ready.await(5, TimeUnit.SECONDS), "both spawn requests must reach the start barrier");
        start.countDown();
        ResponseEntity<Map> first;
        ResponseEntity<Map> second;
        try {
            first = firstFuture.get(20, TimeUnit.SECONDS);
            second = secondFuture.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(first.getBody().get("sessionId"), second.getBody().get("sessionId"));
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
    }

    @Test
    void internalMcpToolCallAuthorizesOnlyTheLiveRunSessionInvocationAndToolName() throws Exception {
        ParentFixture authorized = fixture("read_file", "{\"path\":\"authorized.md\"}");
        ParentFixture restricted = restrictedFixture("read_file", "{\"path\":\"restricted.md\"}");

        WireMockServer runtime = new WireMockServer(options().dynamicPort());
        runtime.start();
        String originalRuntimeUrl = (String) ReflectionTestUtils.getField(mcpProxyController, "runtimeBaseUrl");
        Object timeoutService = ReflectionTestUtils.getField(mcpProxyController, "toolTimeoutService");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> toolCache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(timeoutService, "toolServerCache");
        @SuppressWarnings("unchecked")
        Map<String, Instant> cacheTimestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(timeoutService, "cacheTimestamps");
        Map<String, String> oldWorkspaceCache = toolCache.put(workspaceId,
                new ConcurrentHashMap<>(Map.of("read_file", "__system__", "list_directory", "__system__")));
        Instant oldCacheTimestamp = cacheTimestamps.put(workspaceId, Instant.now());
        String runtimePath = "/internal/v1/runtime/workspaces/" + workspaceId + "/mcp";
        runtime.stubFor(post(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"id\":14,\"result\":{\"content\":["
                                + "{\"type\":\"text\",\"text\":\"read-ok\"}],\"isError\":false}}")));
        ReflectionTestUtils.setField(mcpProxyController, "runtimeBaseUrl", runtime.baseUrl());

        try {
            int approvalsBefore = approvalCount(authorized.parentSessionId);

            // Positive: a live in-scope invocation authorizes the dispatch.
            ResponseEntity<String> allowed = mcpToolCall(
                    authorized.parentSessionId, authorized.parentRunId,
                    authorized.toolCallId, "read_file");
            assertEquals(HttpStatus.OK, allowed.getStatusCode(), allowed.getBody());
            runtime.verify(1, postRequestedFor(urlPathEqualTo(runtimePath))
                    .withRequestBody(containing("\"name\":\"read_file\"")));
            int attemptsAfterAllow = invocationAttemptCount(authorized.invocationId());
            assertEquals(approvalsBefore, approvalCount(authorized.parentSessionId));

            // Negative caller contexts fail closed through invocation scope.

            // 1. the named run belongs to a different parent Session: a Lease for that run can
            //    never cover the declared Session, so the transport denies before the gate.
            int restrictedAttemptsBefore = invocationAttemptCount(restricted.invocationId());
            ResponseEntity<String> crossSession = mcpToolCallWithBearer(
                    authorized.parentSessionId, restricted.parentRunId, restricted.toolCallId,
                    "read_file", parentLeaseFor(restricted.parentRunId, restricted.parentSessionId));
            assertEquals(HttpStatus.FORBIDDEN, crossSession.getStatusCode(), crossSession.getBody());
            assertEquals("RUN_LEASE_SCOPE_DENIED",
                    objectMapper.readTree(crossSession.getBody()).path("code").asText());
            assertEquals(restrictedAttemptsBefore, invocationAttemptCount(restricted.invocationId()));
            // 2. no durable ChatRun ⇒ no invocation row ⇒ fail closed.
            // 2. no durable ChatRun ⇒ no Lease can even be minted, so the call is stopped at the
            //    transport with 401 instead of reaching the invocation gate.
            ResponseEntity<String> noRun = mcpToolCallWithBearer(authorized.parentSessionId,
                    UUID.randomUUID().toString(), authorized.toolCallId, "read_file", "no-such-run-lease");
            assertEquals(HttpStatus.UNAUTHORIZED, noRun.getStatusCode(), noRun.getBody());
            // 3. tool name disagrees with the durable invocation row.
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId, authorized.parentRunId,
                    authorized.toolCallId, "list_directory", runtimePath, runtime);
            // 4. no X-Tool-Call-Id header: the gate claims nothing while the
            //    policy key falls back to the body-derived id, so no row governs it.
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId, authorized.parentRunId,
                    null, "read_file", runtimePath, runtime);

            ParentFixture otherWorkspace = fixtureInOtherWorkspace();
            int crossWorkspaceAttemptsBefore = invocationAttemptCount(otherWorkspace.invocationId());
            // A run Lease pins workspace/session, so declaring the main workspace with a Lease
            // minted for another workspace is refused at the transport, before any invocation row.
            ResponseEntity<String> crossWorkspace = mcpToolCallWithBearer(
                    authorized.parentSessionId, otherWorkspace.parentRunId, otherWorkspace.toolCallId,
                    "read_file", leaseForRun(otherWorkspace.parentRunId, otherWorkspace.parentSessionId));
            assertEquals(HttpStatus.FORBIDDEN, crossWorkspace.getStatusCode(), crossWorkspace.getBody());
            assertEquals("RUN_LEASE_SCOPE_DENIED", objectMapper.readTree(crossWorkspace.getBody())
                    .path("code").asText());
            assertEquals(crossWorkspaceAttemptsBefore, invocationAttemptCount(otherWorkspace.invocationId()),
                    "cross-workspace rejection must not create an attempt");

            // 5. terminal run: the lease check rejects an active invocation row.
            ChatRun terminalRun = chatRunRepository.findById(UUID.fromString(authorized.parentRunId))
                    .orElseThrow();
            terminalRun.setStatus("completed");
            terminalRun.setTerminalAt(Instant.now());
            chatRunRepository.saveAndFlush(terminalRun);
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId, authorized.parentRunId,
                    authorized.toolCallId, "read_file", runtimePath, runtime);

            // 6. revoked grant: the policy layer still denies before dispatch.
            ParentFixture revoked = fixture("read_file", "{\"path\":\"revoked.md\"}");
            revokeReadGrant();
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(revoked.parentSessionId, revoked.parentRunId,
                    revoked.toolCallId, "read_file", runtimePath, runtime);

            assertEquals(attemptsAfterAllow, invocationAttemptCount(authorized.invocationId()),
                    "denied caller contexts must not start additional MCP attempts");
            assertEquals(approvalsBefore, approvalCount(authorized.parentSessionId),
                    "denied caller contexts must not create approvals");
        } finally {
            ReflectionTestUtils.setField(mcpProxyController, "runtimeBaseUrl", originalRuntimeUrl);
            cacheTimestamps.remove(workspaceId);
            if (oldCacheTimestamp != null) {
                cacheTimestamps.put(workspaceId, oldCacheTimestamp);
            }
            toolCache.remove(workspaceId);
            if (oldWorkspaceCache != null) {
                toolCache.put(workspaceId, oldWorkspaceCache);
            }
            runtime.stop();
        }
    }


    private record ParentFixture(String parentSessionId, String parentRunId,
                                 String toolCallId, UUID invocationId, String lease) {}

    private ParentFixture restrictedFixture(String toolName, String argumentsPreview) {
        ensureWorkspace();
        AgentPrincipal restricted = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        restricted.setName("Restricted principal " + UUID.randomUUID().toString().substring(0, 8));
        restricted.setCreatedByUserId(userId);
        restricted.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        restricted.setTemplateSnapshot(snapshot);
        restricted = agentPrincipalRepository.saveAndFlush(restricted);
        restrictedPrincipalIds.add(restricted.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(restricted.getId().toString(), workspaceId,
                objectMapper.createArrayNode()));

        Session parentSession = new Session(workspaceId, userId,
                "Restricted parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);

        String parentRunId = UUID.randomUUID().toString();
        ChatRun restrictedParentRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, workspaceId,
                "restricted-parent-" + parentRunId, "restricted-parent-hash", "provider", "model", "workspace", "running");
        restrictedParentRun.setAgentPrincipalId(restricted.getId());
        chatRunRepository.saveAndFlush(restrictedParentRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), restricted.getId());
        fixtureRunIds.add(parentRunId);
        bindPrimaryParticipant(parentSession.getId().toString(), restricted.getId().toString());
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = seedInvocation(parentSession.getId().toString(), parentRunId, toolCallId, toolName,
                argumentsPreview, "agent");
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, null);
    }

    private ParentFixture fixtureInOtherWorkspace() {
        ensureWorkspace();
        Workspace otherWorkspace = workspaceRepository.saveAndFlush(
                TestDataFactory.directAttachWorkspace("Cross-workspace gate test"));
        String otherWorkspaceId = otherWorkspace.getId().toString();
        additionalWorkspaceIds.add(otherWorkspace.getId());

        Session parentSession = new Session(otherWorkspaceId, userId,
                "Cross-workspace parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);

        String parentRunId = UUID.randomUUID().toString();
        ChatRun crossWorkspaceRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, otherWorkspaceId,
                "cross-workspace-parent-" + parentRunId, "cross-workspace-parent-hash",
                "provider", "model", "workspace", "running");
        chatRunRepository.saveAndFlush(crossWorkspaceRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), null);
        String lease = runTokens.issue(java.util.UUID.fromString(parentRunId),
                parentSession.getId(), otherWorkspace.getId(), null,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = seedInvocation(parentSession.getId().toString(), parentRunId,
                otherWorkspaceId, userId, toolCallId, "read_file", "{\"path\":\"other.md\"}", "agent");
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, lease);
    }

    private ResponseEntity<String> mcpToolCall(String sessionId, String runId,
                                               String toolCallId, String toolName) throws Exception {
        return mcpToolCallWithBearer(sessionId, runId, toolCallId, toolName, leaseForRun(runId, sessionId));
    }

    /**
     * A Lease can only be minted for a durable run. Negative contexts that name a non-existent
     * run therefore carry a Lease-shaped but unverifiable bearer, which the transport answers 401.
     */
    private String leaseForRun(String runId, String sessionId) {
        if (runId == null) {
            return null;
        }
        var run = chatRunRepository.findById(java.util.UUID.fromString(runId)).orElse(null);
        if (run == null) {
            return "xhlease.v1.not-a-lease.signature";
        }
        // A Lease must mirror the run exactly, including a NULL principal on a fixture run.
        UUID runPrincipal = run.getAgentPrincipalId() == null ? null : java.util.UUID.fromString(
                run.getAgentPrincipalId().toString());
        return runTokens.issue(run.getId(), java.util.UUID.fromString(run.getSessionId()),
                run.getWorkspaceId() == null ? null : java.util.UUID.fromString(run.getWorkspaceId()),
                runPrincipal, com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    private ResponseEntity<String> mcpToolCallWithBearer(String sessionId, String runId,
                                                         String toolCallId, String toolName,
                                                         String bearer) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
            if (bearer.startsWith("xhlease.")) {
                headers.remove(HttpHeaders.AUTHORIZATION);
                headers.set(RUN_LEASE_HEADER, bearer);
            }
        }
        headers.set("X-Workspace-Id", workspaceId);
        headers.set("X-Session-Id", sessionId);
        if (runId != null) {
            headers.set("X-Chat-Run-Id", runId);
        }
        if (toolCallId != null) {
            headers.set("X-Tool-Call-Id", toolCallId);
        }
        String body = objectMapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0", "method", "tools/call", "id", 14,
                "params", Map.of("name", toolName, "arguments", Map.of("path", "probe.md"))));
        return restClient.postForEntity(url("/api/v1/mcp"), new HttpEntity<>(body, headers), String.class);
    }

    private String parentLeaseFor(String runId, String sessionId) {
        return runTokens.issue(java.util.UUID.fromString(runId), java.util.UUID.fromString(sessionId),
                java.util.UUID.fromString(workspaceId), principalId,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    /**
     * A rejected caller context must answer with the coded tool-result envelope (PLAN-0649 follow-up,
     * 2026-11-04): HTTP 200 + {@code result.isError=true} + {@code result.structuredContent.code} +
     * {@code content:"Tool error: <CODE>"}. It used to be a bare {@code 403 FORBIDDEN} problem, which
     * the MCP SDK collapsed into an opaque "Server returned an error response" — the model could not
     * tell "no permission" from "wrong context". Whatever the code is, the four no-side-effect
     * invariants below stay the real contract of this test: no invocation, no attempt, no approval,
     * no Runtime dispatch.
     */
    private void assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(
            String sessionId, String runId, String toolCallId, String toolName, String runtimePath,
            WireMockServer runtime) throws Exception {
        assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(sessionId, runId, toolCallId, toolName,
                runtimePath, runtime, HttpStatus.OK, null);
    }

    private void assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(
            String sessionId, String runId, String toolCallId, String toolName, String runtimePath,
            WireMockServer runtime, HttpStatus expectedStatus, String expectedCode) throws Exception {
        int invocationCountBefore = workspaceMcpInvocationCount();
        int attemptCountBefore = workspaceMcpAttemptCount();
        int approvalCountBefore = approvalCount(sessionId);
        int runtimeCallsBefore = runtime.findAll(postRequestedFor(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))).size();

        ResponseEntity<String> response = mcpToolCall(sessionId, runId, toolCallId, toolName);

        assertEquals(expectedStatus, response.getStatusCode());
        tools.jackson.databind.JsonNode body = objectMapper.readTree(response.getBody());
        if (expectedStatus == HttpStatus.OK) {
            tools.jackson.databind.JsonNode result = body.path("result");
            assertTrue(result.path("isError").asBoolean(false),
                    "a refused call must be an error result: " + response.getBody());
            String code = result.path("structuredContent").path("code").asText("");
            assertTrue(code.matches("^[A-Z][A-Z0-9_]{0,63}$"),
                    "the refusal code must be shape-valid metadata, got '" + code + "' in " + response.getBody());
            assertEquals("Tool error: " + code, result.path("content").path(0).path("text").asText(),
                    "the model-visible text stays 'Tool error: CODE': " + response.getBody());
            if (expectedCode != null) {
                assertEquals(expectedCode, code);
            }
        } else if (expectedCode != null) {
            assertEquals(expectedCode, body.path("code").asText());
        }
        assertEquals(invocationCountBefore, workspaceMcpInvocationCount(),
                "rejected call must not create MCP invocations");
        assertEquals(attemptCountBefore, workspaceMcpAttemptCount(), "rejected call must not start attempts");
        assertEquals(approvalCountBefore, approvalCount(sessionId), "rejected call must not create approvals");
        assertEquals(runtimeCallsBefore, runtime.findAll(postRequestedFor(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))).size(),
                "rejected call must not dispatch to Runtime");
    }

    private int workspaceMcpInvocationCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    private int invocationAttemptCount(UUID invocationId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_attempts WHERE invocation_id = ?", Integer.class, invocationId);
    }

    private int workspaceMcpAttemptCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_attempts attempt JOIN mcp_invocations invocation "
                        + "ON invocation.id = attempt.invocation_id "
                        + "WHERE CAST(invocation.workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    private void revokeReadGrant() {
        AuthorizationGrant grant = grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId)
                .stream()
                .filter(candidate -> {
                    tools.jackson.databind.JsonNode permissions = candidate.getPermissions();
                    for (tools.jackson.databind.JsonNode permission : permissions) {
                        if ("action:read".equals(permission.path("actionClass").asText())) {
                            return true;
                        }
                    }
                    return false;
                })
                .findFirst()
                .orElseThrow();
        ArrayNode remaining = objectMapper.createArrayNode();
        for (tools.jackson.databind.JsonNode permission : grant.getPermissions()) {
            if (!"action:read".equals(permission.path("actionClass").asText())) {
                remaining.add(permission);
            }
        }
        grant.setPermissions(remaining);
        grantRepository.saveAndFlush(grant);
    }

    private ParentFixture fixture(String toolName, String argumentsPreview) {
        return fixture(toolName, argumentsPreview, "agent");
    }

    private ParentFixture fixture(String toolName, String argumentsPreview, String source) {
        return fixture(toolName, argumentsPreview, source, true);
    }

    private ParentFixture fixtureWithoutAgentToolCall(String toolName, String argumentsPreview) {
        return fixture(toolName, argumentsPreview, "agent", false);
    }

    private ParentFixture fixture(String toolName, String argumentsPreview, String source,
                                  boolean createToolCall) {
        ensureWorkspace();
        Session parentSession = new Session(workspaceId, userId,
                "Parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);

        String parentRunId = UUID.randomUUID().toString();
        ChatRun parentRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, workspaceId,
                "parent-" + parentRunId, "parent-hash", "provider", "model", "workspace", "running");
        parentRun.setAgentPrincipalId(principalId);
        chatRunRepository.saveAndFlush(parentRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), principalId);
        String lease = runTokens.issue(java.util.UUID.fromString(parentRunId),
                parentSession.getId(), java.util.UUID.fromString(workspaceId), principalId,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
        fixtureRunIds.add(parentRunId);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = null;
        if (createToolCall) {
            invocationId = seedInvocation(parentSession.getId().toString(), parentRunId, toolCallId, toolName,
                    argumentsPreview, source);
        }
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, lease);
    }

    private String appendToolCall(ParentFixture parent, String toolName, String source) {
        String toolCallId = UUID.randomUUID().toString();
        seedInvocation(parent.parentSessionId(), parent.parentRunId(), toolCallId, toolName,
                "{}", source);
        return toolCallId;
    }

    /** task-1889: seed a second durable spawn invocation whose arguments name an explicit target. */
    private String spawnInvocationWithTarget(ParentFixture parent, String targetPrincipalId) {
        String toolCallId = UUID.randomUUID().toString();
        String arguments = "{\"prompt\":\"delegate to explicit target\",\"agentPrincipalId\":\""
                + targetPrincipalId + "\"}";
        seedInvocation(parent.parentSessionId(), parent.parentRunId(), toolCallId, "spawn_agent",
                arguments, "agent");
        return toolCallId;
    }

    /**
     * PLAN-0464 T2.1: the spawn path reads the execution-domain invocation row.
     * The MCP gate is what creates it in production; fixtures seed the same shape
     * directly (source maps the same way the gate does: non-agent sources become
     * {@code direct_user}).
     */
    private UUID seedInvocation(String sessionId, String runId, String toolCallId, String toolName,
                                String argumentsPreview, String source) {
        return seedInvocation(sessionId, runId, workspaceId, userId, toolCallId,
                toolName, argumentsPreview, source);
    }

    private UUID seedInvocation(String sessionId, String runId, String invocationWorkspaceId,
                                String invocationUserId, String toolCallId, String toolName,
                                String argumentsPreview, String source) {
        com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation invocation =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setSessionId(sessionId);
        invocation.setRunId(runId);
        invocation.setWorkspaceId(invocationWorkspaceId);
        invocation.setUserId(invocationUserId);
        invocation.setToolCallId(toolCallId);
        invocation.setToolName(toolName);
        invocation.setSource("agent".equals(source) ? "agent" : "direct_user");
        invocation.setStatus("active");
        invocation.setArgumentsPreview(argumentsPreview);
        return mcpInvocationRepository.saveAndFlush(invocation).getId();
    }

    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("spawn-route-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn route test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn route test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        // auto-allow is a workspace policy, not a Session-only override: DbPolicyContextProvider
        // applies strictest-wins, so a Session "auto" cannot relax an inherited "manual".
        configService.putLayer("workspace", "approval-policy", Map.of("mode", "auto"),
                "spawn-route-fixture", UUID.fromString(userId), UUID.fromString(workspaceId));
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn route principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        AuthorizationGrant spawnGrant = new AuthorizationGrant();
        spawnGrant.setId(UUID.randomUUID());
        spawnGrant.setSubjectType("agent_principal");
        spawnGrant.setSubjectId(principalId);
        spawnGrant.setGranterType("user");
        spawnGrant.setGranterId(UUID.fromString(userId));
        spawnGrant.setSource("template");
        spawnGrant.setPermissions(expectedSessionCapNode());
        grantRepository.saveAndFlush(spawnGrant);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId,
                expectedSessionCapNode()));
    }

    private tools.jackson.databind.node.ArrayNode expectedSessionCapNode() {
        tools.jackson.databind.node.ArrayNode cap = objectMapper.createArrayNode();
        tools.jackson.databind.node.ObjectNode spawn = objectMapper.createObjectNode();
        spawn.put("actionClass", "action:SPAWN_AGENT");
        cap.add(spawn);
        // task-969 / D-1942: agent presets (V187) carry action:clone; the self-spawn gate now
        // evaluates it, so a spawn-capable agent fixture must hold both atoms.
        tools.jackson.databind.node.ObjectNode clone = objectMapper.createObjectNode();
        clone.put("actionClass", "action:clone");
        cap.add(clone);
        tools.jackson.databind.node.ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", "action:read");
        cap.add(atom);
        return cap;
    }

    private String expectedSessionCap() {
        return expectedSessionCapNode().toString();
    }

    private ResponseEntity<Map> spawnRequest(String parentRunId, String toolCallId, String bearer) {
        return postSpawn(Map.of("parentRunId", parentRunId, "toolCallId", toolCallId), bearer, null);
    }

    private ResponseEntity<Map> spawnWithLease(ParentFixture parent, String toolCallId) {
        return postSpawnWithLease(Map.of("parentRunId", parent.parentRunId(), "toolCallId", toolCallId),
                parent.lease(), null);
    }

    private ResponseEntity<Map> postSpawn(Map<String, Object> body, String bearer) {
        return postSpawn(body, bearer, null);
    }

    private ResponseEntity<Map> postSpawn(Map<String, Object> body, String bearer, String approvalRequestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        if (approvalRequestId != null) {
            headers.set(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, approvalRequestId);
        }
        return restClient.exchange(url("/internal/v1/agents/spawn"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> postSpawnWithLease(Map<String, Object> body, String lease,
                                                   String approvalRequestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (lease != null) {
            headers.set(RUN_LEASE_HEADER, lease);
        }
        if (approvalRequestId != null) {
            headers.set(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, approvalRequestId);
        }
        return restClient.exchange(url("/internal/v1/agents/spawn"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private HttpHeaders spawnContextHeaders(ParentFixture parent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", parent.parentRunId);
        headers.set("X-Tool-Call-Id", parent.toolCallId);
        return headers;
    }

    private static String mcpSpawnBody(String prompt) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\""
                + prompt + "\"}}}";
    }

    private int approvalCount(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM approval_requests WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
    }

    private int refusedAuditCount(String toolCallId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_refused' "
                        + "AND resource_id = ? AND details LIKE ?",
                Integer.class, sessionIdForToolCall(toolCallId), "%" + toolCallId + "%");
    }

    private String sessionIdForToolCall(String toolCallId) {
        return jdbcTemplate.queryForObject(
                "SELECT CAST(session_id AS VARCHAR) FROM mcp_invocations WHERE CAST(tool_call_id AS VARCHAR) = ?",
                String.class, toolCallId);
    }

    private void assertNoWrites(Runnable assertions) {
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int grantsBefore = grantCount();
        assertions.run();
        assertEquals(sessionsBefore, sessionCount());
        assertEquals(runsBefore, runCount());
        assertEquals(grantsBefore, grantCount());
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

    private int grantCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grants WHERE subject_type = 'agent_principal' "
                        + "AND CAST(subject_id AS VARCHAR) = ?",
                Integer.class, principalId.toString());
    }
}
