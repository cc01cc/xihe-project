package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.entity.McpServer;
import com.cc01cc.p.xihe.cp.entity.McpStdioServer;
import com.cc01cc.p.xihe.cp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.repository.McpStdioServerRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-1676: projects the instance registry into the workspace execution carriers.
 *
 * <p>The proxy and runtime still read {@code mcp_stdio_servers} / {@code mcp_remote_servers};
 * this service is the only writer of the rows it owns. The instance registry remains the single
 * registration source, and every read refreshes the projection when the instance catalog or the
 * workspace close-list changed. A hash row avoids a write on every steady-state tools/list.</p>
 */
@Service
public class InstanceMcpMaterializationService {

    private static final Logger logger = LoggerFactory.getLogger(InstanceMcpMaterializationService.class);

    private final InstanceMcpServerRepository servers;
    private final WorkspaceMcpDisabledRepository disabled;
    private final McpStdioServerRepository stdioServers;
    private final McpServerRepository remoteServers;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public InstanceMcpMaterializationService(
            InstanceMcpServerRepository servers,
            WorkspaceMcpDisabledRepository disabled,
            McpStdioServerRepository stdioServers,
            McpServerRepository remoteServers,
            NamedParameterJdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ObjectMapper json) {
        this.servers = servers;
        this.disabled = disabled;
        this.stdioServers = stdioServers;
        this.remoteServers = remoteServers;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
    }

    /** Called by the proxy read faces before they enumerate workspace servers. */
    public void synchronize(String workspaceId) {
        UUID workspace = workspaceId(workspaceId);
        if (workspace == null) {
            return;
        }
        try {
            List<InstanceMcpServer> rows = servers.findAllByOrderByNameAsc();
            Set<String> closed = closedNames(workspace);
            String hash = catalogHash(rows, closed);
            if (hash.equals(stateHash(workspace).orElse(null))
                    && mappingCount(workspace) == rows.size()
                    && projectionRowsPresent(workspace) == rows.size()) {
                return;
            }
            transactions.executeWithoutResult(status -> apply(workspace, rows, closed, hash));
        } catch (DataAccessException e) {
            // The H2 Java-lifecycle lane does not run Flyway and may not have the projection
            // tables. PostgreSQL is the only schema evidence lane; keep the existing execution
            // carriers readable instead of breaking tools/list.
            logger.warn("MCP materialization skipped for workspace {}: {}",
                    workspaceId, e.getClass().getSimpleName());
        }
    }

    /** True when a workspace-local write names a server the instance registry owns. */
    public boolean isInstanceManaged(String serverName) {
        return serverName != null && servers.findByName(serverName).isPresent();
    }

    /** The registry row behind one projected stdio server; used by the CP tool-face gate. */
    public Optional<InstanceMcpServer> instanceServer(String serverName) {
        return serverName == null ? Optional.empty() : servers.findByName(serverName);
    }

    private void apply(UUID workspace, List<InstanceMcpServer> rows, Set<String> closed, String hash) {
        Map<UUID, Mapping> mappings = mappings(workspace);
        Map<UUID, InstanceMcpServer> byId = new HashMap<>();
        for (InstanceMcpServer row : rows) {
            byId.put(row.getId(), row);
        }
        for (Mapping mapping : mappings.values()) {
            InstanceMcpServer instance = byId.get(mapping.instanceId());
            if (instance == null || !instance.getTransport().equals(mapping.transport())) {
                deleteProjectedRow(workspace, mapping);
            }
        }
        for (InstanceMcpServer row : rows) {
            if (InstanceMcpServer.TRANSPORT_STDIO.equals(row.getTransport())) {
                projectStdio(workspace, row, closed.contains(row.getName()));
            } else {
                projectRemote(workspace, row, closed.contains(row.getName()));
            }
        }
        jdbc.update("""
                INSERT INTO mcp_workspace_materialization_state
                    (workspace_id, catalog_hash, synced_at)
                VALUES (:workspace, :hash, now())
                ON CONFLICT (workspace_id) DO UPDATE
                  SET catalog_hash = EXCLUDED.catalog_hash, synced_at = EXCLUDED.synced_at
                """, new MapSqlParameterSource()
                .addValue("workspace", workspace)
                .addValue("hash", hash));
    }

    private void projectStdio(UUID workspace, InstanceMcpServer row, boolean closed) {
        if (row.getCommand() == null || row.getCommand().isBlank()) {
            logger.warn("Instance MCP server {} is stdio without a command; skipping projection",
                    row.getName());
            return;
        }
        ObjectNode config = json.createObjectNode();
        config.put("command", row.getCommand());
        if (row.getArgs() != null && row.getArgs().length > 0) {
            config.set("args", json.valueToTree(row.getArgs()));
        }
        McpStdioServer projected = stdioServers
                .findByWorkspaceIdAndName(workspace.toString(), row.getName())
                .orElseGet(() -> new McpStdioServer(workspace.toString(), row.getName(), config));
        projected.setConfig(config);
        projected.setEnabled(row.isEnabled() && !closed);
        stdioServers.save(projected);
        upsertMapping(workspace, row, InstanceMcpServer.TRANSPORT_STDIO, projected.getId());
    }

    private void projectRemote(UUID workspace, InstanceMcpServer row, boolean closed) {
        if (row.getEndpoint() == null || row.getEndpoint().isBlank()) {
            logger.warn("Instance MCP server {} is remote without an endpoint; skipping projection",
                    row.getName());
            return;
        }
        McpServer projected = remoteServers
                .findByWorkspaceIdAndName(workspace.toString(), row.getName())
                .orElseGet(() -> new McpServer(workspace.toString(), row.getName(), row.getEndpoint()));
        projected.setEndpoint(row.getEndpoint());
        projected.setEnabled(row.isEnabled() && !closed);
        projected.setAuthMode(row.getCredentialId() == null ? "no-auth" : "oauth");
        remoteServers.save(projected);
        upsertMapping(workspace, row, row.getTransport(), projected.getId());
    }

    private void deleteProjectedRow(UUID workspace, Mapping mapping) {
        try {
            if (InstanceMcpServer.TRANSPORT_STDIO.equals(mapping.transport())) {
                stdioServers.deleteById(mapping.rowId());
            } else {
                remoteServers.deleteById(mapping.rowId());
            }
        } catch (DataAccessException e) {
            logger.warn("Failed to delete stale MCP projection {} for workspace {}: {}",
                    mapping.rowId(), workspace, e.getClass().getSimpleName());
        }
        jdbc.update("""
                DELETE FROM mcp_workspace_materializations
                 WHERE workspace_id = :workspace AND instance_id = :instance
                """, new MapSqlParameterSource()
                .addValue("workspace", workspace)
                .addValue("instance", mapping.instanceId()));
    }

    private void upsertMapping(UUID workspace, InstanceMcpServer row, String transport, UUID rowId) {
        jdbc.update("""
                INSERT INTO mcp_workspace_materializations
                    (workspace_id, instance_id, transport, server_name, row_id, synced_at)
                VALUES (:workspace, :instance, :transport, :name, :row, now())
                ON CONFLICT (workspace_id, instance_id) DO UPDATE
                  SET transport = EXCLUDED.transport, server_name = EXCLUDED.server_name,
                      row_id = EXCLUDED.row_id, synced_at = EXCLUDED.synced_at
                """, new MapSqlParameterSource()
                .addValue("workspace", workspace)
                .addValue("instance", row.getId())
                .addValue("transport", transport)
                .addValue("name", row.getName())
                .addValue("row", rowId));
    }

    private Map<UUID, Mapping> mappings(UUID workspace) {
        List<Mapping> rows = jdbc.query("""
                SELECT instance_id, transport, row_id
                  FROM mcp_workspace_materializations
                 WHERE workspace_id = :workspace
                """, new MapSqlParameterSource("workspace", workspace),
                (rs, index) -> new Mapping(
                        rs.getObject("instance_id", UUID.class),
                        rs.getString("transport"),
                        rs.getObject("row_id", UUID.class)));
        Map<UUID, Mapping> result = new HashMap<>();
        for (Mapping row : rows) {
            result.put(row.instanceId(), row);
        }
        return result;
    }

    private long mappingCount(UUID workspace) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM mcp_workspace_materializations WHERE workspace_id = :workspace
                """, new MapSqlParameterSource("workspace", workspace), Long.class);
        return count == null ? 0L : count;
    }

    private long projectionRowsPresent(UUID workspace) {
        Long count = jdbc.queryForObject("""
                SELECT count(*)
                  FROM mcp_workspace_materializations m
                 WHERE m.workspace_id = :workspace
                   AND (
                       (m.transport = 'stdio' AND EXISTS (
                           SELECT 1 FROM mcp_stdio_servers s
                            WHERE s.id = m.row_id
                              AND s.workspace_id = :workspace
                              AND s.name = m.server_name))
                       OR
                       (m.transport <> 'stdio' AND EXISTS (
                           SELECT 1 FROM mcp_remote_servers r
                            WHERE r.id = m.row_id
                              AND r.workspace_id = :workspace
                              AND r.name = m.server_name))
                   )
                """, new MapSqlParameterSource("workspace", workspace), Long.class);
        return count == null ? 0L : count;
    }

    private Optional<String> stateHash(UUID workspace) {
        List<String> rows = jdbc.query("""
                SELECT catalog_hash FROM mcp_workspace_materialization_state
                 WHERE workspace_id = :workspace
                """, new MapSqlParameterSource("workspace", workspace),
                (rs, index) -> rs.getString("catalog_hash"));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private Set<String> closedNames(UUID workspace) {
        Set<String> names = new LinkedHashSet<>();
        for (WorkspaceMcpDisabled row : disabled.findByWorkspaceIdOrderByServerNameAsc(workspace)) {
            names.add(row.getServerName());
        }
        return names;
    }

    private static String catalogHash(List<InstanceMcpServer> rows, Set<String> closed) {
        List<InstanceMcpServer> ordered = new ArrayList<>(rows);
        ordered.sort(Comparator.comparing(InstanceMcpServer::getName));
        StringBuilder canonical = new StringBuilder();
        for (InstanceMcpServer row : ordered) {
            canonical.append(row.getId()).append('\u0000')
                    .append(row.getName()).append('\u0000')
                    .append(row.getTransport()).append('\u0000')
                    .append(row.getEndpoint()).append('\u0000')
                    .append(row.getCommand()).append('\u0000')
                    .append(row.getArgs() == null ? "" : String.join("\u0001", row.getArgs()))
                    .append('\u0000')
                    .append(row.getCwd()).append('\u0000')
                    .append(row.isEnabled()).append('\u0000')
                    .append(row.getCredentialId()).append('\u0000')
                    .append(row.getPackageId()).append('\u0000')
                    .append(row.getPackageVersion()).append('\u0000')
                    .append(row.getPackageDigest()).append('\u0000')
                    .append(row.getCatalogId()).append('\u0000')
                    .append(row.getUpdatedAt()).append('\u0002');
        }
        closed.stream().sorted().forEach(name -> canonical.append(name).append('\u0002'));
        return sha256(canonical.toString());
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static UUID workspaceId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private record Mapping(UUID instanceId, String transport, UUID rowId) {}
}
