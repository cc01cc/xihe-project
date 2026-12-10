package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.mcp.entity.McpServer;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * task-2207: the runtime face of the Session grant.
 *
 * <p>{@code tools/list} and {@code tools/call} both consult this gate. The gate reads the
 * <b>Run's frozen grant</b> when the call carries {@code X-Chat-Run-Id}; a missing freeze is
 * refused. Only run-less discovery may use the Session's live grant. CP-owned and Runtime
 * built-in tools are not narrowed here — their face is governed by {@code toolMode} and the
 * policy engine, which is a different layer on purpose.</p>
 */
@Component
public class SessionToolGrantGate {

    private final SessionGrantService grants;
    private final McpServerRepository remoteServers;

    public SessionToolGrantGate(SessionGrantService grants, McpServerRepository remoteServers) {
        this.grants = grants;
        this.remoteServers = remoteServers;
    }

    /** The limits a call must satisfy, or empty when no grant narrows this Session. */
    public Optional<SessionGrantService.GrantLimits> limits(String runId, String sessionId) {
        try {
            return grants.limits(runId, sessionId);
        } catch (RuntimeException unreadable) {
            // A grant that cannot be read must not become a silent "allow": the caller treats an
            // exception as a refusal (McpProxyInvoke maps it to a tool error).
            throw unreadable;
        }
    }

    /** {@code true} when the issued tool belongs to the frozen selection. */
    public boolean allows(String wsId, Optional<SessionGrantService.GrantLimits> limits,
                          String issuedToolName, String serverId) {
        if (limits.isEmpty()) {
            return true;
        }
        if (serverId == null) {
            return false;
        }
        if (ResourceNamespaces.isBuiltinMcpServerId(serverId)) {
            return true;
        }
        return grants.allowsTool(limits.get(), issuedToolName, serverName(wsId, serverId));
    }

    /** Drops every tool outside the frozen selection. Built-ins pass through unchanged. */
    public List<Map<String, Object>> filter(String wsId, Optional<SessionGrantService.GrantLimits> limits,
                                            List<Map<String, Object>> tools,
                                            Map<String, String> mapping) {
        if (limits.isEmpty()) {
            return tools;
        }
        List<Map<String, Object>> kept = new ArrayList<>(tools.size());
        for (Map<String, Object> tool : tools) {
            Object name = tool.get("name");
            if (!(name instanceof String toolName)) {
                continue;
            }
            String serverId = mapping.get(toolName);
            if (allows(wsId, limits, toolName, serverId)) {
                kept.add(tool);
            }
        }
        return kept;
    }

    public boolean allowsCredential(Optional<SessionGrantService.GrantLimits> limits, String credentialId) {
        if (limits.isEmpty()) {
            return true;
        }
        UUID id;
        try {
            id = UUID.fromString(credentialId);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        return grants.allowsCredential(limits.get(), id);
    }

    public boolean allowsSkill(Optional<SessionGrantService.GrantLimits> limits, String skillId) {
        if (limits.isEmpty()) {
            return true;
        }
        UUID id;
        try {
            id = UUID.fromString(skillId);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        return grants.allowsSkill(limits.get(), id);
    }

    /** The workspace catalog name behind a proxy server id: stdio ids are names, remote ids are uuids. */
    private String serverName(String wsId, String serverId) {
        try {
            UUID id = UUID.fromString(serverId);
            return remoteServers.findById(id)
                    .filter(server -> wsId.equals(server.getWorkspaceId()))
                    .map(McpServer::getName)
                    .orElse(null);
        } catch (IllegalArgumentException notUuid) {
            return serverId;
        }
    }
}
