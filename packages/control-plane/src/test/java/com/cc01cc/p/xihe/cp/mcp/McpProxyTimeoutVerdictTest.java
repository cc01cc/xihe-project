package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.UUID;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpProxyTimeoutVerdictTest extends McpProxyTestBase {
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
        assertEquals(29L, ((Number) waits.get("fake_echo")).longValue());
        assertEquals("per-call", origins.get("fake_echo"));
        assertEquals(29L, ((Number) waits.get("execute_command")).longValue());
        assertEquals("per-call", origins.get("execute_command"));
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
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        server.setToolTimeoutS(90);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        seedToolCache("fake_echo", server.getId().toString());
        Map<String, Object> payload = toolTimeoutService.toolTimeoutPayload(TEST_WS_UUID, "u-1", Map.of());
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
            headers.set("X-Xihe-Tool-Timeout-S", "9999");
            headers.set("X-Xihe-Tool-Timeout-Origin", "config");
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertEquals("25", outboundTimeout[0]);
            assertEquals("per-call", outboundOrigin[0]);
            assertNull(leakedPerCall[0], "入站 per-call 头不得透传给 Runtime");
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
            assertEquals("30", outboundTimeout[0]);
            assertEquals("config", outboundOrigin[0]);
        } finally {
            stub.stop(0);
        }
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
