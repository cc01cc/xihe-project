package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.entity.McpServer;
import com.cc01cc.p.xihe.cp.entity.McpStdioServer;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.repository.McpToolAliasRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpProxyCatalogServiceTest {

    @Test
    void registersOAuthRemoteWithTheFixedServerId() {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        when(remote.save(any(McpServer.class))).thenAnswer(invocation -> invocation.getArgument(0));
        McpProxyCatalogService service = new McpProxyCatalogService(stdio, remote, aliases);
        String serverId = UUID.randomUUID().toString();

        service.registerOrValidateRemoteServer("workspace-1", serverId, "https://mcp.example/rpc");

        org.mockito.ArgumentCaptor<McpServer> saved = org.mockito.ArgumentCaptor.forClass(McpServer.class);
        org.mockito.Mockito.verify(remote).save(saved.capture());
        assertEquals(UUID.fromString(serverId), saved.getValue().getId());
        assertEquals("workspace-1", saved.getValue().getWorkspaceId());
        assertEquals(serverId, saved.getValue().getName());
        assertEquals("https://mcp.example/rpc", saved.getValue().getEndpoint());
        assertTrue(saved.getValue().isEnabled());
    }

    @Test
    void updatesOnlyAnEnabledServerOwnedByTheWorkspace() {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        McpProxyCatalogService service = new McpProxyCatalogService(stdio, remote, aliases);
        UUID serverId = UUID.randomUUID();
        String rawId = serverId.toString();
        McpServer server = new McpServer("workspace-1", rawId, "https://old.example/rpc");
        server.setId(serverId);
        server.setEnabled(true);
        when(remote.findById(serverId)).thenReturn(Optional.of(server));
        when(remote.save(any(McpServer.class))).thenAnswer(invocation -> invocation.getArgument(0));

        assertTrue(service.isWorkspaceEnabledServer("workspace-1", rawId));
        assertFalse(service.isWorkspaceEnabledServer("workspace-2", rawId));
        service.registerOrValidateRemoteServer("workspace-1", rawId, "https://new.example/rpc");

        assertEquals("https://new.example/rpc", server.getEndpoint());
    }

    @Test
    void rejectsForeignOrDisabledExistingServersWithLegacyCodes() {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        McpProxyCatalogService service = new McpProxyCatalogService(stdio, remote, aliases);
        UUID serverId = UUID.randomUUID();
        String rawId = serverId.toString();
        McpServer foreign = new McpServer("workspace-2", rawId, "https://mcp.example/rpc");
        foreign.setId(serverId);
        foreign.setEnabled(true);
        when(remote.findById(serverId)).thenReturn(Optional.of(foreign));
        IllegalArgumentException foreignError = assertThrows(IllegalArgumentException.class,
                () -> service.registerOrValidateRemoteServer("workspace-1", rawId, "https://new.example/rpc"));
        assertEquals("mcp_server_forbidden", foreignError.getMessage());

        foreign.setWorkspaceId("workspace-1");
        foreign.setEnabled(false);
        IllegalArgumentException disabledError = assertThrows(IllegalArgumentException.class,
                () -> service.registerOrValidateRemoteServer("workspace-1", rawId, "https://new.example/rpc"));
        assertEquals("mcp_server_disabled", disabledError.getMessage());
    }

    @Test
    void rejectsStdioEnvBecauseRuntimeDoesNotInjectIt() throws Exception {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        McpProxyCatalogService service = new McpProxyCatalogService(stdio, remote, aliases);
        JsonNode config = new ObjectMapper().readTree(
                "{\"command\":\"npx\",\"args\":[\"-y\",\"@playwright/mcp\"],\"env\":{\"TOKEN\":\"x\"}}");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.replaceStdioConfigs("workspace-1", Map.of("playwright", config)));

        assertEquals("stdio_env_unsupported", error.getMessage());
    }

    @Test
    void materializesBeforeReadingAndRefusesInstanceManagedWrites() throws Exception {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        InstanceMcpMaterializationService materialization =
                mock(InstanceMcpMaterializationService.class);
        when(stdio.findByWorkspaceIdOrderByNameAsc("workspace-1")).thenReturn(List.of());
        McpProxyCatalogService service =
                new McpProxyCatalogService(stdio, remote, aliases, materialization);

        service.listStdioServers("workspace-1");
        verify(materialization).synchronize("workspace-1");

        when(materialization.isInstanceManaged("instance-owned")).thenReturn(true);
        CpApiException error = assertThrows(CpApiException.class,
                () -> service.replaceStdioConfigs("workspace-1",
                        Map.of("instance-owned", new ObjectMapper().readTree(
                                "{\"command\":\"node\",\"args\":[\"server.js\"]}"))));
        assertEquals("MCP_SERVER_MANAGED_BY_INSTANCE", error.getCode());
    }

    @Test
    void enabledStdioLookupExcludesDisabledRows() {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        McpStdioServer row = new McpStdioServer(
                "workspace-1", "local", new ObjectMapper().createObjectNode());
        row.setEnabled(false);
        when(stdio.findByWorkspaceIdAndName("workspace-1", "local"))
                .thenReturn(Optional.of(row));
        when(stdio.findByWorkspaceIdOrderByNameAsc("workspace-1"))
                .thenReturn(List.of(row));
        McpProxyCatalogService service = new McpProxyCatalogService(stdio, remote, aliases);

        assertTrue(service.findStdioServer("workspace-1", "local").isPresent());
        assertTrue(service.findEnabledStdioServer("workspace-1", "local").isEmpty());
        assertTrue(service.listEnabledStdioConfigs("workspace-1").isEmpty());
    }

    @Test
    void replaceStdioConfigsKeepsInstanceManagedRowsOutOfTheWorkspaceList() throws Exception {
        McpStdioServerRepository stdio = mock(McpStdioServerRepository.class);
        McpServerRepository remote = mock(McpServerRepository.class);
        McpToolAliasRepository aliases = mock(McpToolAliasRepository.class);
        InstanceMcpMaterializationService materialization =
                mock(InstanceMcpMaterializationService.class);
        McpStdioServer instanceRow = new McpStdioServer(
                "workspace-1", "instance-owned",
                new ObjectMapper().readTree("{\"command\":\"node\",\"args\":[\"server.js\"]}"));
        when(stdio.findByWorkspaceIdOrderByNameAsc("workspace-1"))
                .thenReturn(List.of(instanceRow));
        when(materialization.isInstanceManaged("instance-owned")).thenReturn(true);
        McpProxyCatalogService service =
                new McpProxyCatalogService(stdio, remote, aliases, materialization);

        service.replaceStdioConfigs("workspace-1", Map.of());

        verify(stdio, never()).delete(instanceRow);
    }
}
