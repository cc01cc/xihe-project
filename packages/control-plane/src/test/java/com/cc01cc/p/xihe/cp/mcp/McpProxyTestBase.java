package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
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
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.time.Instant;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

abstract class McpProxyTestBase {
    static final String TEST_WS_UUID = "66666666-6666-6666-6666-666666666666";

    static final String TEST_RUN_LEASE = "xhlease.v1.test-run.test-signature";

    static final String TEST_SESSION_UUID = "77777777-7777-7777-7777-777777777777";

    static final String TOKEN = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";

    static final String SECRET = "test-secret-value";

    static final String CREDENTIAL_ID = "0d7d34ac-48ff-4a37-9fd7-4d1c9c8e74f0";

    RequestRewriter requestRewriter;

    PolicyEngine policyEngine;

    AuditLogger auditLogger;

    ApprovalService approvalService;

    ObjectMapper objectMapper;

    SseEmitterManager sseEmitterManager;

    McpStdioServerRepository stdioServerRepository;

    McpServerRepository mcpServerRepository;

    McpToolAliasRepository aliasRepository;

    WorkspaceService workspaceService;

    SessionService sessionService;

    McpProxyCatalogService catalogService;

    McpInvocationService mcpInvocationService;

    LineageInvocationService lineageInvocationService;

    com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService credentialLeaseService;

    AgentSpawnExecutionService agentSpawnExecutionService;

    com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService;

    final com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService =
            mock(com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService.class);

    McpProxyController controller;

    McpToolTimeoutService toolTimeoutService;

    org.springframework.mock.env.MockEnvironment environment;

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
        ReflectionTestUtils.setField(controller, "runtimeInboundToken", "test-runtime-inbound-token");
        when(policyEngine.loadContext(any(), any(), any())).thenReturn(PolicyContext.EMPTY);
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

    record Fixture(String runId, String principalId) {
    }

    static Object accessContext(String wsId, String userId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, null, false);
    }

    static Object accessContextWithSession(String wsId, String userId, String sessionId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, sessionId, false);
    }

    static Object internalAccessContext(String wsId, String userId, String sessionId) throws Exception {
        Class<?> accessClass = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
        var constructor = accessClass.getDeclaredConstructor(
                String.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(wsId, userId, sessionId, true);
    }

    @SuppressWarnings("unchecked")
    ResponseEntity<String> invokeToolsCallAsAgent(String body) throws Exception {
        return (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                durableToolCallHeaders(), "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
    }

    static void assertRefusedForUnstampedRun(ResponseEntity<String> response) throws Exception {
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var problem = new tools.jackson.databind.ObjectMapper().readTree(response.getBody())
                .path("result");
        assertTrue(problem.path("isError").asBoolean(),
                "an unstamped run must surface as a tool error, never as a successful call");
        assertEquals("TOOL_GRANT_DENIED", problem.path("structuredContent").path("code").asText());
    }

    static HttpHeaders durableToolCallHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "11111111-1111-1111-1111-111111111111");
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", "33333333-3333-3333-3333-333333333333");
        return headers;
    }

    static ChatApproval stubApproval(String requestId) {
        return new ChatApproval(requestId, TEST_WS_UUID, "sess-1", "u-1", TEST_WS_UUID,
                "write_file", "Execute tool", "preview", "pending",
                Instant.now().plusSeconds(300));
    }

    @SuppressWarnings("unchecked")
    void seedToolCache(String tool, String serverId) {
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of(tool, serverId)));
        timestamps.put(TEST_WS_UUID, Instant.now());
    }

    Fixture installDlpService(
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

    void stubInternalProxyAuthorization() {
        com.cc01cc.p.xihe.cp.workspace.entity.Workspace workspace =
                mock(com.cc01cc.p.xihe.cp.workspace.entity.Workspace.class);
        when(workspace.getId()).thenReturn(UUID.fromString(TEST_WS_UUID));
        when(workspaceService.requireActiveWorkspace(TEST_WS_UUID)).thenReturn(workspace);
        when(sessionService.findMcpSessionOwner(
                UUID.fromString(TEST_SESSION_UUID), TEST_WS_UUID, null))
                .thenReturn(java.util.Optional.of("u-1"));
        when(workspaceService.isWorkspaceMember(TEST_WS_UUID, "u-1")).thenReturn(true);
    }

    ResponseEntity<String> callCredentialTool(Fixture fixture, String body) throws Exception {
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

    static String credentialRemoteSearchBody(String host, int id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"remote_search\",\"arguments\":{"
                + "\"url\":\"https://" + host + "/v1/search\","
                + "\"query\":\"" + TOKEN + "\"}}}";
    }

    com.sun.net.httpserver.HttpServer stubRuntimeCapturing(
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

    UUID[] seedMcpDispatchMocks() {
        UUID invocationId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(attemptId));
        return new UUID[]{invocationId, attemptId};
    }

    ResponseEntity<String> callTool(String body) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        return (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
    }

    void seedReadFileAllow(String body) throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("read_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ read, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by read rules"));
        seedToolCache("read_file", "__system__");
    }

    void seedEmptyMappingFreshTimestamp() {
        toolTimeoutService.putMapping(TEST_WS_UUID, new ConcurrentHashMap<>());
    }

    @SuppressWarnings("unchecked")
    void seedToolCacheExpired(String tool, String serverId) {
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(
                        toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of(tool, serverId)));
        timestamps.put(TEST_WS_UUID, Instant.now().minusSeconds(301));
    }

    com.sun.net.httpserver.HttpServer stubRuntimeStatus(int status, String responseJson)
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

    com.sun.net.httpserver.HttpServer stubRuntime(String responseJson) throws java.io.IOException {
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

    static final String STDIO_SERVER_NAME = "e2e-stdio";

    static void respond(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    com.sun.net.httpserver.HttpServer stubRuntimeWithStdio(
            java.util.concurrent.atomic.AtomicInteger stdioListHits,
            java.util.concurrent.atomic.AtomicInteger stdioCallHits,
            String stdioToolJson) throws java.io.IOException {
        return stubRuntimeWith(stdioListHits, stdioCallHits, 200, stdioToolJson);
    }

    com.sun.net.httpserver.HttpServer stubRuntimeWith(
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

    void seedStdioServers() {
        com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer row = new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                TEST_WS_UUID, STDIO_SERVER_NAME, objectMapper.createObjectNode());
        row.setEnabled(true);
        when(stdioServerRepository.findByWorkspaceIdOrderByNameAsc(TEST_WS_UUID))
                .thenReturn(java.util.List.of(row));
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, STDIO_SERVER_NAME))
                .thenReturn(java.util.Optional.of(row));
    }
}
