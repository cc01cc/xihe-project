package com.cc01cc.p.xihe.cp.mcp;

import tools.jackson.databind.JsonNode;
import com.cc01cc.p.xihe.cp.mcp.entity.McpServer;
import com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer;
import com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class McpProxyCatalogService {
    private final McpStdioServerRepository stdioServers;
    private final McpServerRepository remoteServers;
    private final McpToolAliasRepository aliases;
    private final InstanceMcpMaterializationService materialization;
    public McpProxyCatalogService(McpStdioServerRepository stdioServers,
                                  McpServerRepository remoteServers,
                                  McpToolAliasRepository aliases) {
        this(stdioServers, remoteServers, aliases, null);
    }
    @Autowired
    public McpProxyCatalogService(McpStdioServerRepository stdioServers,
                                  McpServerRepository remoteServers,
                                  McpToolAliasRepository aliases,
                                  InstanceMcpMaterializationService materialization) {
        this.stdioServers = stdioServers;
        this.remoteServers = remoteServers;
        this.aliases = aliases;
        this.materialization = materialization;
    }
    @Transactional(readOnly = true)
    public boolean isWorkspaceEnabledServer(String workspaceId, String serverId) {
        materialize(workspaceId);
        return remoteServers.findById(UUID.fromString(serverId))
                .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled())
                .isPresent();
    }
    public List<StdioServerView> listStdioServers(String workspaceId) {
        materialize(workspaceId);
        return stdioServers.findByWorkspaceIdOrderByNameAsc(workspaceId).stream()
                .map(this::stdioView)
                .toList();
    }
    public Optional<StdioServerView> findStdioServer(String workspaceId, String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return Optional.empty();
        }
        materialize(workspaceId);
        return stdioServers.findByWorkspaceIdAndName(workspaceId, serverId)
                .map(this::stdioView);
    }
    public Optional<StdioServerView> findEnabledStdioServer(String workspaceId, String serverId) {
        return findStdioServer(workspaceId, serverId).filter(StdioServerView::enabled);
    }
    public List<StdioConfigView> listEnabledStdioConfigs(String workspaceId) {
        materialize(workspaceId);
        return stdioServers.findByWorkspaceIdOrderByNameAsc(workspaceId).stream()
                .filter(McpStdioServer::isEnabled)
                .map(this::stdioConfigView)
                .toList();
    }
    public List<RemoteServerView> listEnabledRemoteServers(String workspaceId) {
        materialize(workspaceId);
        return remoteServers.findByWorkspaceIdAndEnabledTrue(workspaceId).stream()
                .map(McpProxyCatalogService::toRemoteServerView)
                .toList();
    }
    public Optional<McpServer> findEnabledRemoteServerRow(String workspaceId, String serverId) {
        materialize(workspaceId);
        try {
            return remoteServers.findById(UUID.fromString(serverId))
                    .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
    public Optional<RemoteServerView> findEnabledRemoteServer(String workspaceId, String serverId) {
        materialize(workspaceId);
        return remoteServers.findById(UUID.fromString(serverId))
                .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled())
                .map(McpProxyCatalogService::toRemoteServerView);
    }
    @Transactional(readOnly = true)
    public boolean isCatalogServer(String workspaceId, String serverId) {
        materialize(workspaceId);
        if (serverId == null || serverId.isBlank()) {
            return false;
        }
        try {
            return remoteServers.findById(UUID.fromString(serverId))
                    .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled())
                    .isPresent();
        } catch (IllegalArgumentException notUuid) {
            return stdioServers.findByWorkspaceIdAndName(workspaceId, serverId)
                    .filter(McpStdioServer::isEnabled)
                    .isPresent();
        }
    }
    private void materialize(String workspaceId) {
        if (materialization != null) {
            materialization.synchronize(workspaceId);
        }
    }
    private StdioServerView stdioView(McpStdioServer server) {
        InstanceMcpServer instance = materialization == null
                ? null
                : materialization.instanceServer(server.getName()).orElse(null);
        if (instance == null) {
            return new StdioServerView(server.getName(), server.isEnabled(), null, null);
        }
        String[] allowlist = instance.getToolAllowlist();
        return new StdioServerView(
                server.getName(),
                server.isEnabled(),
                server.getName() + "__",
                allowlist == null ? null : Arrays.asList(allowlist.clone()));
    }
    private StdioConfigView stdioConfigView(McpStdioServer server) {
        return new StdioConfigView(server.getName(), server.getConfig(), server.getUpdatedAt());
    }
    public List<ToolAliasView> listAliases(String workspaceId) {
        return aliases.findByWorkspaceId(UUID.fromString(workspaceId)).stream()
                .map(McpProxyCatalogService::toToolAliasView)
                .toList();
    }
    public Optional<ToolAliasView> findAliasByIssuedName(String workspaceId, String issuedName) {
        return aliases.findByWorkspaceIdAndIssuedName(UUID.fromString(workspaceId), issuedName)
                .map(McpProxyCatalogService::toToolAliasView);
    }
    public void saveAlias(ToolAliasView alias) {
        aliases.save(new McpToolAlias(alias.workspaceId(), alias.issuedName(), alias.serverId(),
                alias.backendName(), alias.generation()));
    }
    private static RemoteServerView toRemoteServerView(McpServer server) {
        return new RemoteServerView(server.getId().toString(), server.getName(),
                server.getEndpoint(), server.getAuthMode());
    }
    private static ToolAliasView toToolAliasView(McpToolAlias alias) {
        return new ToolAliasView(alias.getWorkspaceId().toString(), alias.getIssuedName(),
                alias.getServerId().toString(), alias.getBackendName(), alias.getGeneration());
    }
    public record StdioServerView(
            String name,
            boolean enabled,
            String toolPrefix,
            List<String> toolAllowlist) {
    }
    public record StdioConfigView(String name, JsonNode config, Instant updatedAt) {
    }
    public record RemoteServerView(String id, String name, String endpoint, String authMode) {
    }
    public record ToolAliasView(String workspaceId, String issuedName, String serverId,
                                String backendName, long generation) {
    }
}
