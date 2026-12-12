package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.UUID;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpProxyTest {

    static final String TEST_WS_UUID = "66666666-6666-6666-6666-666666666666";

    /** Format-valid Lease: attachRunLease validates the prefix and forwards the token. */
    static final String TEST_RUN_LEASE = "xhlease.v1.test-run.test-signature";
    private static final String TEST_SESSION_UUID = "77777777-7777-7777-7777-777777777777";
    private static final String TOKEN = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
    private static final String SECRET = "test-secret-value";
    private static final String CREDENTIAL_ID = "0d7d34ac-48ff-4a37-9fd7-4d1c9c8e74f0";

    private RequestRewriter requestRewriter;
    private PolicyEngine policyEngine;
    private AuditLogger auditLogger;
    private ApprovalService approvalService;
    private ObjectMapper objectMapper;
    private SseEmitterManager sseEmitterManager;
    private McpStdioServerRepository stdioServerRepository;
    private McpServerRepository mcpServerRepository;
    private McpToolAliasRepository aliasRepository;
    private WorkspaceService workspaceService;
    private SessionService sessionService;
    private McpProxyCatalogService catalogService;
    private McpInvocationService mcpInvocationService;
    private LineageInvocationService lineageInvocationService;
    private com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService credentialLeaseService;
    private AgentSpawnExecutionService agentSpawnExecutionService;
    /** Pre-approval budget precheck collaborator. */
    private com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService;
    /**
     * The CP-owned tool branches (skill_read, acquire_credential) resolve the Run's own principal
     * stamp instead of the Session column. Left unstubbed by default so the deny tests below can
     * pin the fail-closed path.
     */
    private final com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService =
            mock(com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService.class);
    private McpProxyController controller;
    private McpToolTimeoutService toolTimeoutService;
    private org.springframework.mock.env.MockEnvironment environment;

    @Test
    void safePreviewPreservesOriginalRequestTextAndRedactsOnlyCredentialTokens() {
        String body = "{\"params\":{\"arguments\":{\"token\":\"literal-user-data\"}}}";

        String preview = ReflectionTestUtils.invokeMethod(controller, "safePreview", body);

        assertEquals(body, preview);

        String token =
                "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
        String tokenized = "{\"params\":{\"arguments\":{\"content\":\"" + token + "\"}}}";
        String redacted = ReflectionTestUtils.invokeMethod(controller, "safePreview", tokenized);
        assertFalse(redacted.contains(token));
        assertTrue(redacted.contains(CredentialTokenFormat.REDACTED));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolsListPublishesCpOwnedSpawnOnlyToInternalAgentClient() throws Exception {
        Object internal = internalAccessContext(TEST_WS_UUID, "user-1", null);
        Object internalSurface = ReflectionTestUtils.invokeMethod(
                controller, "populateSystemTools", TEST_WS_UUID, new HttpHeaders(), internal);
        var internalTools = (java.util.List<Map<String, Object>>)
                ReflectionTestUtils.invokeMethod(internalSurface, "tools");
        Map<String, Object> spawnTool = internalTools.stream()
                .filter(tool -> "spawn_agent".equals(tool.get("name")))
                .findFirst().orElseThrow();
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        assertEquals("__cp__", cache.get(TEST_WS_UUID).get("spawn_agent"));
        Map<String, Object> schema = (Map<String, Object>) spawnTool.get("inputSchema");
        assertEquals(java.util.List.of("prompt"), schema.get("required"));
        assertEquals(Boolean.FALSE, schema.get("additionalProperties"));

        Object user = accessContext(TEST_WS_UUID, "user-1");
        Object userSurface = ReflectionTestUtils.invokeMethod(
                controller, "populateSystemTools", TEST_WS_UUID, new HttpHeaders(), user);
        var userTools = (java.util.List<Map<String, Object>>)
                ReflectionTestUtils.invokeMethod(userSurface, "tools");
        assertTrue(userTools.stream().noneMatch(tool -> "spawn_agent".equals(tool.get("name"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cpSpawnDefersOneShotApprovalConsumptionToChildTransaction() throws Exception {
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        String approvalId = "44444444-4444-4444-4444-444444444444";
        String sessionId = "55555555-5555-5555-5555-555555555555";
        String prompt = "spawn prompt";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\""
                + prompt + "\"}}}";
        ChatSubmissionService.SpawnInvocation invocation = new ChatSubmissionService.SpawnInvocation(
                runId, toolCallId, sessionId, java.util.UUID.randomUUID(), "user-1",
                TEST_WS_UUID, "agent-1", "canonical-body");
        ChatSubmissionService.SpawnResult child = new ChatSubmissionService.SpawnResult(
                "66666666-6666-6666-6666-666666666666", "77777777-7777-7777-7777-777777777777",
                "agent-1", TEST_WS_UUID);
        when(requestRewriter.rewrite(eq("spawn_agent"), eq(body), eq(sessionId))).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(),
                anyList(),
                any(), any(), any())).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), isNull(), eq("user-1"), eq(TEST_WS_UUID), anyList(),
                any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, "manual", "approval"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("spawn_agent")))
                .thenReturn(new ToolFaceRegistry.Face("SPAWN_AGENT", ToolShape.STRUCTURED));
        when(agentSpawnExecutionService.prepareMcpInvocation(eq(body), any(HttpHeaders.class),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID))).thenReturn(invocation);
        when(agentSpawnExecutionService.execute(any(), any())).thenReturn(child);
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("spawn_agent", "__cp__")));
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        headers.set("X-Xihe-Approval-Request-Id", approvalId);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, sessionId,
                internalAccessContext(TEST_WS_UUID, "user-1", sessionId));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode result = objectMapper.readTree(response.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText());
        JsonNode structured = result.path("structuredContent");
        assertEquals(child.runId(), structured.path("runId").asText());
        assertEquals(2, structured.path("entityRefs").size());
        assertEquals("session", structured.path("entityRefs").get(0).path("kind").asText());
        assertEquals(child.sessionId(), structured.path("entityRefs").get(0).path("id").asText());
        assertEquals("run", structured.path("entityRefs").get(1).path("kind").asText());
        assertEquals(child.runId(), structured.path("entityRefs").get(1).path("id").asText());
        ArgumentCaptor<ChatSubmissionService.SpawnAuthorization> authorization =
                ArgumentCaptor.forClass(ChatSubmissionService.SpawnAuthorization.class);
        verify(agentSpawnExecutionService).execute(eq(invocation), authorization.capture());
        assertEquals(approvalId, authorization.getValue().approvalGrantId());
        verify(approvalService, never()).consumeApprovedGrant(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
        verify(approvalService, never()).tryReuseSessionGrant(anyString(), anyString(), anyString(), anyString());
    }

    /**
     * A spawn the current budget snapshot already forbids must be refused BEFORE an approval
     * request exists — the human is never asked, no modal can be opened for it, and the durable
     * audit says {@code phase=precheck}.
     */
    @Test
    @SuppressWarnings("unchecked")
    void cpSpawnOverBudgetIsRefusedBeforeAnyApprovalRequestIsCreated() throws Exception {
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        String sessionId = "55555555-5555-5555-5555-555555555555";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":9,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\"second spawn\"}}}";
        ChatSubmissionService.SpawnInvocation invocation = new ChatSubmissionService.SpawnInvocation(
                runId, toolCallId, sessionId, java.util.UUID.randomUUID(), "user-1",
                TEST_WS_UUID, "agent-1", "canonical-body");
        when(requestRewriter.rewrite(eq("spawn_agent"), eq(body), eq(sessionId))).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(),
                anyList(),
                any(), any(), any())).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), isNull(), eq("user-1"), eq(TEST_WS_UUID), anyList(),
                any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, "manual", "approval"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("spawn_agent")))
                .thenReturn(new ToolFaceRegistry.Face("SPAWN_AGENT", ToolShape.STRUCTURED));
        when(agentSpawnExecutionService.prepareMcpInvocation(eq(body), any(HttpHeaders.class),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID))).thenReturn(invocation);
        var auditContext = new com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.DelegationAuditContext(
                "88888888-8888-8888-8888-888888888888", sessionId, runId, toolCallId, "agent-1");
        org.mockito.Mockito.doThrow(com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.refused(
                        "count_exceeded", auditContext,
                        com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.PHASE_PRECHECK,
                        1, 2, 1, 1))
                .when(delegationBudgetService).precheckBeforeApproval(sessionId, runId, toolCallId);
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("spawn_agent", "__cp__")));

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, sessionId,
                internalAccessContext(TEST_WS_UUID, "user-1", sessionId));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode result = objectMapper.readTree(response.getBody()).path("result");
        assertTrue(result.path("isError").asBoolean(), "a budget refusal is a coded tool error");
        assertEquals(com.cc01cc.p.xihe.cp.chat.ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                result.path("structuredContent").path("code").asText());
        // The whole point: no approval request (and therefore no modal) for a spawn that cannot run.
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(agentSpawnExecutionService, never()).execute(any(), any());
        // Durable audit distinguishes the pre-approval refusal from the post-approval (TOCTOU) one.
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditLogger).recordDurableChange(eq("user-1"), eq(TEST_WS_UUID),
                eq("agent_spawn_refused"), eq("chat_session"), eq(sessionId), detail.capture());
        assertTrue(detail.getValue().contains("\"phase\":\"precheck\""), detail.getValue());
        assertTrue(detail.getValue().contains("\"reason\":\"count_exceeded\""), detail.getValue());
    }

    @BeforeEach
    void setUp() {
        requestRewriter = mock(RequestRewriter.class);
        policyEngine = mock(PolicyEngine.class);
        when(policyEngine.hasCurrentAgentToolCall(any(), any(), any(), any(), any(), any()))
                .thenReturn(true);
        auditLogger = mock(AuditLogger.class);
        approvalService = mock(ApprovalService.class);
        objectMapper = new ObjectMapper();
        sseEmitterManager = mock(SseEmitterManager.class);
        stdioServerRepository = mock(McpStdioServerRepository.class);
        mcpServerRepository = mock(McpServerRepository.class);
        aliasRepository = mock(McpToolAliasRepository.class);
        workspaceService = mock(WorkspaceService.class);
        sessionService = mock(SessionService.class);
        catalogService = new McpProxyCatalogService(
                stdioServerRepository, mcpServerRepository, aliasRepository);
        mcpInvocationService = mock(McpInvocationService.class);
        lineageInvocationService = mock(LineageInvocationService.class);
        credentialLeaseService = mock(com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService.class);
        // handleToolsCall always calls reserve; a non-lineaged Run correctly answers NOT_LINEAGED,
        // which most cases here do not care about, so the stub is lenient and specific cases override it.
        org.mockito.Mockito.lenient()
                .when(lineageInvocationService.reserve(
                        any(), any(), any(), any(), any(), any()))
                .thenReturn(new LineageInvocationService.ReservationDecision(
                        LineageInvocationService.DecisionKind.NOT_LINEAGED, null));
        agentSpawnExecutionService = mock(AgentSpawnExecutionService.class);
        delegationBudgetService = mock(com.cc01cc.p.xihe.cp.chat.DelegationBudgetService.class);
        environment = new org.springframework.mock.env.MockEnvironment();

        var configService = mock(com.cc01cc.p.xihe.cp.config.ConfigService.class);
        var toolTimeoutPolicy = new com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy();
        toolTimeoutService = new McpToolTimeoutService(mcpServerRepository, configService, toolTimeoutPolicy);

        controller = new McpProxyController(
                requestRewriter, policyEngine,
                auditLogger, approvalService, objectMapper, sseEmitterManager, catalogService,
                workspaceService, sessionService,
                mock(com.cc01cc.p.xihe.cp.operation.JobStateService.class),
                configService,
                toolTimeoutPolicy,
                environment,
                agentSpawnExecutionService,
                mcpInvocationService,
                lineageInvocationService,
                toolTimeoutService,
                credentialLeaseService,
                mock(com.cc01cc.p.xihe.cp.skill.SkillReadService.class),
                new com.cc01cc.p.xihe.cp.status.BuildVersion(),
                delegationBudgetService,
                chatRunStatusReadService,
                mock(com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient.class),
                mock(com.cc01cc.p.xihe.cp.chat.TeamTaskService.class),
                mock(com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService.class),
                new com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter(
                        org.mockito.Mockito.mock(
                                com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService.class),
                        false)
        );
        ReflectionTestUtils.setField(controller, "runtimeBaseUrl", "http://localhost:9091");
        // The production inbound credential has no dev fallback. A hand-built controller must
        // still carry a value: RuntimeInboundAuth writes the header unconditionally, and a null
        // value would abort every forward as a transport error instead of exercising the branch.
        ReflectionTestUtils.setField(controller, "runtimeInboundToken", "test-runtime-inbound-token");

        when(policyEngine.loadContext(any(), any(), any())).thenReturn(PolicyContext.EMPTY);
        // The internal MCP path resolves the Run's responder before authorization.
        // Unit fixtures have no persisted run unless a test overrides this.
        org.mockito.Mockito.lenient()
                .when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.of(java.util.UUID.randomUUID()));
        when(policyEngine.allowsByGrant(any(PolicyContext.class), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyBoolean(), anyList(), anyList(),
                any(), any(), any())).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN, "manual", "auto_allow"));
        when(policyEngine.faceOf(any(PolicyContext.class), anyString()))
                .thenReturn(new ToolFaceRegistry.Face("read", ToolShape.STRUCTURED));
        // A catalog-resolvable external server adds `mcp:<sid>` and asks the same engine
        // for `read × mcp:<sid>` on tools/list. These routing tests hold the grant by construction.
        when(policyEngine.allowsByGrant(any(PolicyContext.class), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyBoolean(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(),
                any(), any(), any())).thenReturn(true);
        org.mockito.Mockito.lenient()
                .when(policyEngine.evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN, "manual", "auto_allow"));
        when(policyEngine.allowsResource(any(PolicyContext.class), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyBoolean())).thenReturn(true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_substitutesRunBoundCredentialTokenBeforeTransport() throws Exception {
        String token = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
        String secret = "secret-value-42";
        String runId = "11111111-1111-1111-1111-111111111111";
        String principalId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{"
                + "\"path\":\"notes.txt\",\"content\":\"Bearer " + token + "\"}},\"id\":91}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        org.mockito.Mockito.lenient()
                .when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"),
                        anyString(), eq("sess-1"), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ write, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by test"));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"),
                anyString(), eq("sess-1"), isNull(), eq("u-1"), eq(TEST_WS_UUID),
                org.mockito.ArgumentMatchers.anyList(), eq(runId), eq(principalId), isNull()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ write, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by test"));
        seedToolCache("write_file", "__system__");
        when(chatRunStatusReadService.agentPrincipalIdByRunId(runId))
                .thenReturn(java.util.Optional.of(UUID.fromString(principalId)));
        when(policyEngine.hasCurrentAgentToolCall(eq("u-1"), eq(TEST_WS_UUID),
                eq("sess-1"), eq(runId), anyString(), eq("write_file"))).thenReturn(true);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("write_file"),
                anyString(), eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), eq(false),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(),
                eq(runId), eq(principalId), isNull())).thenReturn(true);

        CredentialTokenSubstitutionService substitution = mock(CredentialTokenSubstitutionService.class);
        when(substitution.substitute(eq("write_file"), eq(body), any(CredentialTokenSubstitutionService.Context.class))
        ).thenReturn(new CredentialTokenSubstitutionService.Result(
                body.replace(token, secret), true, 1, Map.of("content", 1)));
        ReflectionTestUtils.invokeMethod(controller, "setCredentialTokenSubstitutionService", substitution);

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertNotNull(response.getBody());
        verify(substitution).substitute(eq("write_file"), eq(body),
                any(CredentialTokenSubstitutionService.Context.class));
    }

    @Test
    void proxy_enforceUnboundCredentialTargetStopsBeforeRuntimeHttp() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Fixture fixture = installDlpService(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.ENFORCE,
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingResolver.EMPTY);

            ResponseEntity<String> response = callCredentialTool(
                    fixture, credentialRemoteSearchBody("unbound.example.test", 91));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode result = objectMapper.readTree(response.getBody()).path("result");
            assertTrue(result.path("isError").asBoolean());
            assertEquals("EGRESS_CREDENTIAL_TARGET_UNBOUND",
                    result.path("structuredContent").path("code").asText());
            assertEquals(0, runtimeHits.get(),
                    "an unbound credential target must never reach the Runtime HTTP transport");
            assertNull(forwarded.get(), "the original tokenized body must not be dispatched");
            assertFalse(response.getBody().contains(SECRET));
            assertFalse(response.getBody().contains(TOKEN));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_enforceBoundCredentialTargetReachesRuntimeHttp() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Fixture fixture = installDlpService(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.ENFORCE,
                    credentialId -> java.util.Optional.of(
                            new com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingFacts(
                                    CREDENTIAL_ID, "api.example.test")));
            seedMcpDispatchMocks();

            ResponseEntity<String> response = callCredentialTool(
                    fixture, credentialRemoteSearchBody("api.example.test", 92));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertEquals(1, runtimeHits.get());
            assertNotNull(forwarded.get());
            assertTrue(forwarded.get().contains(SECRET));
            assertFalse(forwarded.get().contains(TOKEN));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_observeAndWarnStillForwardUnboundCredentialTargets() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            int expectedHits = 0;
            seedMcpDispatchMocks();
            for (com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode mode : java.util.List.of(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.OBSERVE,
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.WARN)) {
                Fixture fixture = installDlpService(
                        mode, com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingResolver.EMPTY);

                ResponseEntity<String> response = callCredentialTool(
                        fixture, credentialRemoteSearchBody("unbound.example.test", 93 + expectedHits));

                assertEquals(HttpStatus.OK, response.getStatusCode());
                expectedHits++;
                assertEquals(expectedHits, runtimeHits.get(),
                        mode + " must not suppress a credential-bearing request");
                assertTrue(forwarded.get().contains(SECRET));
                assertFalse(forwarded.get().contains(TOKEN));
            }
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_credentialSubstitutionFailureFailsClosedAndAudits() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String runId = UUID.randomUUID().toString();
            String principalId = UUID.randomUUID().toString();
            when(chatRunStatusReadService.agentPrincipalIdByRunId(runId))
                    .thenReturn(java.util.Optional.of(UUID.fromString(principalId)));
            stubInternalProxyAuthorization();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> invocation.getArgument(1));
            seedToolCache("remote_search", "__system__");
            CredentialTokenSubstitutionService unavailable =
                    mock(CredentialTokenSubstitutionService.class);
            when(unavailable.substitute(eq("remote_search"), anyString(),
                    any(CredentialTokenSubstitutionService.Context.class)))
                    .thenThrow(new IllegalStateException("substitution unavailable"));
            controller.setCredentialTokenSubstitutionService(unavailable);

            ResponseEntity<String> response = callCredentialTool(
                    new Fixture(runId, principalId),
                    credentialRemoteSearchBody("unbound.example.test", 95));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode result = objectMapper.readTree(response.getBody()).path("result");
            assertTrue(result.path("isError").asBoolean());
            assertEquals("CREDENTIAL_SUBSTITUTION_UNAVAILABLE",
                    result.path("structuredContent").path("code").asText());
            assertEquals(0, runtimeHits.get());
            assertNull(forwarded.get());
            verify(auditLogger).record(eq(TEST_SESSION_UUID), eq("remote_search"),
                    eq("tool_error"), eq("CREDENTIAL_SUBSTITUTION_UNAVAILABLE"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void normalizeRuntimeBody_usesDerivedCpVersionInClientInfo() throws Exception {
        String normalized = ReflectionTestUtils.invokeMethod(controller, "normalizeRuntimeBody",
                "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}",
                "2026-07-28");
        String expected = new com.cc01cc.p.xihe.cp.status.BuildVersion().version();

        assertEquals(expected, objectMapper.readTree(normalized)
                .path("params").path("_meta")
                .path("io.modelcontextprotocol/clientInfo").path("version").asText());
    }

    @Test
    void extractMethod_parsesJsonRpcMethod() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{},\"id\":1}";
        String method = (String) ReflectionTestUtils.invokeMethod(controller, "extractMethod", body);
        assertEquals("tools/call", method);
    }

    @Test
    void extractMethod_returnsEmptyForInvalidJson() {
        String method = (String) ReflectionTestUtils.invokeMethod(controller, "extractMethod", "invalid");
        assertEquals("", method);
    }

    @Test
    void extractToolName_parsesFromToolsCall() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"read_file\"},\"id\":1}";
        String name = (String) ReflectionTestUtils.invokeMethod(controller, "extractToolName", body);
        assertEquals("read_file", name);
    }

    @Test
    void extractToolName_returnsNullForNonToolsCall() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"initialize\",\"params\":{},\"id\":1}";
        String name = (String) ReflectionTestUtils.invokeMethod(controller, "extractToolName", body);
        assertNull(name);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallWorkspaceUiFileReadUsesUserGrantPath() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_directory\",\"arguments\":{\"path\":\"\"}},\"id\":31}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        seedToolCache("list_directory", "__system__");
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("list_directory"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any())).thenReturn(false);

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));

        // The grant deny also answers with the coded envelope.
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_GRANT_DENIED\""),
                "the refusal code must reach the wire, got: " + response.getBody());
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("list_directory"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any());
        verify(policyEngine, never()).evaluateVerdict(any(), anyString(), anyString(), anyString(),
                any(), any(), any(), anyList(), any(), any(), any());
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCannotInvokeAgentToolEvenWithAgentHeaders() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"execute_command\",\"arguments\":{}},\"id\":32}";
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("execute_command"),
                eq("caller_tool_denied"), anyString());
    }

    /**
     * A USER token must get PAST the user-token gate for `get_file_info`.
     *
     * <p>The proof is that the grant/policy path runs at all: a call rejected at the allow-list
     * check (`caller_tool_denied`) never reaches `allowsByGrant` and writes no audit row naming
     * `request`. The verdict is stubbed DENY so the test stops before dispatch — reaching policy
     * with ALLOW would really call the Runtime. {@code request} is the allow-side trace: it is
     * written for every call that clears the gate, in addition to the `deny` row after a DENY.
     */
    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCanInvokeGetFileInfoPastTheUserGate() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"get_file_info\",\"arguments\":{\"path\":\"a.md\"}},\"id\":41}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        seedToolCache("get_file_info", "__system__");
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("get_file_info"), anyString(),
                anyString(), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.DENY, "task-86-test-deny",
                        PolicyLayer.BUILTIN, "manual", "denied by test"));

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));

        // The call cleared the user-token gate and travelled the real user-direct path.
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("get_file_info"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any());
        assertNotNull(response.getBody());
        // ④ allow-side trace: every gated call records `request` before the verdict runs.
        verify(auditLogger).record(eq("mcp-init"), eq("get_file_info"), eq("request"), eq(body));
        verify(auditLogger).record(eq("mcp-init"), eq("get_file_info"), eq("deny"), anyString());
        // The gate denial must be gone; if the allow-list loses get_file_info again this flips.
        verify(auditLogger, never()).record(anyString(), eq("get_file_info"),
                eq("caller_tool_denied"), anyString());
    }

    /**
     * A read-only tool that is NOT on the user-token allow-list stays denied.
     *
     * <p>`glob` is the sharpest witness: it is read-only and `VIEWER_READ_ONLY_TOOLS` admits it,
     * yet it can walk a whole workspace tree, so it must not be user-direct callable. This pins
     * that "read-only" alone is not sufficient — the user-token surface is its own decision.
     */
    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCannotInvokeReadOnlyToolOutsideWorkspaceAllowList() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"glob\",\"arguments\":{\"pattern\":\"**/*.md\"}},\"id\":42}";

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("glob"),
                eq("caller_tool_denied"), anyString());
    }

    /**
     * The user-direct workspace tool surface is a SECURITY boundary,
     * so it is asserted as an exact set rather than "contains get_file_info".
     *
     * <p>RATIONALE FOR THE BRITTLENESS: this is deliberately a change-detector. `get_file_info`
     * came to be missing here precisely because the three lists (this one, VIEWER_READ_ONLY_TOOLS,
     * GATEWAY_PUBLIC_TOOLS) drifted apart with nobody comparing them. Adding `glob`, `grep` or
     * `watch_directory` must cost a failing test and an explicit argument, not a silent
     * one-word diff inside an unrelated change.
     */
    @Test
    void userWorkspaceFileToolAllowListIsExactlyTheReviewedSet() {
        Object raw = ReflectionTestUtils.getField(controller, "USER_WORKSPACE_FILE_TOOLS");
        assertNotNull(raw, "USER_WORKSPACE_FILE_TOOLS must exist");
        assertEquals(
                Set.of("list_directory", "read_file", "read_file_range", "get_file_info",
                        "write_file", "delete_file", "move_file", "copy_file", "mkdir"),
                raw,
                "the user-token workspace tool surface changed; every addition is a separate"
                        + " security decision (task-86) and must be argued on the card");
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallAgentWithoutApplicationSessionIsRejectedBeforeGrantEvaluation() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":33}";

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                internalAccessContext(TEST_WS_UUID, "u-1", null));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"MCP_BUDGET_SESSION_PATH_REQUIRED\""),
                "the budget-attribution refusal code must reach the wire, got: " + response.getBody());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("read_file"),
                eq("agent_session_required"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallRecordsPlainArgumentsPreviewNotTheJsonRpcEnvelope() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":35}";
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        when(policyEngine.hasCurrentAgentToolCall("u-1", TEST_WS_UUID, "sess-1",
                runId, toolCallId, "read_file")).thenReturn(false);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        seedToolCache("read_file", "__system__");

        ReflectionTestUtils.invokeMethod(controller, "handleToolsCall", TEST_WS_UUID, body, headers,
                "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        // The preview must be a pure argument object (matching McpRelayToolRecorder on the Agent
        // event side), never the whole JSON-RPC envelope — two shapes would keep deriveSpawnContent
        // from ever reaching the budget gate.
        ArgumentCaptor<String> previewCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpInvocationService).openAgentInvocation(eq(runId), eq(toolCallId), eq("read_file"),
                isNull(), previewCaptor.capture());
        assertEquals("{\"path\":\"a.md\"}", previewCaptor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallRejectsAgentWithoutDurableRunToolCallBeforePolicy() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":34}";
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        when(policyEngine.hasCurrentAgentToolCall("u-1", TEST_WS_UUID, "sess-1",
                runId, toolCallId, "read_file")).thenReturn(false);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        seedToolCache("read_file", "__system__");

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        // 2026-11-04: a pre-dispatch refusal answers with the coded tool-result envelope. This one is
        // TOOL_CONTEXT_MISMATCH (not TOOL_GRANT_DENIED): the call context is wrong, so retrying the
        // same run/tool-call ids cannot succeed and the caller must not be told to ask for a grant.
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"isError\":true"),
                "a refused call is still an error result, got: " + response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_CONTEXT_MISMATCH\""),
                "the context-mismatch code must reach the wire, got: " + response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_CONTEXT_MISMATCH"),
                "the model-visible text stays 'Tool error: CODE', got: " + response.getBody());
        // Pre-dispatch invariant: the invocation row is opened *before* the gate by design (it is what
        // the gate validates against), but nothing downstream of it may be touched — no lineage
        // reservation, no grant evaluation, no approval row, no dispatch.
        verifyNoInteractions(lineageInvocationService);
        verify(policyEngine, never()).allowsByGrant(any(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyBoolean(), anyList(), anyList(), any(), any(), any());
        verifyNoInteractions(mcpServerRepository, approvalService);
        // The internal audit action keeps its own name (the wire code is a separate concern).
        verify(auditLogger).record(eq("sess-1"), eq("read_file"),
                eq("agent_tool_call_context_rejected"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void problemResponseReusesRequestIdFilterCorrelationId() throws Exception {
        String requestId = "req-\"\\-0420";
        String detail = "detail \"quoted\" \\ path\nnext";
        MDC.put(com.cc01cc.p.xihe.cp.logging.RequestIdFilter.MDC_KEY, requestId);
        try {
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "problem", HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
            JsonNode body = objectMapper.readTree(response.getBody());

            assertEquals(requestId, response.getHeaders().getFirst("X-Request-Id"));
            assertEquals(requestId, body.get("requestId").asText());
            assertEquals(detail, body.get("detail").asText());
            assertEquals(403, body.get("status").asInt());
        } finally {
            MDC.remove(com.cc01cc.p.xihe.cp.logging.RequestIdFilter.MDC_KEY);
        }
    }

    @Test
    void policyDecision_allow_returnsCorrectResult() {
        PolicyEngine.PolicyDecision decision = PolicyEngine.PolicyDecision.allow();
        assertEquals(PolicyEngine.PolicyDecision.PolicyResult.ALLOW, decision.getResult());
    }

    @Test
    void policyDecision_deny_returnsCorrectResult() {
        PolicyEngine.PolicyDecision decision = PolicyEngine.PolicyDecision.deny("not allowed");
        assertEquals(PolicyEngine.PolicyDecision.PolicyResult.DENY, decision.getResult());
        assertEquals("not allowed", decision.getReason());
    }

    // The logical MCP is stateless: CP does not sign or verify session ids, so no
    // signSessionId/verifySessionId case exists here.

    // Table-backed serverIds take the remote path. An id that is neither a remote
    // row nor an enabled stdio row must fail before dispatch; a stale Runtime cache
    // is not a registration authority.
    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_remoteServer_usesRemotePath() throws Exception {
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));

        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()).toString(), body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertTrue(resp.getBody().contains("REMOTE_MCP_UNAVAILABLE"),
                "table-backed serverId must take the remote branch, got: " + resp.getBody());
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_unknownServer_failsClosedBeforeDispatch() throws Exception {
        when(mcpServerRepository.findById(java.util.UUID.nameUUIDFromBytes("ghost".getBytes()))).thenReturn(java.util.Optional.empty());
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "ghost"))
                .thenReturn(java.util.Optional.empty());

        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, "ghost", body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("MCP_SERVER_NOT_REGISTERED",
                objectMapper.readTree(resp.getBody()).path("code").asText());
        assertFalse(resp.getBody().contains("RUNTIME_UNAVAILABLE"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_disabledStdioServerFailsClosedBeforeDispatch() throws Exception {
        when(mcpServerRepository.findById(java.util.UUID.nameUUIDFromBytes("disabled".getBytes())))
                .thenReturn(java.util.Optional.empty());
        com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer disabled =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                        TEST_WS_UUID, "disabled", objectMapper.createObjectNode());
        disabled.setEnabled(false);
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "disabled"))
                .thenReturn(java.util.Optional.of(disabled));

        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, "disabled", body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("MCP_SERVER_NOT_REGISTERED",
                objectMapper.readTree(resp.getBody()).path("code").asText());
    }

    // `initialize` does not exist in the 2026-07-28 generation, so the body negotiates
    // 2025-11-25. The response header must echo that body version instead of the stateless
    // surface constant.
    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_initialize_echoesNegotiatedVersionInHeader() throws Exception {
        String responseJson = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                + "\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                + "\"serverInfo\":{\"name\":\"fake-runtime\",\"version\":\"1.0\"}}}";
        com.sun.net.httpserver.HttpServer stub = stubRuntime(responseJson);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-11-25\"},\"id\":1}";
            ResponseEntity<String> resp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "forwardToRuntime", TEST_WS_UUID, null, body,
                    new HttpHeaders(), "mcp-init", accessContext(TEST_WS_UUID, "u-1"));

            assertEquals(HttpStatus.OK, resp.getStatusCode());
            JsonNode result = objectMapper.readTree(resp.getBody()).path("result");
            String bodyVersion = result.path("protocolVersion").asText();
            assertEquals("2025-11-25", bodyVersion);
            assertEquals(bodyVersion, resp.getHeaders().getFirst("MCP-Protocol-Version"),
                    "initialize header must match the negotiated body version");
        } finally {
            stub.stop(0);
        }
    }

    // `server/discover` advertises the stateless generation in `result.supportedVersions`
    // (newest first); the header must use that same value.
    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_serverDiscover_echoesNewestSupportedVersionInHeader() throws Exception {
        String responseJson = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{"
                + "\"resultType\":\"complete\","
                + "\"supportedVersions\":[\"2026-07-28\",\"2025-11-25\"],"
                + "\"capabilities\":{},\"ttlMs\":0,\"cacheScope\":\"private\"}}";
        com.sun.net.httpserver.HttpServer stub = stubRuntime(responseJson);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"server/discover\",\"id\":2,\"params\":{}}";
            ResponseEntity<String> resp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "forwardToRuntime", TEST_WS_UUID, null, body,
                    new HttpHeaders(), "mcp-init", accessContext(TEST_WS_UUID, "u-1"));

            assertEquals(HttpStatus.OK, resp.getStatusCode());
            JsonNode versions = objectMapper.readTree(resp.getBody())
                    .path("result").path("supportedVersions");
            String newest = versions.get(0).asText();
            assertEquals("2026-07-28", newest);
            assertEquals(newest, resp.getHeaders().getFirst("MCP-Protocol-Version"),
                    "discover header must match the first supported version");
        } finally {
            stub.stop(0);
        }
    }

    private record Fixture(String runId, String principalId) {
    }

    private static Object accessContext(String wsId, String userId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, null, false);
    }

    private static Object accessContextWithSession(String wsId, String userId, String sessionId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, sessionId, false);
    }

    private static Object internalAccessContext(String wsId, String userId, String sessionId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, sessionId, true);
    }

    // tools/list merges remote tools and records the alias; tools/call resolves the alias to the
    // backend name and reaches the fake directly. The Runtime is stubbed by a JDK HttpServer.
    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_mergesRemoteToolsAndCallReachesFake() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        // tools/list fails closed when the system catalog is unreachable, so this merge test
        // must serve a valid (empty) system catalog.
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] bytes = "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.createContext("/internal/v1/runtime/remote-mcp/" + TEST_WS_UUID + "/"
                + java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()) + "/call", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            String resp = req.contains("\"listTools\":true")
                    ? "{\"tools\":[{\"name\":\"fake_echo\",\"description\":\"Echo\",\"inputSchema\":{\"type\":\"object\"}}]}"
                    : "{\"content\":[{\"type\":\"text\",\"text\":\"wire-ok\"}]}";
            byte[] bytes = resp.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());

            com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                    new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(
                            TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
            server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
            server.setEnabled(true);
            server.setAuthMode("no-auth");
            when(mcpServerRepository.findByWorkspaceIdAndEnabledTrue(TEST_WS_UUID))
                    .thenReturn(java.util.List.of(server));
            when(mcpServerRepository.findById(server.getId()))
                    .thenReturn(java.util.Optional.of(server));
            when(stdioServerRepository.findByWorkspaceIdOrderByNameAsc(TEST_WS_UUID))
                    .thenReturn(java.util.List.of());
            when(aliasRepository.findByWorkspaceId(java.util.UUID.fromString(TEST_WS_UUID))).thenReturn(java.util.List.of());
            when(aliasRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            Object access = accessContext(TEST_WS_UUID, "u-1");
            String listBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":2,\"params\":{}}";
            org.springframework.http.ResponseEntity<String> listResp =
                    (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                            controller, "handleToolsList", TEST_WS_UUID, listBody,
                            new org.springframework.http.HttpHeaders(), "sess-1", access);
            assertNotNull(listResp);
            assertTrue(listResp.getBody().contains("fake_echo"),
                    "merged list must contain the remote tool");
            // Stateless generation: the merged response must echo the caller's id and carry the
            // required modern result fields, or the client drops it as an unknown/late id and waits forever.
            assertTrue(listResp.getBody().contains("\"id\":2"),
                    "merged list must echo the caller's JSON-RPC id, got: " + listResp.getBody());
            assertTrue(listResp.getBody().contains("\"resultType\":\"complete\""),
                    "modern result must carry resultType, got: " + listResp.getBody());
            assertTrue(listResp.getBody().contains("\"cacheScope\":\"private\""),
                    "modern result must carry cacheScope, got: " + listResp.getBody());
            // The first merge persists the alias into the timeout mapping; a later tools/list must
            // keep publishing the remote tool instead of treating the cached mapping as
            // "already in this response".
            org.springframework.http.ResponseEntity<String> secondListResp =
                    (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                            controller, "handleToolsList", TEST_WS_UUID, listBody,
                            new org.springframework.http.HttpHeaders(), "sess-1", access);
            assertNotNull(secondListResp);
            assertTrue(secondListResp.getBody().contains("fake_echo"),
                    "second tools/list must still publish the remote tool, got: " + secondListResp.getBody());
            org.mockito.Mockito.verify(aliasRepository, org.mockito.Mockito.atLeastOnce()).save(
                    org.mockito.ArgumentMatchers.argThat(a ->
                            "fake_echo".equals(
                                    ((com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias) a).getIssuedName())));

            String callBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"fake_echo\",\"arguments\":{}},\"id\":2}";
            org.springframework.http.HttpHeaders agentHeaders = new org.springframework.http.HttpHeaders();
            agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
            agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
            org.springframework.http.ResponseEntity<String> callResp =
                    (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                            controller, "handleToolsCall", TEST_WS_UUID, callBody,
                            agentHeaders, "sess-1",
                            internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
            assertNotNull(callResp);
            assertTrue(callResp.getBody().contains("wire-ok"),
                    "remote call must reach Fake, got: " + callResp.getBody());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_remoteFailure_carriesPerServerDiagnostics() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        // The system catalog must stay reachable or tools/list fails closed.
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] bytes = "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        // A remote server whose Runtime forward reports the protocol-not-acceptable code.
        stub.createContext("/internal/v1/runtime/remote-mcp/" + TEST_WS_UUID + "/"
                + java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()) + "/call", exchange -> {
            String body = "{\"type\":\"https://xihe.dev/problems/remote_mcp_protocol_not_acceptable\","
                    + "\"title\":\"Remote MCP request failed\",\"status\":502,"
                    + "\"code\":\"REMOTE_MCP_PROTOCOL_NOT_ACCEPTABLE\",\"category\":\"protocol\","
                    + "\"upstreamStatus\":406,\"detail\":\"Remote MCP request failed\",\"requestId\":\"r1\"}";
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
            exchange.sendResponseHeaders(502, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());

            com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                    new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(
                            TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
            server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
            server.setEnabled(true);
            server.setAuthMode("no-auth");
            when(mcpServerRepository.findByWorkspaceIdAndEnabledTrue(TEST_WS_UUID))
                    .thenReturn(java.util.List.of(server));
            when(stdioServerRepository.findByWorkspaceIdOrderByNameAsc(TEST_WS_UUID))
                    .thenReturn(java.util.List.of());
            when(aliasRepository.findByWorkspaceId(java.util.UUID.fromString(TEST_WS_UUID)))
                    .thenReturn(java.util.List.of());
            when(aliasRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            Object access = accessContext(TEST_WS_UUID, "u-1");
            String listBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":2,\"params\":{}}";
            ResponseEntity<String> listResp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, listBody,
                    new HttpHeaders(), "sess-1", access);
            assertNotNull(listResp);
            String json = listResp.getBody();
            assertTrue(json.contains("\"diagnostics\""),
                    "partial remote failure must surface diagnostics, got: " + json);
            assertTrue(json.contains("protocol_not_acceptable"), json);
            assertTrue(json.contains("\"upstreamStatus\":406"), json);
            assertTrue(json.contains(server.getId().toString()), json);
            assertTrue(json.contains("\"serverName\":\"deepwiki\""), json);
            assertFalse(json.contains("fake_echo"),
                    "a failed remote server must not contribute tools, got: " + json);
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_remoteRecovery_republishesToolsAndClearsDiagnostics() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));

        java.util.concurrent.atomic.AtomicBoolean failing = new java.util.concurrent.atomic.AtomicBoolean(true);
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] bytes = "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.createContext("/internal/v1/runtime/remote-mcp/" + TEST_WS_UUID + "/"
                + java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()) + "/call", exchange -> {
            String body = failing.get()
                    ? "{\"status\":502,\"code\":\"REMOTE_MCP_DNS_FAILED\",\"category\":\"dns\","
                            + "\"detail\":\"Remote MCP request failed\",\"requestId\":\"r2\"}"
                    : "{\"tools\":[{\"name\":\"fake_echo\",\"description\":\"Echo\","
                            + "\"inputSchema\":{\"type\":\"object\"}}]}";
            int status = failing.get() ? 502 : 200;
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());

            com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                    new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(
                            TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
            server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
            server.setEnabled(true);
            server.setAuthMode("no-auth");
            when(mcpServerRepository.findByWorkspaceIdAndEnabledTrue(TEST_WS_UUID))
                    .thenReturn(java.util.List.of(server));
            when(stdioServerRepository.findByWorkspaceIdOrderByNameAsc(TEST_WS_UUID))
                    .thenReturn(java.util.List.of());
            when(aliasRepository.findByWorkspaceId(java.util.UUID.fromString(TEST_WS_UUID)))
                    .thenReturn(java.util.List.of());
            when(aliasRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            Object access = accessContext(TEST_WS_UUID, "u-1");
            String listBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":2,\"params\":{}}";
            ResponseEntity<String> first = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, listBody,
                    new HttpHeaders(), "sess-1", access);
            assertNotNull(first);
            assertTrue(first.getBody().contains("\"diagnostics\""), first.getBody());
            assertTrue(first.getBody().contains("dns_failed"), first.getBody());
            assertFalse(first.getBody().contains("fake_echo"), first.getBody());

            failing.set(false);
            ResponseEntity<String> second = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, listBody,
                    new HttpHeaders(), "sess-1", access);
            assertNotNull(second);
            assertTrue(second.getBody().contains("fake_echo"),
                    "recovered remote must republish its tools, got: " + second.getBody());
            assertFalse(second.getBody().contains("\"diagnostics\""),
                    "clean generations carry no diagnostics, got: " + second.getBody());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_requireApproval_failsClosedBeforeRuntimeForward() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797979"))));

        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());

        Object access = internalAccessContext(TEST_WS_UUID, "u-1", "sess-1");
        // User-direct calls (no agent headers) bypass the approval gate, so an EMPTY header set
        // does not 409. This test guards the Agent path — it must carry the run header the way the
        // real Agent does (mcp_client ApprovalMCPInterceptor).
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", access);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"APPROVAL_REQUIRED\""));
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        // An undecided ASK dispatch must not invent a verdict snapshot.
        verifyNoInteractions(mcpInvocationService);
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_applyPatch_requiresApprovalBeforeRuntimeForward() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"apply_patch\",\"arguments\":{"
                + "\"patches\":[{\"path\":\"new.md\",\"expectedHash\":\"\","
                + "\"hunks\":[{\"before\":\"\",\"after\":\"new\"}]}]}},\"id\":12}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("apply_patch"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("apply_patch"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797980"))));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("apply_patch")))
                .thenReturn(new ToolFaceRegistry.Face(ToolFaceRegistry.ACTION_WRITE, ToolShape.STRUCTURED));
        seedToolCache("apply_patch", "__system__");

        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"APPROVAL_REQUIRED\""));
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_sessionFingerprintHitSkipsTheApprovalGate() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":8}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        when(approvalService.tryReuseSessionGrant(eq("sess-1"), eq(TEST_WS_UUID),
                eq("write_file"), anyString())).thenReturn(true);

        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        // The hit dispatches (runtime is unreachable in a unit test, but not the 409 gate).
        assertNotEquals(HttpStatus.CONFLICT, response.getStatusCode());
        verify(approvalService).tryReuseSessionGrant(eq("sess-1"), eq(TEST_WS_UUID),
                eq("write_file"), anyString());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_gateCreatesPendingRowAndReturnsJsonRpcApprovalFrame() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        ChatApproval row = new ChatApproval(
                "77000000-0000-0000-0000-000000000001",
                TEST_WS_UUID,
                "sess-1",
                "u-1",
                TEST_WS_UUID,
                "write_file",
                "Execute write_file",
                "preview",
                "pending",
                Instant.now().plusSeconds(300));
        when(approvalService.recordGatePending(eq("sess-1"), eq(TEST_WS_UUID), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(row)));
        when(approvalService.livePayload(row))
                .thenReturn(Map.of("requestId", row.getRequestId().toString(), "state", "pending"));

        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(org.springframework.http.MediaType.APPLICATION_JSON,
                response.getHeaders().getContentType());
        JsonNode frame = objectMapper.readTree(response.getBody());
        assertEquals("2.0", frame.get("jsonrpc").asText());
        assertEquals(7, frame.get("id").asInt());
        assertEquals("APPROVAL_REQUIRED", frame.get("error").get("message").asText());
        JsonNode data = frame.get("error").get("data");
        assertEquals("APPROVAL_REQUIRED", data.get("code").asText());
        assertEquals(row.getRequestId().toString(), data.get("approvalRequestId").asText());
        assertEquals("write_file", data.get("tool").asText());
        assertEquals(row.getExpiresAt().toString(), data.get("expiresAt").asText());
        assertEquals("X-Xihe-Approval-Request-Id", data.get("retryHeader").asText());
        assertEquals("/api/v1/chat/runs/" + TEST_WS_UUID, data.get("statusUrl").asText());
        verify(sseEmitterManager).send(eq("sess-1"), eq("approval_request"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_gateAnswererRejectReturnsTerminalJsonRpcDenialWithoutCard() throws Exception {
        // A row the chain rejected at creation can never be answered — the gate must not emit the
        // -32003 approval signal (the Agent would register a waiter nobody can answer), must not
        // push a card, and must answer with a plain fail-closed JSON-RPC denial.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        ChatApproval rejected = new ChatApproval(
                "77000000-0000-0000-0000-000000000002",
                TEST_WS_UUID,
                "sess-1",
                "u-1",
                TEST_WS_UUID,
                "write_file",
                "Execute write_file",
                "preview",
                "rejected",
                Instant.now().plusSeconds(300));
        rejected.setApproved(false);
        rejected.setDecisionKind("reject");
        when(approvalService.recordGatePending(eq("sess-1"), eq(TEST_WS_UUID), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.rejected(rejected)));

        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(org.springframework.http.MediaType.APPLICATION_JSON,
                response.getHeaders().getContentType());
        JsonNode frame = objectMapper.readTree(response.getBody());
        assertEquals("2.0", frame.get("jsonrpc").asText());
        assertEquals(7, frame.get("id").asInt());
        assertNotEquals(-32003, frame.get("error").get("code").asInt(), "never the approval signal code");
        assertEquals("APPROVAL_REJECTED", frame.get("error").get("message").asText());
        JsonNode data = frame.get("error").get("data");
        assertEquals("APPROVAL_REJECTED", data.get("code").asText());
        assertEquals(rejected.getRequestId().toString(), data.get("approvalRequestId").asText());
        assertFalse(data.has("retryHeader"));
        assertFalse(data.has("statusUrl"));
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("approval_request"), any());
        verify(approvalService, never()).livePayload(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_userDirectWorkspaceMutation_bypassesApprovalGate() throws Exception {
        // A workspace user mutation without any agent headers is UI-confirmed, not Agent-gated —
        // the gate must let it pass (the MCP invocation records the direct-user source); no
        // APPROVAL_REQUIRED 409.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":9}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797981"))));

        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());

        Object access = accessContext(TEST_WS_UUID, "u-1");
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                new HttpHeaders(), "sess-1", access);

        // A direct user (no run headers) has no run responder to resolve; the dispatch still
        // reaches the transport and fails closed on the unreachable Runtime.
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode(),
                "the user-direct call must dispatch, not open the approval gate");
        assertEquals("RUNTIME_UNAVAILABLE",
                objectMapper.readTree(response.getBody()).path("code").asText());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_grantDenied_doesNotEvaluateApproval() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":10}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(), anyList(), any(), any(), any())).thenReturn(false);
        seedToolCache("write_file", "__system__");

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                new HttpHeaders(), "sess-1", accessContext(TEST_WS_UUID, "u-1"));

        // The authorization deny answers with the tool-result envelope (HTTP 200 + isError + code),
        // not a bare 403 — the SDK turns a bare HTTP error into the generic "Server returned an
        // error response", which leaves the caller without a code.
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_GRANT_DENIED\""),
                "the refusal code must reach the wire, got: " + response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_GRANT_DENIED"),
                "the model-visible text stays 'Tool error: CODE', got: " + response.getBody());
        verify(policyEngine, never()).evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), anyList(), any(), any(), any());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        // First leg: the deny is announced on the session stream, with the
        // {tool, reason} payload as part of the contract. "never approval_required" alone cannot
        // tell "denied" from "no SSE at all", so the positive half is pinned with its literals.
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_denied"),
                eq(Map.of("tool", "write_file", "reason", "authorization grant denied")));
        // Second leg plus the grant-miss row of the audit table: the detail is a literal, not
        // "some string" — a reader of the record uses it to tell this refusal from a policy deny.
        verify(auditLogger).record(eq("sess-1"), eq("write_file"),
                eq("authorization_grant_denied"), eq("no matching grant or workspace membership"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_internalAgentWithDurableContextDoesNotUseUserOnlyGrant() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":11}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "ask", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        HttpHeaders headers = durableToolCallHeaders();
        String runId = headers.getFirst("X-Chat-Run-Id");
        when(approvalService.recordGatePending(eq("sess-1"), eq(runId), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797982"))));

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                headers, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        org.mockito.ArgumentCaptor<Boolean> userOnly = org.mockito.ArgumentCaptor.forClass(Boolean.class);
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), userOnly.capture(), anyList(), anyList(), any(), any(), any());
        assertFalse(userOnly.getValue(), "internal service identity, not missing headers, selects Agent path");
        verify(approvalService).recordGatePending(any(), any(), any(), any(), any(), any(), any());
    }

    // Attribution falls back run → NULL, never onto the Session's PRIMARY row. A run without a
    // stamp therefore has no identity to authorize with, so the CP-owned tool branches must refuse
    // instead of borrowing the Session column.

    @Test
    void skillReadIsRefusedWhenTheRunCarriesNoAgentPrincipal() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.<java.util.UUID>empty());
        seedToolCache("skill_read", "__cp__");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"skill_read\","
                + "\"arguments\":{\"skill\":\"" + java.util.UUID.randomUUID() + "\"}},\"id\":21}";

        ResponseEntity<String> response = invokeToolsCallAsAgent(body);

        assertRefusedForUnstampedRun(response);
    }

    @Test
    void acquireCredentialIsRefusedWhenTheRunCarriesNoAgentPrincipal() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.<java.util.UUID>empty());
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"acquire_credential\",\"arguments\":{\"credentialId\":\""
                + java.util.UUID.randomUUID() + "\",\"reason\":\"deny path probe\"}},\"id\":22}";

        ResponseEntity<String> response = invokeToolsCallAsAgent(body);

        assertRefusedForUnstampedRun(response);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<String> invokeToolsCallAsAgent(String body) throws Exception {
        return (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                durableToolCallHeaders(), "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
    }

    private static void assertRefusedForUnstampedRun(ResponseEntity<String> response) throws Exception {
        // MCP tools/call reports a refusal inside the JSON-RPC result, not through the HTTP status:
        // the call itself was served and the *tool* reported isError. Asserting 403 here would pass
        // on a transport failure while hiding whether the branch was reached at all.
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var problem = new tools.jackson.databind.ObjectMapper().readTree(response.getBody())
                .path("result");
        assertTrue(problem.path("isError").asBoolean(),
                "an unstamped run must surface as a tool error, never as a successful call");
        // The responder gate refuses before the CP-owned branch can return its own FORBIDDEN
        // detail; assert the observed coded refusal while keeping the branch pin in the
        // dispatch-level tests.
        assertEquals("TOOL_GRANT_DENIED", problem.path("structuredContent").path("code").asText());
    }

    private static HttpHeaders durableToolCallHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "11111111-1111-1111-1111-111111111111");
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", "33333333-3333-3333-3333-333333333333");
        return headers;
    }

    private static ChatApproval stubApproval(String requestId) {
        return new ChatApproval(requestId, TEST_WS_UUID, "sess-1", "u-1", TEST_WS_UUID,
                "write_file", "Execute tool", "preview", "pending",
                Instant.now().plusSeconds(300));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_allowPathAttachesSafePolicySummaryToMcpInvocation() throws Exception {
        // The final verdict snapshot belongs to the MCP invocation, never raw arguments.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":11}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("read_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ read, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by read rules"));
        seedToolCache("read_file", "__system__");

        UUID invocationId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(UUID.randomUUID()));

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":11}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
            verify(mcpInvocationService).attachPolicySummary(eq(invocationId), summary.capture());

            JsonNode root = objectMapper.readTree(summary.getValue());
            Set<String> keys = new HashSet<>();
            root.propertyNames().forEach(keys::add);
            assertEquals(SafePolicySummary.POLICY_KEYS, keys);
            assertEquals(Set.of("effect", "sourceLayer", "matchedRule", "reason", "mode",
                    "allowedBy", "actionClass", "shape", "reused"), keys);
            assertEquals("allow", root.get("effect").asText());
            assertEquals("builtin", root.get("sourceLayer").asText());
            assertEquals("{ read, \"*\", allow }", root.get("matchedRule").asText());
            assertEquals("manual", root.get("mode").asText());
            assertEquals("read", root.get("actionClass").asText());
            assertEquals("structured", root.get("shape").asText());
            assertTrue(root.get("allowedBy").isNull());
            assertTrue(root.get("reused").isNull(), "reuse is not applicable to a rule allow");
            assertFalse(summary.getValue().contains("secret-body-marker"),
                    "raw request content must never reach the verdict snapshot");
            assertFalse(summary.getValue().contains("arguments"));
            assertFalse(summary.getValue().contains("details"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_autoAllowRecordsAllowedByMarker() throws Exception {
        // Auto-mode allows carry `allowed_by` (auto@<layer>) for audit.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":13}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }",
                        PolicyLayer.SESSION, "auto", "requires approval for domain write")
                        .allowedByMode("auto@SESSION"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("write_file")))
                .thenReturn(new ToolFaceRegistry.Face("write", ToolShape.STRUCTURED));
        seedToolCache("write_file", "__system__");

        UUID invocationId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(UUID.randomUUID()));

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":13}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
            verify(mcpInvocationService).attachPolicySummary(eq(invocationId), summary.capture());
            JsonNode root = objectMapper.readTree(summary.getValue());
            assertEquals("allow", root.get("effect").asText());
            assertEquals("session", root.get("sourceLayer").asText());
            assertEquals("auto", root.get("mode").asText());
            assertEquals("auto@session", root.get("allowedBy").asText());
            assertEquals("write", root.get("actionClass").asText());
            assertFalse(summary.getValue().contains("secret-body-marker"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_denyPath_createsNoItemAndNoVerdictSnapshot() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":12}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.DENY, "{ write, \"**\", deny }",
                        PolicyLayer.INSTANCE, "manual", "denied by { write, \"**\", deny } (write)"));
        seedToolCache("write_file", "__system__");

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        // A policy DENY answers with the coded tool-result envelope, not a bare 403 (the SDK would
        // turn that into an opaque "Server returned an error response").
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_GRANT_DENIED"),
                "a policy deny must be coded, got: " + response.getBody());
        // A blocked call has no dispatch, so it must not create an invocation attempt or snapshot.
        verifyNoInteractions(mcpInvocationService);
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_denied"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_approvalGrantFailure_neverDispatchesOrAttaches() throws Exception {
        // An approval-path failure must not fabricate a dispatch,
        // or a verdict snapshot.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":15}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }",
                        PolicyLayer.BUILTIN, "manual", "mutation requires approval"));
        when(approvalService.consumeApprovedGrant(anyString(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("approval store unavailable"));
        seedToolCache("write_file", "__system__");

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Xihe-Approval-Request-Id", "grant-1");

        assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1")));
        verifyNoInteractions(mcpInvocationService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_missingInvocationStillDispatchesWithoutAttempt() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":14}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            // A missing MCP invocation is bookkeeping-only; it must not block dispatch.
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":14}";

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            // The record lookup runs once for budget attribution and once for dispatch start;
            // both are bookkeeping-only and must survive a missing invocation.
            verify(mcpInvocationService, org.mockito.Mockito.times(2))
                    .findAgentInvocation(anyString(), anyString());
            verify(mcpInvocationService, never()).startDispatchAttempt(any(), anyString());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_matchingApprovalGrant_forwardsToRuntimeOnce() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":8}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.consumeApprovedGrant(
                eq("grant-1"), eq("u-1"), eq(TEST_WS_UUID), eq("sess-1"), eq("write_file"), eq(body)))
                .thenReturn(true);
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());

        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":8}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Object access = internalAccessContext(TEST_WS_UUID, "u-1", "sess-1");
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Xihe-Approval-Request-Id", "grant-1");
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1", access);

            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(approvalService).consumeApprovedGrant(
                    "grant-1", "u-1", TEST_WS_UUID, "sess-1", "write_file", body);
        } finally {
            stub.stop(0);
        }
    }

    // ── per-call producer (run payload + inbound header adopt/strip) ──────────

    @SuppressWarnings("unchecked")
    private void seedToolCache(String tool, String serverId) {
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of(tool, serverId)));
        timestamps.put(TEST_WS_UUID, Instant.now());
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolTimeoutPayload_perCallOverridesConfigAndShipsRawValues() {
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        server.setToolTimeoutS(15);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        seedToolCache("fake_echo", server.getId().toString());

        Map<String, Object> payload = toolTimeoutService.toolTimeoutPayload(
                TEST_WS_UUID, "u-1", Map.of("fake_echo", 25, "execute_command", 25));

        Map<String, Object> waits = (Map<String, Object>) payload.get("toolWaits");
        Map<String, Object> origins = (Map<String, Object>) payload.get("toolWaitOrigins");
        // 映射内的工具：per-call 压制 config（15 → 25），Agent 等待 = 25 + 4。
        assertEquals(29L, ((Number) waits.get("fake_echo")).longValue());
        assertEquals("per-call", origins.get("fake_echo"));
        // 映射外的工具（冷缓存 / 系统工具）：per-call 条目仍显式下发，不落回系统工具统一值。
        assertEquals(29L, ((Number) waits.get("execute_command")).longValue());
        assertEquals("per-call", origins.get("execute_command"));
        // 原始 per-call 值随 payload 下发，供 Agent 随工具调用附带入站头。
        assertEquals(25, ((Number) ((Map<String, Object>) payload.get("toolTimeouts"))
                .get("execute_command")).intValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolTimeoutPayload_withoutPerCallOmitsRawKey() {
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        server.setToolTimeoutS(15);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        seedToolCache("fake_echo", server.getId().toString());

        Map<String, Object> payload = toolTimeoutService.toolTimeoutPayload(TEST_WS_UUID, "u-1", Map.of());

        Map<String, Object> waits = (Map<String, Object>) payload.get("toolWaits");
        Map<String, Object> origins = (Map<String, Object>) payload.get("toolWaitOrigins");
        assertEquals(19L, ((Number) waits.get("fake_echo")).longValue());
        assertEquals("config", origins.get("fake_echo"));
        assertFalse(payload.containsKey("toolTimeouts"));
        assertEquals("full", payload.get("budgetCoverage"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolTimeoutPayload_oversizedLegacyConfigFallsBackToDefault() {
        // The database budget and the per-call value share the same 30s ceiling; a 90s value from a
        // larger ceiling does not apply — it warns and falls back to the 30s code default rather
        // than silently truncating to 30 while still naming source=90.
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        server.setToolTimeoutS(90);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        seedToolCache("fake_echo", server.getId().toString());

        Map<String, Object> payload = toolTimeoutService.toolTimeoutPayload(TEST_WS_UUID, "u-1", Map.of());

        // 无有效配置行 → 不下发 per-tool 条目，Agent 回落系统工具统一值（预算默认 30 + 4）。
        assertEquals(34L, ((Number) payload.get("systemToolWait")).longValue());
        Object waitsRaw = payload.get("toolWaits");
        Map<String, Object> waits = waitsRaw == null
                ? Map.of() : (Map<String, Object>) waitsRaw;
        assertFalse(waits.containsKey("fake_echo"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_perCallHeaderAdoptedAndUpstreamTimeoutHeadersStripped() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");

        final String[] outboundTimeout = new String[1];
        final String[] outboundOrigin = new String[1];
        final String[] leakedPerCall = new String[1];
        final String[] outboundToolCallId = new String[1];
        final String[] outboundRunId = new String[1];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            outboundTimeout[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Timeout-S");
            outboundOrigin[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Timeout-Origin");
            leakedPerCall[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Timeout-Per-Call");
            outboundToolCallId[0] = exchange.getRequestHeaders().getFirst("X-Tool-Call-Id");
            outboundRunId[0] = exchange.getRequestHeaders().getFirst("X-Chat-Run-Id");
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":3}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":3}";
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", "call-abc-123");
            headers.set("X-Xihe-Tool-Timeout-Per-Call", "25");
            // 上游伪造的出站头必须被剥离，只认 CP 自己的计算（信任边界 spec S2.2 规则 5）。
            headers.set("X-Xihe-Tool-Timeout-S", "9999");
            headers.set("X-Xihe-Tool-Timeout-Origin", "config");

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertEquals("25", outboundTimeout[0]);
            assertEquals("per-call", outboundOrigin[0]);
            assertNull(leakedPerCall[0], "入站 per-call 头不得透传给 Runtime");
            // Non-UUID call IDs are normalized once before forwarding to Runtime.
            assertEquals(
                    java.util.UUID.nameUUIDFromBytes("call-abc-123".getBytes(
                            java.nio.charset.StandardCharsets.UTF_8)).toString(),
                    outboundToolCallId[0]);
            assertEquals(TEST_WS_UUID, outboundRunId[0]);
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_rejectsInvalidPerCallHeaderWithoutForwarding() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":4}";
        Object access = internalAccessContext(TEST_WS_UUID, "u-1", "sess-1");

        for (String bad : new String[] {"abc", "0", "-5", "31", "601", "12.5"}) {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Xihe-Tool-Timeout-Per-Call", bad);
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1", access);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), "value " + bad);
            assertTrue(response.getBody().contains("INVALID_REQUEST"), "value " + bad);
        }
    }

    // ── output-cap grant → outbound header ───────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_setsOutputLimitHeaderFromConfigAndStripsUpstream() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");
        com.cc01cc.p.xihe.cp.config.ConfigService configService =
                (com.cc01cc.p.xihe.cp.config.ConfigService) ReflectionTestUtils.getField(
                        controller, "configService");
        when(configService.resolve(
                eq(com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy.SYSTEM_TOOL_DOMAIN),
                eq(com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy.OUTPUT_LIMIT_KEY),
                any(), any()))
                .thenReturn("8192");

        final String[] outboundLimit = new String[1];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            outboundLimit[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Output-Limit");
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":6}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":6}";
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            // 上游伪造的同名头必须被剥离，只认 CP 的配置值（信任边界）。
            headers.set("X-Xihe-Tool-Output-Limit", "1");

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertEquals("8192", outboundLimit[0]);
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_omitsOutputLimitHeaderWhenUnconfigured() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");

        final String[] outboundLimit = new String[1];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            // 记录"头是否存在过"（null 表示未下发）
            outboundLimit[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Output-Limit");
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":7}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            // 未配置但上游带了一个值：仍应被剥离（未授权不得下发）
            headers.set("X-Xihe-Tool-Output-Limit", "1");

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":7}",
                    headers, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertNull(outboundLimit[0], "未配置时不得下发输出上限头");
        } finally {
            stub.stop(0);
        }
    }

    // ── CP hop: ENV or pass-through, with the three verdicts and the correlation key ──

    @Test
    void cpForwardWait_usesDerivedValueWithoutEnv() {
        ToolTimeoutPolicy.ToolWaits waits = new ToolTimeoutPolicy()
                .resolve(null, 20);
        McpProxyController.ForwardWait wait = (McpProxyController.ForwardWait)
                ReflectionTestUtils.invokeMethod(controller, "forwardWaitFor", waits, null);

        assertEquals(22L, wait.seconds());
        assertEquals("cp", wait.source());
        assertEquals("config", wait.valueOrigin());
        assertNull(wait.overriddenValue());
    }

    @Test
    void cpForwardWait_envExplicitBeatsDerivedValue() {
        environment.setProperty("xihe.mcp.forward-timeout-s", "25");
        ReflectionTestUtils.setField(controller, "forwardTimeoutSeconds", 25L);
        ToolTimeoutPolicy.ToolWaits waits = new ToolTimeoutPolicy()
                .resolve(null, 20);

        McpProxyController.ForwardWait wait = (McpProxyController.ForwardWait)
                ReflectionTestUtils.invokeMethod(controller, "forwardWaitFor", waits, null);

        assertEquals(25L, wait.seconds());
        assertEquals("env", wait.source());
        assertEquals(22L, wait.overriddenValue(), "派生值被 ENV 压制并署名");
    }

    @Test
    void cpForwardWait_perCallSuppressesEnv() {
        environment.setProperty("xihe.mcp.forward-timeout-s", "25");
        ReflectionTestUtils.setField(controller, "forwardTimeoutSeconds", 25L);
        ToolTimeoutPolicy.ToolWaits waits = new ToolTimeoutPolicy()
                .resolve(28, 20);

        McpProxyController.ForwardWait wait = (McpProxyController.ForwardWait)
                ReflectionTestUtils.invokeMethod(controller, "forwardWaitFor", waits, 28L);

        assertEquals(30L, wait.seconds());
        assertEquals("cp", wait.source());
        assertEquals("per-call", wait.valueOrigin());
        assertEquals(25L, wait.overriddenValue(), "per-call 最高：本跳 ENV 被压制并署名");
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_stdioPathCarriesBudgetHeader() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("stdio_tool", "some-stdio-server");
        com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer stdio =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                        TEST_WS_UUID, "some-stdio-server", objectMapper.createObjectNode());
        stdio.setEnabled(true);
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "some-stdio-server"))
                .thenReturn(java.util.Optional.of(stdio));

        final String[] outboundTimeout = new String[1];
        final String[] outboundOrigin = new String[1];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp/stdio/some-stdio-server",
                exchange -> {
                    outboundTimeout[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Timeout-S");
                    outboundOrigin[0] = exchange.getRequestHeaders().getFirst("X-Xihe-Tool-Timeout-Origin");
                    byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":5}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.close();
                });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"stdio_tool\",\"arguments\":{}},\"id\":5}";
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            // 无 per-call、无配置 → 预算默认 30，出站 = 预算（Runtime 界）。
            assertEquals("30", outboundTimeout[0]);
            assertEquals("config", outboundOrigin[0]);
        } finally {
            stub.stop(0);
        }
    }

    // ── mcp row success path: the three-stage terminal verdict ────────────

    private Fixture installDlpService(
            com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode mode,
            com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingResolver bindings) {
        String runId = UUID.randomUUID().toString();
        String principalId = UUID.randomUUID().toString();
        UUID runUuid = UUID.fromString(runId);
        when(credentialLeaseService.resolveVariableToken(
                TOKEN, principalId, TEST_SESSION_UUID, runId, TEST_WS_UUID))
                .thenReturn(java.util.Optional.of(
                        new com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService.ResolvedVariable(
                                CREDENTIAL_ID, 1, SECRET)));
        when(policyEngine.allowsResourceForRun(
                any(PolicyContext.class),
                eq(ToolFaceRegistry.ACTION_CREDENTIAL_USE),
                eq(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + CREDENTIAL_ID),
                eq(TEST_SESSION_UUID), eq("u-1"), eq(TEST_WS_UUID),
                eq(runId), eq(principalId)))
                .thenReturn(true);
        com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort runs =
                mock(com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort.class);
        when(runs.findRunStatus(runUuid)).thenReturn(java.util.Optional.of(
                new com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort.RunLeaseStatus(
                        runUuid, "running", TEST_SESSION_UUID, "u-1", TEST_WS_UUID,
                        Instant.now(), Instant.now())));
        when(runs.isActiveStatus("running")).thenReturn(true);
        when(chatRunStatusReadService.agentPrincipalIdByRunId(runId))
                .thenReturn(java.util.Optional.of(UUID.fromString(principalId)));
        stubInternalProxyAuthorization();
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        seedToolCache("remote_search", "__system__");

        CredentialTokenSubstitutionService service = new CredentialTokenSubstitutionService(
                credentialLeaseService, policyEngine, runs, auditLogger, objectMapper,
                new com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy(mode, java.util.List.of()),
                bindings, true);
        controller.setCredentialTokenSubstitutionService(service);
        return new Fixture(runId, principalId);
    }

    private void stubInternalProxyAuthorization() {
        com.cc01cc.p.xihe.cp.workspace.entity.Workspace workspace =
                mock(com.cc01cc.p.xihe.cp.workspace.entity.Workspace.class);
        when(workspace.getId()).thenReturn(UUID.fromString(TEST_WS_UUID));
        when(workspaceService.requireActiveWorkspace(TEST_WS_UUID)).thenReturn(workspace);
        when(sessionService.findMcpSessionOwner(
                UUID.fromString(TEST_SESSION_UUID), TEST_WS_UUID, null))
                .thenReturn(java.util.Optional.of("u-1"));
        when(workspaceService.isWorkspaceMember(TEST_WS_UUID, "u-1")).thenReturn(true);
    }

    private ResponseEntity<String> callCredentialTool(Fixture fixture, String body) throws Exception {
        var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "service", null, java.util.List.of(
                        new org.springframework.security.core.authority.SimpleGrantedAuthority(
                                com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities.CAP_INTERNAL_SERVICE)));
        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(authentication);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Workspace-Id", TEST_WS_UUID);
        headers.set("X-User-Id", "u-1");
        headers.set("X-Session-Id", TEST_SESSION_UUID);
        headers.set("X-Chat-Run-Id", fixture.runId());
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        try {
            return controller.proxy(body, headers);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    private static String credentialRemoteSearchBody(String host, int id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"remote_search\",\"arguments\":{"
                + "\"url\":\"https://" + host + "/v1/search\","
                + "\"query\":\"" + TOKEN + "\"}}}";
    }

    private com.sun.net.httpserver.HttpServer stubRuntimeCapturing(
            AtomicInteger hits, AtomicReference<String> requestBody) throws java.io.IOException {
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            hits.incrementAndGet();
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            respond(exchange, "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":1}");
        });
        stub.start();
        return stub;
    }

    private UUID[] seedMcpDispatchMocks() {
        UUID invocationId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(attemptId));
        return new UUID[]{invocationId, attemptId};
    }

    private ResponseEntity<String> callTool(String body) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        return (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
    }

    private void seedReadFileAllow(String body) throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("read_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ read, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by read rules"));
        seedToolCache("read_file", "__system__");
    }

    @Test
    void handleToolsCall_replayedLineageMutationIsRejectedBeforeRuntimeDispatch() throws Exception {
        String runId = "11111111-1111-1111-1111-111111111111";
        String runLocalId = "33333333-3333-3333-3333-333333333333";
        String originId = "opaque-provider-call-7";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"x\"}},\"id\":81}";
        UUID invocationId = UUID.randomUUID();
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("write_file")))
                .thenReturn(new ToolFaceRegistry.Face("write", ToolShape.STRUCTURED));
        when(mcpInvocationService.findAgentInvocation(eq(runId), eq(runLocalId)))
                .thenReturn(java.util.Optional.of(invocationId));
        when(lineageInvocationService.reserve(eq(runId), eq(runLocalId), eq(invocationId),
                eq(originId), eq("write_file"), eq(body)))
                .thenReturn(new LineageInvocationService.ReservationDecision(
                        LineageInvocationService.DecisionKind.REPLAY_BLOCKED, null));
        seedToolCache("write_file", "__system__");

        java.util.concurrent.atomic.AtomicInteger runtimeHits = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            runtimeHits.incrementAndGet();
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":81}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", runId);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", runLocalId);
            headers.set("X-Originating-Tool-Call-Id", originId);
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            // A replay-blocked lineage reservation is a CP pre-dispatch refusal: the model must see
            // the same coded tool-result envelope as every other refusal, never a transport error.
            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode refusal = objectMapper.readTree(response.getBody());
            assertEquals("RECONCILIATION_REQUIRED",
                    refusal.path("result").path("structuredContent").path("code").asText());
            assertEquals(0, runtimeHits.get(), "a replay-blocked mutation must never reach Runtime");
            verify(lineageInvocationService).reserve(runId, runLocalId, invocationId, originId, "write_file", body);
        } finally {
            stub.stop(0);
        }
    }

    // Dependency failures must never surface as UNKNOWN_TOOL.
    @Test
    void handleToolsCall_runtimeUnreachable_returnsDependencyUnavailableNotUnknownTool() throws Exception {
        ReflectionTestUtils.setField(controller, "runtimeBaseUrl", "http://127.0.0.1:1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":31,"
                + "\"params\":{\"name\":\"list_directory\",\"arguments\":{\"path\":\".\"}}}";

        ResponseEntity<String> response = callTool(body);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        JsonNode problem = objectMapper.readTree(response.getBody());
        assertEquals("RUNTIME_UNAVAILABLE", problem.path("code").asText());
        assertEquals("runtime", problem.path("dependency").asText());
        assertEquals("unreachable", problem.path("reason").asText());
        assertTrue(problem.path("retryable").asBoolean());
        assertFalse(response.getBody().contains("UNKNOWN_TOOL"));
        verify(auditLogger).record(eq("sess-1"), eq("list_directory"),
                eq("dependency_unavailable"), eq("runtime:unreachable"));
    }

    @Test
    void handleToolsCall_catalogSucceedsButToolMissing_returnsUnknownTool() throws Exception {
        var stub = stubRuntime("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[{\"name\":\"read_file\"}]},\"id\":1}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":32,"
                    + "\"params\":{\"name\":\"ghost_tool\",\"arguments\":{}}}";

            ResponseEntity<String> response = callTool(body);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            JsonNode problem = objectMapper.readTree(response.getBody());
            assertEquals("UNKNOWN_TOOL", problem.path("code").asText());
            assertFalse(problem.has("dependency"));
            verify(auditLogger).record(eq("sess-1"), eq("ghost_tool"),
                    eq("unknown_tool"), anyString());
        } finally {
            stub.stop(0);
        }
    }

    // ── reproduction: empty mapping + fresh timestamp (same shape as the real sequence) ──
    // In the real sequence the Run-dispatched toolTimeoutPayload has already emptied the expired
    // table and refreshed the timestamp to now, so the only visible fact when tools/call arrives is
    // "the table is empty". putMapping builds that state (instead of mutating the two map fields)
    // so the mapping generation advances too, matching the production paths (TTL clear / tools/list).
    private void seedEmptyMappingFreshTimestamp() {
        toolTimeoutService.putMapping(TEST_WS_UUID, new ConcurrentHashMap<>());
    }

    /** 过期状态：表里仍有旧映射，但时间戳已超 TTL（下一次 mappingFor 会按真实逻辑清空）。 */
    @SuppressWarnings("unchecked")
    private void seedToolCacheExpired(String tool, String serverId) {
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(
                        toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of(tool, serverId)));
        timestamps.put(TEST_WS_UUID, Instant.now().minusSeconds(301));
    }

    // The same construction must answer 200 and route to stdio, never 400 UNKNOWN_TOOL.
    @Test
    void handleToolsCall_missingStdioToolRebuildsAndRoutes200() throws Exception {
        java.util.concurrent.atomic.AtomicInteger stdioListHits =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger stdioCallHits =
                new java.util.concurrent.atomic.AtomicInteger();
        var stub = stubRuntimeWith(stdioListHits, stdioCallHits, 200,
                "{\"name\":\"e2e_echo\",\"description\":\"Echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            seedEmptyMappingFreshTimestamp();
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":36,"
                    + "\"params\":{\"name\":\"e2e_echo\",\"arguments\":{}}}";

            ResponseEntity<String> response = callTool(body);

            assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
            assertTrue(response.getBody().contains("stdio-ok"),
                    "the rebuilt mapping must route the call to the stdio server, got: "
                            + response.getBody());
            assertEquals(1, stdioListHits.get(), "one rebuild fan-out for the miss");
            assertEquals(1, stdioCallHits.get(), "the call itself is forwarded once to the stdio server");
            Map<String, Map<String, String>> cache =
                    (Map<String, Map<String, String>>) ReflectionTestUtils.getField(
                            toolTimeoutService, "toolServerCache");
            assertEquals(STDIO_SERVER_NAME, cache.get(TEST_WS_UUID).get("e2e_echo"),
                    "the rebuilt mapping must be persisted via putMapping");
            assertEquals("__system__", cache.get(TEST_WS_UUID).get("read_file"),
                    "the rebuild must keep the __system__ entries populateSystemTools just wrote");
        } finally {
            stub.stop(0);
        }
    }

    // Z2：过期与「空表 + 新鲜时间戳」必须得到同一结果——触发条件是 miss，不是 expired。
    @Test
    void handleToolsCall_expiredMappingRebuildsLikeEmptyMapping() throws Exception {
        java.util.concurrent.atomic.AtomicInteger stdioListHits =
                new java.util.concurrent.atomic.AtomicInteger();
        var stub = stubRuntimeWith(stdioListHits, null, 200, "{\"name\":\"e2e_echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":37,"
                    + "\"params\":{\"name\":\"e2e_echo\",\"arguments\":{}}}";

            // ① TTL 过期：表里还留着旧映射，时间戳超时 → mappingFor 会按真实逻辑清空。
            seedToolCacheExpired("stale_tool", STDIO_SERVER_NAME);
            ResponseEntity<String> expired = callTool(body);
            assertEquals(HttpStatus.OK, expired.getStatusCode(), expired.getBody());
            assertEquals(1, stdioListHits.get());

            // ② 空表 + 新鲜时间戳（Run 派发刚清过表的状态）。
            seedEmptyMappingFreshTimestamp();
            ResponseEntity<String> empty = callTool(body);
            assertEquals(HttpStatus.OK, empty.getStatusCode(), empty.getBody());
            assertEquals(2, stdioListHits.get(),
                    "both states must trigger exactly one rebuild with the same outcome");

            assertEquals(expired.getStatusCode(), empty.getStatusCode(),
                    "the trigger is the miss, not the expired flag");
        } finally {
            stub.stop(0);
        }
    }

    // Z4（I1）：remote 工具在重建后拿到**完全相同**的对外名（别名粘滞），并照常路由到 Fake。
    @Test
    void handleToolsCall_missingRemoteToolRebuildsKeepingIssuedName() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        java.util.UUID remoteServerId = java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes());
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange ->
                respond(exchange, "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}"));
        final java.util.concurrent.atomic.AtomicInteger listCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        stub.createContext("/internal/v1/runtime/remote-mcp/" + TEST_WS_UUID + "/"
                + remoteServerId + "/call", exchange -> {
                    String req = new String(exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    if (req.contains("\"listTools\":true")) {
                        listCalls.incrementAndGet();
                        respond(exchange, "{\"tools\":[{\"name\":\"fake_echo\",\"description\":\"Echo\","
                                + "\"inputSchema\":{\"type\":\"object\"}}]}");
                    } else {
                        respond(exchange, "{\"content\":[{\"type\":\"text\",\"text\":\"wire-ok\"}]}");
                    }
                });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                    new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(
                            TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
            server.setId(remoteServerId);
            server.setEnabled(true);
            server.setAuthMode("no-auth");
            when(mcpServerRepository.findByWorkspaceIdAndEnabledTrue(TEST_WS_UUID))
                    .thenReturn(java.util.List.of(server));
            when(mcpServerRepository.findById(remoteServerId)).thenReturn(java.util.Optional.of(server));
            when(aliasRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            // ① tools/list 首次签发别名（落盘行）。
            String listBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":2,\"params\":{}}";
            ResponseEntity<String> listResp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, listBody,
                    new HttpHeaders(), "sess-1", accessContext(TEST_WS_UUID, "u-1"));
            assertNotNull(listResp);
            assertTrue(listResp.getBody().contains("fake_echo"));
            org.mockito.ArgumentCaptor<com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias> saved =
                    org.mockito.ArgumentCaptor.forClass(com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias.class);
            verify(aliasRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
            String issuedBefore = saved.getValue().getIssuedName();
            when(aliasRepository.findByWorkspaceId(java.util.UUID.fromString(TEST_WS_UUID)))
                    .thenReturn(java.util.List.of(saved.getValue()));
            int listCallsAfterList = listCalls.get();

            // ② 模拟 TTL 清空（Run 派发刚清过表）后直接 tools/call：必须重建并按**同名**路由。
            seedEmptyMappingFreshTimestamp();
            String callBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"" + issuedBefore + "\",\"arguments\":{}},\"id\":2}";
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
            ResponseEntity<String> callResp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, callBody,
                agentHeaders, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertNotNull(callResp);
            assertEquals(HttpStatus.OK, callResp.getStatusCode(), callResp.getBody());
            assertTrue(callResp.getBody().contains("wire-ok"),
                    "the rebuilt alias must reach the remote Fake, got: " + callResp.getBody());
            assertEquals(listCallsAfterList + 1, listCalls.get(),
                    "the rebuild must fetch the remote catalog exactly once");
            org.mockito.ArgumentCaptor<com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias> rebuilt =
                    org.mockito.ArgumentCaptor.forClass(com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias.class);
            verify(aliasRepository, org.mockito.Mockito.atLeast(2)).save(rebuilt.capture());
            assertEquals(issuedBefore, rebuilt.getAllValues().get(rebuilt.getAllValues().size() - 1)
                            .getIssuedName(),
                    "I1: the issued name must not change across a rebuild");
        } finally {
            stub.stop(0);
        }
    }

    // A successful directory rebuild that still lacks the name → 400 UNKNOWN_TOOL with the audit
    // reason after_refresh, and the stdio directory was really listed once (a rebuild happened).
    @Test
    void handleToolsCall_absentAfterRebuild_returnsUnknownToolAfterRefresh() throws Exception {
        java.util.concurrent.atomic.AtomicInteger stdioListHits =
                new java.util.concurrent.atomic.AtomicInteger();
        var stub = stubRuntimeWith(stdioListHits, null, 200, "{\"name\":\"e2e_echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            seedEmptyMappingFreshTimestamp();
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":38,"
                    + "\"params\":{\"name\":\"ghost_tool\",\"arguments\":{}}}";

            ResponseEntity<String> response = callTool(body);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertEquals("UNKNOWN_TOOL", objectMapper.readTree(response.getBody()).path("code").asText());
            assertEquals(1, stdioListHits.get(), "a real miss must rebuild once before answering 400");
            verify(auditLogger).record(eq("sess-1"), eq("ghost_tool"),
                    eq("unknown_tool"), org.mockito.ArgumentMatchers.contains("after_refresh"));
        } finally {
            stub.stop(0);
        }
    }

    // A dependency that is unavailable during the rebuild → the dependency problem body (503),
    // never a degraded UNKNOWN_TOOL.
    @Test
    void handleToolsCall_rebuildDependencyFailure_returnsServiceUnavailable() throws Exception {
        var stub = stubRuntimeWith(null, null, 500, "{\"name\":\"e2e_echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            seedEmptyMappingFreshTimestamp();
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":39,"
                    + "\"params\":{\"name\":\"e2e_echo\",\"arguments\":{}}}";

            ResponseEntity<String> response = callTool(body);

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
            JsonNode problem = objectMapper.readTree(response.getBody());
            assertEquals("RUNTIME_UNAVAILABLE", problem.path("code").asText());
            assertEquals("runtime", problem.path("dependency").asText());
            assertFalse(response.getBody().contains("UNKNOWN_TOOL"));
        } finally {
            stub.stop(0);
        }
    }

    // Eight concurrent misses in one workspace → exactly one rebuild, and every call routes.
    @Test
    void concurrentMissesRebuildOncePerWorkspace() throws Exception {
        java.util.concurrent.atomic.AtomicInteger stdioListHits =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger stdioCallHits =
                new java.util.concurrent.atomic.AtomicInteger();
        var stub = stubRuntimeWith(stdioListHits, stdioCallHits, 200, "{\"name\":\"e2e_echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            seedEmptyMappingFreshTimestamp();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));

            int threads = 8;
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(threads);
            java.util.concurrent.CountDownLatch start =
                    new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<ResponseEntity<String>>> futures =
                    new java.util.ArrayList<>();
            try {
                String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":40,"
                        + "\"params\":{\"name\":\"e2e_echo\",\"arguments\":{}}}";
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        return callTool(body);
                    }));
                }
                start.countDown();
                for (java.util.concurrent.Future<ResponseEntity<String>> future : futures) {
                    ResponseEntity<String> response = future.get(20, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
                }
            } finally {
                pool.shutdownNow();
            }

            assertEquals(1, stdioListHits.get(),
                    "single-flight: concurrent misses must fan out exactly once per workspace");
            assertEquals(threads, stdioCallHits.get(),
                    "every waiter dispatches its own call after the rebuild");
        } finally {
            stub.stop(0);
        }
    }

    // Repeated true absence inside one generation must not fan out the full rebuild again.
    @Test
    void repeatedUnknownToolDoesNotRebuildPerCall() throws Exception {
        java.util.concurrent.atomic.AtomicInteger stdioListHits =
                new java.util.concurrent.atomic.AtomicInteger();
        var stub = stubRuntimeWith(stdioListHits, null, 200, "{\"name\":\"e2e_echo\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedStdioServers();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(inv -> inv.getArgument(1));
            seedEmptyMappingFreshTimestamp();
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":41,"
                    + "\"params\":{\"name\":\"ghost_tool\",\"arguments\":{}}}";

            for (int attempt = 0; attempt < 3; attempt++) {
                ResponseEntity<String> response = callTool(body);
                assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
                assertEquals("UNKNOWN_TOOL",
                        objectMapper.readTree(response.getBody()).path("code").asText());
            }

            assertEquals(1, stdioListHits.get(),
                    "a hallucinated tool name must not fan out on every call within one mapping epoch");
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_runtimeUnreachable_returnsDependencyUnavailable() throws Exception {
        ReflectionTestUtils.setField(controller, "runtimeBaseUrl", "http://127.0.0.1:1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":33,\"params\":{}}";

        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsList", TEST_WS_UUID, body, new HttpHeaders(), "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        JsonNode problem = objectMapper.readTree(response.getBody());
        assertEquals("RUNTIME_UNAVAILABLE", problem.path("code").asText());
        assertEquals("unreachable", problem.path("reason").asText());
        verify(auditLogger).record(eq("sess-1"), eq("tools/list"),
                eq("dependency_unavailable"), eq("runtime:unreachable"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_upstreamAuthFailure_isNotRetryable() throws Exception {
        var stub = stubRuntimeStatus(401, "{\"error\":\"unauthorized\"}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":34,\"params\":{}}";

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, body, new HttpHeaders(), "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
            JsonNode problem = objectMapper.readTree(response.getBody());
            assertEquals("RUNTIME_UNAVAILABLE", problem.path("code").asText());
            assertEquals("auth_failed", problem.path("reason").asText());
            assertFalse(problem.path("retryable").asBoolean());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_upstreamTimeout_isRetryable() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        stub.start();
        ReflectionTestUtils.setField(controller, "forwardTimeoutSeconds", 1L);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":35,\"params\":{}}";

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsList", TEST_WS_UUID, body, new HttpHeaders(), "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
            JsonNode problem = objectMapper.readTree(response.getBody());
            assertEquals("RUNTIME_UNAVAILABLE", problem.path("code").asText());
            assertEquals("timeout", problem.path("reason").asText());
            assertTrue(problem.path("retryable").asBoolean());
        } finally {
            release.countDown();
            stub.stop(0);
            ReflectionTestUtils.setField(controller, "forwardTimeoutSeconds", 30L);
        }
    }

    private com.sun.net.httpserver.HttpServer stubRuntimeStatus(int status, String responseJson)
            throws java.io.IOException {
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = responseJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        return stub;
    }

    private com.sun.net.httpserver.HttpServer stubRuntime(String responseJson) throws java.io.IOException {
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = responseJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        return stub;
    }

    // ── stdio-side fake Runtime (system catalog + one stdio server) ─────────────
    // The counters assert rebuild fan-out: stdio tools/list = one rebuild, stdio tools/call = a real dispatch.

    private static final String STDIO_SERVER_NAME = "e2e-stdio";

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private com.sun.net.httpserver.HttpServer stubRuntimeWithStdio(
            java.util.concurrent.atomic.AtomicInteger stdioListHits,
            java.util.concurrent.atomic.AtomicInteger stdioCallHits,
            String stdioToolJson) throws java.io.IOException {
        return stubRuntimeWith(stdioListHits, stdioCallHits, 200, stdioToolJson);
    }

    private com.sun.net.httpserver.HttpServer stubRuntimeWith(
            java.util.concurrent.atomic.AtomicInteger stdioListHits,
            java.util.concurrent.atomic.AtomicInteger stdioCallHits,
            int stdioListStatus,
            String stdioToolJson) throws java.io.IOException {
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            respond(exchange, "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":"
                    + "[{\"name\":\"read_file\"}]},\"id\":1}");
        });
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp/stdio/"
                + STDIO_SERVER_NAME, exchange -> {
                    String request = new String(exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    if (request.contains("\"method\":\"tools/list\"")) {
                        if (stdioListHits != null) {
                            stdioListHits.incrementAndGet();
                        }
                        if (stdioListStatus != 200) {
                            byte[] failure = "{\"error\":\"unavailable\"}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(stdioListStatus, failure.length);
                            exchange.getResponseBody().write(failure);
                            exchange.close();
                            return;
                        }
                        respond(exchange, "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":["
                                + stdioToolJson + "]},\"id\":1}");
                    } else {
                        if (stdioCallHits != null) {
                            stdioCallHits.incrementAndGet();
                        }
                        respond(exchange, "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":"
                                + "[{\"type\":\"text\",\"text\":\"stdio-ok\"}]},\"id\":1}");
                    }
                });
        stub.start();
        return stub;
    }

    private void seedStdioServers() {
        com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer row = new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                TEST_WS_UUID, STDIO_SERVER_NAME, objectMapper.createObjectNode());
        row.setEnabled(true);
        when(stdioServerRepository.findByWorkspaceIdOrderByNameAsc(TEST_WS_UUID))
                .thenReturn(java.util.List.of(row));
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, STDIO_SERVER_NAME))
                .thenReturn(java.util.Optional.of(row));
    }

    @Test
    void handleToolsCall_successCompletesMcpInvocationAttempt() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":21}";
        seedReadFileAllow(body);
        UUID[] dispatch = seedMcpDispatchMocks();
        var stub = stubRuntime("{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":21}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> response = callTool(body);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(mcpInvocationService).finishDispatchAttempt(eq(dispatch[0]), eq(dispatch[1]),
                    eq(200), isNull(), eq(McpInvocationService.McpDispatchVerdict.COMPLETED));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void originatingToolCallIdIsConsumedByCpAndNotForwardedToRuntime() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":82}";
        seedReadFileAllow(body);
        seedMcpDispatchMocks();
        java.util.concurrent.atomic.AtomicReference<String> leakedOriginId = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            leakedOriginId.set(exchange.getRequestHeaders().getFirst("X-Originating-Tool-Call-Id"));
            byte[] responseBody = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":82}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, responseBody.length);
            exchange.getResponseBody().write(responseBody);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
            headers.set("X-Originating-Tool-Call-Id", "origin-only-inside-cp");

            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));

            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertNull(leakedOriginId.get(), "CP's lineage key must not cross the Runtime boundary");
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void handleToolsCall_mcpIsErrorFailsInvocation() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":22}";
        seedReadFileAllow(body);
        UUID[] dispatch = seedMcpDispatchMocks();
        var stub = stubRuntime("{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":true},\"id\":22}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> response = callTool(body);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(mcpInvocationService).finishDispatchAttempt(eq(dispatch[0]), eq(dispatch[1]),
                    eq(200), isNull(), eq(McpInvocationService.McpDispatchVerdict.TOOL_ERROR));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void handleToolsCall_unparseableBodyLeavesInvocationUndecidable() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":23}";
        seedReadFileAllow(body);
        UUID[] dispatch = seedMcpDispatchMocks();
        var stub = stubRuntime("not-json");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> response = callTool(body);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(mcpInvocationService).finishDispatchAttempt(eq(dispatch[0]), eq(dispatch[1]),
                    eq(200), isNull(), eq(McpInvocationService.McpDispatchVerdict.UNDECIDABLE));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void handleToolsCall_jsonRpcErrorFailsInvocationWithProtocolVerdict() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":24}";
        seedReadFileAllow(body);
        UUID[] dispatch = seedMcpDispatchMocks();
        var stub = stubRuntime("{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32602,"
                + "\"message\":\"Invalid params: secret detail\"},\"id\":24}");
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> response = callTool(body);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(mcpInvocationService).finishDispatchAttempt(eq(dispatch[0]), eq(dispatch[1]),
                    eq(200), isNull(), eq(McpInvocationService.McpDispatchVerdict.PROTOCOL_ERROR));
        } finally {
            stub.stop(0);
        }
    }

}

