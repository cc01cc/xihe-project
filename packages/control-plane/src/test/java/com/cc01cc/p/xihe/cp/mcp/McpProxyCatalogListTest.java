package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpProxyCatalogListTest extends McpProxyTestBase {
    @Test
    @SuppressWarnings("unchecked")
    void handleToolsList_mergesRemoteToolsAndCallReachesFake() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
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
            assertTrue(listResp.getBody().contains("\"id\":2"),
                    "merged list must echo the caller's JSON-RPC id, got: " + listResp.getBody());
            assertTrue(listResp.getBody().contains("\"resultType\":\"complete\""),
                    "modern result must carry resultType, got: " + listResp.getBody());
            assertTrue(listResp.getBody().contains("\"cacheScope\":\"private\""),
                    "modern result must carry cacheScope, got: " + listResp.getBody());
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
            seedToolCacheExpired("stale_tool", STDIO_SERVER_NAME);
            ResponseEntity<String> expired = callTool(body);
            assertEquals(HttpStatus.OK, expired.getStatusCode(), expired.getBody());
            assertEquals(1, stdioListHits.get());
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
}
