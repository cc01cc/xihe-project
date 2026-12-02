package com.cc01cc.p.xihe.cp.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.McpServer;
import com.cc01cc.p.xihe.cp.entity.McpStdioServer;
import com.cc01cc.p.xihe.cp.entity.McpToolAlias;
import com.cc01cc.p.xihe.cp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.repository.McpStdioServerRepository;
import com.cc01cc.p.xihe.cp.repository.McpToolAliasRepository;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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

    /**
     * PLAN-0470: OAuth start registers the remote server under its fixed id/name.
     * Error messages match the legacy OAuth wire contract verbatim.
     */
    @Transactional
    public void registerOrValidateRemoteServer(String workspaceId, String serverId, String endpoint) {
        materialize(workspaceId);
        UUID id = UUID.fromString(serverId);
        remoteServers.findById(id).ifPresentOrElse(server -> {
            if (!workspaceId.equals(server.getWorkspaceId())) {
                throw new IllegalArgumentException("mcp_server_forbidden");
            }
            if (!server.isEnabled()) {
                throw new IllegalArgumentException("mcp_server_disabled");
            }
            server.setEndpoint(endpoint);
            remoteServers.save(server);
        }, () -> {
            McpServer server = new McpServer(workspaceId, serverId, endpoint);
            server.setId(id);
            server.setEnabled(true);
            remoteServers.save(server);
        });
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

    public List<StdioConfigView> listStdioConfigs(String workspaceId) {
        materialize(workspaceId);
        return stdioServers.findByWorkspaceIdOrderByNameAsc(workspaceId).stream()
                .map(this::stdioConfigView)
                .toList();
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

    public void replaceStdioConfigs(String workspaceId, Map<String, JsonNode> next) {
        next.keySet().forEach(McpProxyCatalogService::requireUserServerName);
        for (Map.Entry<String, JsonNode> entry : next.entrySet()) {
            rejectInstanceManaged(entry.getKey());
            if (entry.getValue().has("env")) {
                throw new IllegalArgumentException("stdio_env_unsupported");
            }
        }
        List<McpStdioServer> existing = stdioServers.findByWorkspaceIdOrderByNameAsc(workspaceId);
        for (McpStdioServer row : existing) {
            if (!next.containsKey(row.getName()) && !isInstanceManaged(row.getName())) {
                stdioServers.delete(row);
            }
        }
        for (Map.Entry<String, JsonNode> entry : next.entrySet()) {
            McpStdioServer row = stdioServers.findByWorkspaceIdAndName(workspaceId, entry.getKey())
                    .orElseGet(() -> new McpStdioServer(workspaceId, entry.getKey(), entry.getValue()));
            row.setConfig(entry.getValue());
            stdioServers.save(row);
        }
    }

    public List<RemoteServerConfigView> listEnabledRemoteConfigs(String workspaceId) {
        materialize(workspaceId);
        return remoteServers.findByWorkspaceIdAndEnabledTrue(workspaceId).stream()
                .map(McpProxyCatalogService::toRemoteServerConfigView)
                .toList();
    }

    private static RemoteServerConfigView toRemoteServerConfigView(McpServer server) {
        return new RemoteServerConfigView(server.getName(), server.getEndpoint(),
                server.getOauthClientId(), server.getOauthAuthorizationEndpoint(),
                server.getOauthTokenEndpoint(), server.getOauthRedirectUri(), server.getOauthScope(),
                canonicalId(server.getName()));
    }

    /**
     * task-984: the canonical grant-resource id of a server name, computed by the one
     * registry that owns the {@code mcp:} namespace. The read face must hand it out so
     * clients never rebuild {@code mcp:<rawName>} themselves — a raw name that is not in
     * canonical shape is refused by {@code GrantResourcePattern} on write.
     */
    private static String canonicalId(String serverName) {
        return com.cc01cc.p.xihe.cp.policy.ResourceNamespaces.canonicalMcpServerId(serverName);
    }

    /**
     * PLAN-0759 / BL-548: remote endpoint + optional server-level OAuth client
     * configuration. Both parts are written on the same row but through separate
     * setters, so a later {@code registerOrValidateRemoteServer} (which only
     * touches {@code endpoint}) never clears the OAuth block.
     */
    public void saveRemoteEndpoints(String workspaceId, Map<String, RemoteEndpointInput> endpoints) {
        endpoints.keySet().forEach(McpProxyCatalogService::requireUserServerName);
        for (Map.Entry<String, RemoteEndpointInput> entry : endpoints.entrySet()) {
            rejectInstanceManaged(entry.getKey());
            String name = entry.getKey();
            RemoteEndpointInput input = entry.getValue();
            McpServer row = remoteServers.findByWorkspaceIdAndName(workspaceId, name)
                    .orElseGet(() -> new McpServer(workspaceId, name, input.url()));
            row.setEndpoint(input.url());
            row.setEnabled(true);
            row.setOauthClientId(input.oauthClientId());
            row.setOauthAuthorizationEndpoint(input.oauthAuthorizationEndpoint());
            row.setOauthTokenEndpoint(input.oauthTokenEndpoint());
            row.setOauthRedirectUri(input.oauthRedirectUri());
            row.setOauthScope(input.oauthScope());
            remoteServers.save(row);
        }
    }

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
            // Non-UUID serverIds come from the mixed mcp-config map keys; they cannot
            // match a stored row, so treat them as absent rather than failing the start.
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

    /**
     * The write face refuses the CP-owned {@code __} prefix. Otherwise a caller holding
     * {@code MANAGE_WORKSPACE_MCP} could register a server literally named {@code __system__} and
     * inherit the built-in exclusion, bypassing the {@code mcp:} gate.
     */
    private static void requireUserServerName(String name) {
        if (name == null || name.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "MCP server name is required");
        }
        if (name.startsWith("__")) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "MCP server name must not start with '__' (reserved for CP-owned tools): " + name);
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
        return new StdioConfigView(
                server.getName(), server.getConfig(), server.getUpdatedAt(),
                canonicalId(server.getName()));
    }

    private void rejectInstanceManaged(String name) {
        if (isInstanceManaged(name)) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "MCP_SERVER_MANAGED_BY_INSTANCE",
                    "MCP server '" + name + "' is registered in the instance registry; "
                            + "edit it there instead of the workspace config");
        }
    }

    private boolean isInstanceManaged(String name) {
        return materialization != null && materialization.isInstanceManaged(name);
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

    /** {@code canonicalId} is read-only metadata (task-984); the stored server id is unchanged. */
    public record StdioConfigView(String name, JsonNode config, Instant updatedAt, String canonicalId) {
    }

    /**
     * PLAN-0759: server-level OAuth client configuration carried on the GET wire.
     * Field names match the UI's {@code RemoteMcpServer.oauth} shape verbatim —
     * a mismatch silently empties the UI list.
     */
    public record RemoteServerConfigView(String name, String endpoint,
                                          String oauthClientId, String oauthAuthorizationEndpoint,
                                          String oauthTokenEndpoint, String oauthRedirectUri,
                                          String oauthScope, String canonicalId) {
    }

    /** PLAN-0759: PUT input for one remote entry; oauth fields all nullable. */
    public record RemoteEndpointInput(String url, String oauthClientId, String oauthAuthorizationEndpoint,
                                      String oauthTokenEndpoint, String oauthRedirectUri, String oauthScope) {
    }

    public record RemoteServerView(String id, String name, String endpoint, String authMode) {
    }

    public record ToolAliasView(String workspaceId, String issuedName, String serverId,
                                String backendName, long generation) {
    }
}
