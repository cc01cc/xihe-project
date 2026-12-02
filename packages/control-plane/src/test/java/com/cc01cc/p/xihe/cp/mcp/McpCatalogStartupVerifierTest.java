package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class McpCatalogStartupVerifierTest {
    @Test
    void verifiesRuntimeToolsAndStopsSession() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/runtime/workspaces/ws/mcp/", exchange -> {
            byte[] body = ("DELETE".equals(exchange.getRequestMethod())
                    ? "{}" : "{\"result\":{\"tools\":[{\"name\":\"browser_navigate\"}]}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            InstanceMcpMaterializationService materialization = mock(InstanceMcpMaterializationService.class);
            McpCatalogStartupVerifier verifier = new McpCatalogStartupVerifier(mock(WorkspaceService.class),
                    materialization, new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-token");
            verifier.verify("ws", "playwright");
            verify(materialization).synchronize("ws");
            assertTrue(verifier.stop("ws", "playwright"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsEmptyToolList() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"result\":{\"tools\":[]}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            McpCatalogStartupVerifier verifier = new McpCatalogStartupVerifier(mock(WorkspaceService.class),
                    mock(InstanceMcpMaterializationService.class), new ObjectMapper(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "test-token");
            CpApiException error = assertThrows(CpApiException.class,
                    () -> verifier.verify("ws", "playwright"));
            assertEquals("MCP_STARTUP_FAILED", error.getCode());
        } finally {
            server.stop(0);
        }
    }
}
