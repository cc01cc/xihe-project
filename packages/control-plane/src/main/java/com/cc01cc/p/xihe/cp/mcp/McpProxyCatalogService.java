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

/** MCP-owned persistence operations for proxy server and sticky-alias metadata. */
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

    /**
     * PLAN-0470: OAuth binding reads a workspace-scoped enabled remote server
     * through the MCP owner instead of touching {@code McpServerRepository}.
     */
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

    /**
     * Execution/dispatch callers must use the enabled view. The broader
     * {@link #findStdioServer} remains for configuration readback and policy
     * naming so a disabled row stays visible without becoming runnable.
     */
    public Optional<StdioServerView> findEnabledStdioServer(String workspaceId, String serverId) {
        return findStdioServer(workspaceId, serverId).filter(StdioServerView::enabled);
    }

    /**
     * Runtime-facing view. Disabled rows stay visible through the workspace
     * configuration readback above, but must never be projected as executable
     * stdio registrations.
     */
    public List<StdioConfigView> listEnabledStdioConfigs(String workspaceId) {
        materialize(workspaceId);
        return stdioServers.findByWorkspaceIdOrderByNameAsc(workspaceId).stream()
                .filter(McpStdioServer::isEnabled)
                .map(this::stdioConfigView)
                .toList();
    }

    /** The instance registry is the only registration point; workspace rows are projections. */

    public List<RemoteServerView> listEnabledRemoteServers(String workspaceId) {
        materialize(workspaceId);
        return remoteServers.findByWorkspaceIdAndEnabledTrue(workspaceId).stream()
                .map(McpProxyCatalogService::toRemoteServerView)
                .toList();
    }

    /**
     * PLAN-0759 / BL-548 (D2): the OAuth start path reads the stored server-level OAuth
     * block so stored values win over blank request parameters. Returns the raw row.
     */
    public Optional<McpServer> findEnabledRemoteServerRow(String workspaceId, String serverId) {
        materialize(workspaceId);
        try {
            return remoteServers.findById(UUID.fromString(serverId))
                    .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled());
        } catch (IllegalArgumentException e) {
            // Only the registry's projected rows are addressable here; a malformed id is
            // absent, not a reason to fail the whole OAuth start.
            return Optional.empty();
        }
    }

    public Optional<RemoteServerView> findEnabledRemoteServer(String workspaceId, String serverId) {
        materialize(workspaceId);
        return remoteServers.findById(UUID.fromString(serverId))
                .filter(server -> workspaceId.equals(server.getWorkspaceId()) && server.isEnabled())
                .map(McpProxyCatalogService::toRemoteServerView);
    }

    /**
     * task-870 / D-1921: positive enumeration for the {@code mcp:} resource. A gateway id is
     * appended only when it resolves to a real catalog row (an enabled remote UUID, or an enabled
     * stdio server name). CP-owned ids ({@code __system__}/{@code __cp__}) have no row and are
     * therefore excluded structurally, not by a growing exception list.
     */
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

    /**
     * One projected stdio server plus the instance-owned tool policy. A non-null prefix means the
     * CP publishes {@code <server>__<backendName>} so an instance MCP cannot take a built-in name.
     */
    public record StdioServerView(
            String name,
            boolean enabled,
            String toolPrefix,
            List<String> toolAllowlist) {
    }

    /** Runtime-facing projected row; there is no workspace configuration write face. */
    public record StdioConfigView(String name, JsonNode config, Instant updatedAt) {
    }

    public record RemoteServerView(String id, String name, String endpoint, String authMode) {
    }

    public record ToolAliasView(String workspaceId, String issuedName, String serverId,
                                String backendName, long generation) {
    }
}
