package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.runtime.RuntimeMcpSessionClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The public contract of the `mcp/servers` query endpoint: camelCase field mapping with a
 * lowercase state, the error table, and authentication.
 */
class McpSessionStatusControllerTest {

    private WorkspaceService workspaceService;
    private RuntimeMcpSessionClient runtimeMcpSessionClient;
    private McpSessionStatusController controller;

    @BeforeEach
    void setUp() {
        workspaceService = Mockito.mock(WorkspaceService.class);
        runtimeMcpSessionClient = Mockito.mock(RuntimeMcpSessionClient.class);
        controller = new McpSessionStatusController(workspaceService, runtimeMcpSessionClient,
                new ObjectMapper());
        TenantContext.setUserId("user-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private RuntimeMcpSessionClient.Result ok(String body) {
        return new RuntimeMcpSessionClient.Result(false, 200, body);
    }

    @Test
    void mapsRuntimeWireToPublicCamelCaseAndKeepsLowercaseState() {
        when(runtimeMcpSessionClient.fetchServers("ws-1")).thenReturn(ok(
                "{\"servers\":[{\"server_id\":\"fs\",\"state\":\"ready\",\"attempt\":0,"
                        + "\"last_error\":null,\"since_ms\":1758182400000,\"epoch\":3}],\"count\":1,"
                        + "\"executionMode\":\"windows-mxc\",\"hostLane\":{\"lane\":\"mxc\","
                        + "\"processHost\":\"windows-host\",\"hostProcess\":true,"
                        + "\"entersMxcSandbox\":false,\"pathScopeAdvisoryOnly\":false,"
                        + "\"available\":true}}"));

        ResponseEntity<?> response = controller.mcpServers("ws-1");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertEquals(1, body.get("count"));
        assertEquals("windows-mxc", body.get("executionMode"));
        Map<?, ?> hostLane = (Map<?, ?>) body.get("hostLane");
        assertEquals("windows-host", hostLane.get("processHost"));
        assertEquals(true, hostLane.get("hostProcess"));
        assertEquals(false, hostLane.get("entersMxcSandbox"));
        List<?> servers = (List<?>) body.get("servers");
        assertEquals(1, servers.size());
        Map<?, ?> server = (Map<?, ?>) servers.get(0);
        assertEquals("fs", server.get("serverId"));
        assertEquals("ready", server.get("state"));
        assertEquals(0, server.get("attempt"));
        assertNull(server.get("lastError"));
        assertEquals(1758182400000L, server.get("sinceMs"));
        assertEquals(3L, server.get("epoch"));
        assertFalse(server.containsKey("server_id"), "wire key must not leak");
        assertFalse(server.containsKey("last_error"));
        assertFalse(server.containsKey("since_ms"));
    }

    @Test
    void keepsFailureReasonAndRestartingLiteral() {
        when(runtimeMcpSessionClient.fetchServers("ws-1")).thenReturn(ok(
                "{\"servers\":[{\"server_id\":\"search\",\"state\":\"restarting\",\"attempt\":2,"
                        + "\"last_error\":\"spawn ENOENT\",\"since_ms\":1,\"epoch\":0}],\"count\":1}"));

        Map<?, ?> body = (Map<?, ?>) controller.mcpServers("ws-1").getBody();
        Map<?, ?> server = (Map<?, ?>) ((List<?>) body.get("servers")).get(0);
        assertEquals("restarting", server.get("state"));
        assertEquals(2, server.get("attempt"));
        assertEquals("spawn ENOENT", server.get("lastError"));
    }

    @Test
    void passesThroughWhitelistedLifecycleErrors() {
        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 404,
                        "{\"code\":\"WORKSPACE_NOT_FOUND\"}"));
        ResponseEntity<?> notFound = controller.mcpServers("ws-1");
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
        assertEquals("WORKSPACE_NOT_FOUND", ((Map<?, ?>) notFound.getBody()).get("code"));

        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 409,
                        "{\"code\":\"WORKSPACE_DESTROYING\"}"));
        ResponseEntity<?> destroying = controller.mcpServers("ws-1");
        assertEquals(HttpStatus.CONFLICT, destroying.getStatusCode());
        assertEquals("WORKSPACE_DESTROYING", ((Map<?, ?>) destroying.getBody()).get("code"));

        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 409,
                        "{\"code\":\"WORKSPACE_BUSY\"}"));
        assertEquals(HttpStatus.CONFLICT, controller.mcpServers("ws-1").getStatusCode());

        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 503,
                        "{\"code\":\"WORKSPACE_MATERIALIZATION_FAILED\"}"));
        ResponseEntity<?> materializing = controller.mcpServers("ws-1");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, materializing.getStatusCode());
        assertEquals("WORKSPACE_MATERIALIZATION_FAILED",
                ((Map<?, ?>) materializing.getBody()).get("code"));
    }

    @Test
    void foldsUnknownHttpErrorsAndUnparseableBodiesTo502() {
        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 500, "{\"code\":\"RUNTIME_ERROR\"}"));
        assertRuntimeUnavailable(controller.mcpServers("ws-1"));

        when(runtimeMcpSessionClient.fetchServers("ws-1"))
                .thenReturn(new RuntimeMcpSessionClient.Result(false, 200, "not-json"));
        assertRuntimeUnavailable(controller.mcpServers("ws-1"));

        when(runtimeMcpSessionClient.fetchServers("ws-1")).thenReturn(
                new RuntimeMcpSessionClient.Result(true, 0, null));
        assertRuntimeUnavailable(controller.mcpServers("ws-1"));
    }

    @Test
    void hidesInaccessibleWorkspaceAs404WithoutCallingRuntime() {
        when(workspaceService.requireAccessibleWorkspace(eq("ws-1"), anyString()))
                .thenThrow(new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));

        ResponseEntity<?> response = controller.mcpServers("ws-1");

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("WORKSPACE_NOT_FOUND", ((Map<?, ?>) response.getBody()).get("code"));
        Mockito.verifyNoInteractions(runtimeMcpSessionClient);
    }

    @Test
    void hostLaneDeclarationKeepsHostCellsOutOfTheMxcSandbox() {
        when(runtimeMcpSessionClient.fetchServers("ws-1")).thenReturn(ok(
                "{\"servers\":[],\"count\":0,\"executionMode\":\"windows-host\","
                        + "\"hostLane\":{\"lane\":\"host\",\"processHost\":\"windows-host\","
                        + "\"hostProcess\":true,\"entersMxcSandbox\":false,"
                        + "\"pathScopeAdvisoryOnly\":true,\"available\":true}}"));

        Map<?, ?> body = (Map<?, ?>) controller.mcpServers("ws-1").getBody();
        assertEquals(0, body.get("count"));
        assertEquals("windows-host", body.get("executionMode"));
        Map<?, ?> hostLane = (Map<?, ?>) body.get("hostLane");
        assertEquals("host", hostLane.get("lane"));
        assertEquals("windows-host", hostLane.get("processHost"));
        assertEquals(true, hostLane.get("hostProcess"));
        assertEquals(false, hostLane.get("entersMxcSandbox"));
        assertEquals(true, hostLane.get("pathScopeAdvisoryOnly"));
    }

    @Test
    void dockerLaneIsUnavailableAndNeverClaimsHostCarrier() {
        when(runtimeMcpSessionClient.fetchServers("ws-1")).thenReturn(ok(
                "{\"servers\":[],\"count\":0,\"executionMode\":\"docker\","
                        + "\"hostLane\":{\"lane\":\"docker-frozen\",\"processHost\":\"windows-host\","
                        + "\"hostProcess\":false,\"entersMxcSandbox\":false,"
                        + "\"pathScopeAdvisoryOnly\":false,\"available\":false,"
                        + "\"reason\":\"UNSUPPORTED: Docker is frozen for stdio MCP;"
                        + " no host fallback\"}}"));

        Map<?, ?> body = (Map<?, ?>) controller.mcpServers("ws-1").getBody();
        assertEquals("docker", body.get("executionMode"));
        Map<?, ?> hostLane = (Map<?, ?>) body.get("hostLane");
        assertEquals("docker-frozen", hostLane.get("lane"));
        assertEquals(false, hostLane.get("hostProcess"));
        assertEquals(false, hostLane.get("available"));
        assertEquals("UNSUPPORTED: Docker is frozen for stdio MCP; no host fallback",
                hostLane.get("reason"));
    }

    @Test
    void rejectsMissingAuthenticationContext() {
        // The guard is an invariant fuse — @PreAuthorize guarantees a principal —
        // so it answers 403 FORBIDDEN (a permission outcome) instead of the 401 clients read as
        // "session expired" and log out on.
        TenantContext.clear();
        ResponseEntity<?> response = controller.mcpServers("ws-1");
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("FORBIDDEN", ((Map<?, ?>) response.getBody()).get("code"));
        assertEquals("Authentication context is required", ((Map<?, ?>) response.getBody()).get("detail"));
    }

    private static void assertRuntimeUnavailable(ResponseEntity<?> response) {
        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertEquals("RUNTIME_UNAVAILABLE", ((Map<?, ?>) response.getBody()).get("code"));
    }
}
