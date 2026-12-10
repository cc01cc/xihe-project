package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpProxyCatalogServiceTest {

    @Test
    void materializesBeforeReading() {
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

}
