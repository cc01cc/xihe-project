package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JobTimeoutClampTest {
    static final String TEST_WS_UUID = "66666666-6666-6666-6666-666666666666";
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
    private ConfigService configService;
    private AgentSpawnExecutionService agentSpawnExecutionService;
    private McpProxyController controller;
    private McpToolTimeoutService toolTimeoutService;
    private com.cc01cc.p.xihe.cp.mcp.LineageInvocationService lineageInvocationService;
    @BeforeEach
    void setUp() {
        requestRewriter = mock(RequestRewriter.class);
        policyEngine = mock(PolicyEngine.class);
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
        configService = mock(ConfigService.class);
        agentSpawnExecutionService = mock(AgentSpawnExecutionService.class);
        toolTimeoutService = new McpToolTimeoutService(mcpServerRepository, configService, new ToolTimeoutPolicy());
        lineageInvocationService = mock(com.cc01cc.p.xihe.cp.mcp.LineageInvocationService.class);
        org.mockito.Mockito.lenient()
                .when(lineageInvocationService.reserve(
                        any(), any(), any(), any(), any(), any()))
                .thenReturn(new com.cc01cc.p.xihe.cp.mcp.LineageInvocationService.ReservationDecision(
                        com.cc01cc.p.xihe.cp.mcp.LineageInvocationService.DecisionKind.NOT_LINEAGED, null));
        var chatRunStatusReadService = mock(com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService.class);
        when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.of(UUID.fromString("99999999-9999-9999-9999-999999999999")));
        controller = new McpProxyController(
                requestRewriter, policyEngine,
                auditLogger, approvalService, objectMapper, sseEmitterManager, catalogService,
                workspaceService, sessionService,
                mock(JobStateService.class),
                configService,
                new ToolTimeoutPolicy(),
                new org.springframework.mock.env.MockEnvironment(),
                agentSpawnExecutionService,
                mock(com.cc01cc.p.xihe.cp.mcp.McpInvocationService.class),
                lineageInvocationService,
                toolTimeoutService,
                mock(com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService.class),
                mock(com.cc01cc.p.xihe.cp.skill.SkillReadService.class),
                new com.cc01cc.p.xihe.cp.status.BuildVersion(),
                mock(com.cc01cc.p.xihe.cp.chat.DelegationBudgetService.class),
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
        ReflectionTestUtils.setField(controller, "runtimeInboundToken",
                "test-runtime-inbound-token");
        when(policyEngine.loadContext(any(), any(), any())).thenReturn(PolicyContext.EMPTY);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyBoolean(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN,
                        "manual", "auto_allow"));
        when(policyEngine.hasCurrentAgentToolCall(any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyBoolean(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN,
                        "manual", "auto_allow"));
        when(policyEngine.faceOf(any(PolicyContext.class), anyString()))
                .thenReturn(new ToolFaceRegistry.Face("exec", ToolShape.STRUCTURED));
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
    }
    @Test
    void computeJobTimeout_matrix_coversP2Semantics() {
        assertEquals(3600L, McpProxyController.computeJobTimeoutValue(null, 3600L, 0L));
        assertEquals(1800L, McpProxyController.computeJobTimeoutValue(null, 3600L, 1800L));
        assertEquals(900L, McpProxyController.computeJobTimeoutValue(7200L, 3600L, 900L));
        assertEquals(600L, McpProxyController.computeJobTimeoutValue(600L, 3600L, 900L));
        assertEquals(600L, McpProxyController.computeJobTimeoutValue(600L, 3600L, 0L));
        assertEquals(900L, McpProxyController.computeJobTimeoutValue(0L, 3600L, 900L));
        assertEquals(0L, McpProxyController.computeJobTimeoutValue(0L, 3600L, 0L));
        assertEquals(3600L, McpProxyController.computeJobTimeoutValue(-5L, 3600L, 0L));
        assertEquals(900L, McpProxyController.computeJobTimeoutValue(-5L, 3600L, 900L));
    }
    @Test
    @SuppressWarnings("unchecked")
    void threeBranchExits_carryIdenticalOverriddenTimeout() throws Exception {
        when(configService.resolve(eq("job-policy"), eq("defaultTimeoutSecs"), any(), any()))
                .thenReturn("1800");
        when(configService.resolve(eq("job-policy"), eq("maxTimeoutSecs"), any(), any()))
                .thenReturn("900");
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final String[] systemBody = new String[1];
        final String[] stdioBody = new String[1];
        final String[] remoteEnvelope = new String[1];
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            systemBody[0] = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp/stdio/srv-stdio",
                exchange -> {
                    stdioBody[0] = new String(exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":2}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.close();
                });
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(
                        TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        server.setAuthMode("no-auth");
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        var stdioServer = new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                TEST_WS_UUID, "srv-stdio", objectMapper.createObjectNode());
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "srv-stdio"))
                .thenReturn(java.util.Optional.of(stdioServer));
        stub.createContext("/internal/v1/runtime/remote-mcp/" + TEST_WS_UUID + "/"
                + server.getId() + "/call", exchange -> {
            remoteEnvelope[0] = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            byte[] response = "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            seedToolCache("start_background_process", "__system__");
            ResponseEntity<String> systemResp = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"start_background_process\","
                            + "\"arguments\":{\"command\":\"sleep 5\",\"timeout\":7200}},\"id\":1}");
            assertEquals(HttpStatus.OK, systemResp.getStatusCode(), systemResp.getBody());
            seedToolCache("start_background_process", "srv-stdio");
            ResponseEntity<String> stdioResp = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"start_background_process\","
                            + "\"arguments\":{\"command\":\"sleep 5\",\"timeout\":7200}},\"id\":2}");
            assertEquals(HttpStatus.OK, stdioResp.getStatusCode());
            seedToolCache("start_background_process", server.getId().toString());
            ResponseEntity<String> remoteResp = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"start_background_process\","
                            + "\"arguments\":{\"command\":\"sleep 5\",\"timeout\":7200}},\"id\":3}");
            assertEquals(HttpStatus.OK, remoteResp.getStatusCode());
            assertNotNull(systemBody[0], "system branch must forward");
            assertNotNull(stdioBody[0], "stdio branch must forward");
            assertNotNull(remoteEnvelope[0], "remote envelope must forward");
            long systemTimeout = timeoutOf(objectMapper.readTree(systemBody[0])
                    .path("params").path("arguments"));
            long stdioTimeout = timeoutOf(objectMapper.readTree(stdioBody[0])
                    .path("params").path("arguments"));
            long remoteTimeout = timeoutOf(objectMapper.readTree(remoteEnvelope[0])
                    .path("arguments"));
            assertEquals(900L, systemTimeout, "__system__ exit must carry the clamped value");
            assertEquals(900L, stdioTimeout, "stdio exit must carry the clamped value");
            assertEquals(900L, remoteTimeout, "remote envelope must carry the clamped value");
            assertEquals(systemTimeout, stdioTimeout, "all three exits must agree");
            assertEquals(systemTimeout, remoteTimeout, "all three exits must agree");
        } finally {
            stub.stop(0);
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    void absentArgumentsObject_isCreatedWithDefaultTimeout() throws Exception {
        seedToolCache("start_background_process", "__system__");
        final String[] body = new String[1];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            body[0] = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":4}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> response = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"start_background_process\"},\"id\":4}");
            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode arguments = objectMapper.readTree(body[0]).path("params").path("arguments");
            assertTrue(arguments.isObject(), "arguments object must be created");
            assertEquals(3600L, timeoutOf(arguments));
        } finally {
            stub.stop(0);
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    void nonJobTools_neverGetTimeoutInjectedOrClamped() throws Exception {
        when(configService.resolve(eq("job-policy"), eq("defaultTimeoutSecs"), any(), any()))
                .thenReturn("1800");
        when(configService.resolve(eq("job-policy"), eq("maxTimeoutSecs"), any(), any()))
                .thenReturn("900");
        seedToolCache("execute_command", "__system__");
        var appender = attachClampAppender();
        final String[] forwarded = new String[2];
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            String payload = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (payload.contains("\"id\":42")) {
                forwarded[1] = payload;
            } else {
                forwarded[0] = payload;
            }
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":41}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            ResponseEntity<String> execResp = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"execute_command\","
                            + "\"arguments\":{\"command\":\"echo hi\",\"timeout\":7200}},\"id\":41}");
            assertEquals(HttpStatus.OK, execResp.getStatusCode());
            assertNotNull(forwarded[0]);
            JsonNode execArgs = objectMapper.readTree(forwarded[0]).path("params").path("arguments");
            assertEquals(7200L, execArgs.get("timeout").asLong(),
                    "non-job tool timeout must pass through untouched (decision #9)");
            seedToolCache("read_file", "__system__");
            ResponseEntity<String> readResp = dispatch(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"read_file\","
                            + "\"arguments\":{\"path\":\"a.txt\"}},\"id\":42}");
            assertEquals(HttpStatus.OK, readResp.getStatusCode());
            assertNotNull(forwarded[1]);
            JsonNode readArgs = objectMapper.readTree(forwarded[1]).path("params").path("arguments");
            assertFalse(readArgs.has("timeout"),
                    "non-job tool must not gain an injected timeout key (decision #9)");
            long clampLogs = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("event=job_timeout_clamp"))
                    .count();
            assertEquals(0L, clampLogs, "no job_timeout_clamp log for non-job tools");
        } finally {
            stub.stop(0);
            detachClampAppender(appender);
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    void clampLog_recordsDefaultOriginWhenUnconfigured() throws Exception {
        seedToolCache("start_background_process", "__system__");
        var appender = attachClampAppender();
        try {
            com.sun.net.httpserver.HttpServer stub = okStub();
            try {
                ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                        "http://127.0.0.1:" + stub.getAddress().getPort());
                dispatch("{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"start_background_process\","
                        + "\"arguments\":{\"command\":\"echo hi\"}},\"id\":5}");
            } finally {
                stub.stop(0);
            }
            String message = clampMessages(appender).get(0);
            assertTrue(message.contains("event=job_timeout_clamp"), message);
            assertTrue(message.contains("tool=start_background_process"), message);
            assertTrue(message.contains("param=absent"), message);
            assertTrue(message.contains("value=3600"), message);
            assertTrue(message.contains("valueOrigin=default"), message);
            assertTrue(message.contains("max=0"), message);
            assertTrue(message.contains("maxOrigin=default"), message);
        } finally {
            detachClampAppender(appender);
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    void clampLog_recordsEnvOriginAndClampedValue() throws Exception {
        when(configService.envOverriddenKeys("job-policy"))
                .thenReturn(Set.of("defaultTimeoutSecs", "maxTimeoutSecs"));
        when(configService.resolve(eq("job-policy"), eq("defaultTimeoutSecs"), any(), any()))
                .thenReturn("7200");
        when(configService.resolve(eq("job-policy"), eq("maxTimeoutSecs"), any(), any()))
                .thenReturn("3600");
        seedToolCache("start_background_process", "__system__");
        var appender = attachClampAppender();
        try {
            com.sun.net.httpserver.HttpServer stub = okStub();
            try {
                ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                        "http://127.0.0.1:" + stub.getAddress().getPort());
                dispatch("{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"start_background_process\","
                        + "\"arguments\":{\"command\":\"echo hi\"}},\"id\":6}");
            } finally {
                stub.stop(0);
            }
            String message = clampMessages(appender).get(0);
            assertTrue(message.contains("event=job_timeout_clamp"), message);
            assertTrue(message.contains("valueOrigin=env"), message);
            assertTrue(message.contains("maxOrigin=env"), message);
            assertTrue(message.contains("value=3600"), message);
            assertTrue(message.contains("max=3600"), message);
            assertTrue(message.contains("param=absent"), message);
        } finally {
            detachClampAppender(appender);
        }
    }
    @Test
    void jobTimeoutOrigin_resolvesAllFourLevels() {
        UUID user = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        String key = "defaultTimeoutSecs";
        assertEquals("default",
                origin(key, user, ws));
        when(configService.layerEntries(eq("instance"), eq("job-policy"), isNull(), isNull()))
                .thenReturn(Map.of(key, "3600"));
        assertEquals("instance", origin(key, user, ws));
        when(configService.layerEntries(eq("workspace"), eq("job-policy"), isNull(), eq(ws)))
                .thenReturn(Map.of(key, "1800"));
        assertEquals("workspace", origin(key, user, ws));
        when(configService.envOverriddenKeys("job-policy")).thenReturn(Set.of(key));
        assertEquals("env", origin(key, user, ws));
    }
    private String origin(String key, UUID user, UUID ws) {
        return ReflectionTestUtils.invokeMethod(
                controller, "jobTimeoutOrigin", key, user, ws);
    }
    private long timeoutOf(JsonNode arguments) {
        assertTrue(arguments.hasNonNull("timeout"),
                "arguments.timeout must be present, got: " + arguments);
        return arguments.get("timeout").asLong();
    }
    @SuppressWarnings("unchecked")
    private void seedToolCache(String tool, String serverId) {
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of(tool, serverId)));
        timestamps.put(TEST_WS_UUID, Instant.now());
    }
    private ResponseEntity<String> dispatch(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", "xhlease.v1.test.payload");
        return ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                accessContext(TEST_WS_UUID, "u-1"));
    }
    private static Object accessContext(String wsId, String userId) {
        try {
            Class<?> accessClass = Class.forName(
                    "com.cc01cc.p.xihe.cp.mcp.McpProxyController$AccessContext");
            var constructor = accessClass.getDeclaredConstructor(
                    String.class, String.class, String.class, boolean.class);
            constructor.setAccessible(true);
            return constructor.newInstance(wsId, userId, "app-session-clamp", true);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    private com.sun.net.httpserver.HttpServer okStub() throws java.io.IOException {
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[],\"isError\":false},\"id\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        return stub;
    }
    private ch.qos.logback.core.read.ListAppender<
            ch.qos.logback.classic.spi.ILoggingEvent> attachClampAppender() {
        ch.qos.logback.classic.Logger logbackLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                        .getLogger(com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyInvoke.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logbackLogger.addAppender(appender);
        return appender;
    }
    private void detachClampAppender(
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                .getLogger(com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyInvoke.class)).detachAppender(appender);
    }
    private java.util.List<String> clampMessages(
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        java.util.List<String> messages = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("event=job_timeout_clamp"))
                .toList();
        assertFalse(messages.isEmpty(), "job_timeout_clamp must be logged on every dispatch");
        return messages;
    }
}
