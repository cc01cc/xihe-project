package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * task-1504 (tool-and-mcp-design §7): the workspace close-list over the instance MCP registry.
 *
 * <p>The instance catalog is default-on: {@link #effective(String)} projects "instance enabled AND
 * not closed by this workspace". A workspace therefore stores only the names it turns off, and a
 * newly registered instance server is effective immediately. Deleting an instance server cascades
 * through {@code workspace_mcp_disabled.server_name}; disabling it drops out of the effective
 * projection through the {@code enabled} filter, so neither path leaves a dangling entry.</p>
 *
 * <p>The effective projection is deliberately narrow: name, transport, label and enabled only. It
 * must never expose {@code credentialId}, {@code credentialScope}, the raw {@code endpoint}/url or
 * the tool allowlist — those stay on the instance-admin face.</p>
 */
@Service
public class WorkspaceMcpScopeService {

    private static final int MAX_NAME_LENGTH = 255;
    private static final String RESOURCE_TYPE = "workspace_mcp_settings";

    private final WorkspaceMcpDisabledRepository disabled;
    private final InstanceMcpServerRepository servers;
    private final WorkspaceService workspaces;
    private final AuditLogger audit;

    public WorkspaceMcpScopeService(WorkspaceMcpDisabledRepository disabled,
                                    InstanceMcpServerRepository servers,
                                    WorkspaceService workspaces,
                                    AuditLogger audit) {
        this.disabled = disabled;
        this.servers = servers;
        this.workspaces = workspaces;
        this.audit = audit;
    }

    /** The close-list of one workspace, in name order. Callers gate this as owner/workspace-admin. */
    @Transactional(readOnly = true)
    public SettingsView settings(String workspaceId) {
        UUID workspaceUuid = requireWorkspace(workspaceId).getId();
        List<String> names = disabled.findByWorkspaceIdOrderByServerNameAsc(workspaceUuid).stream()
                .map(WorkspaceMcpDisabled::getServerName)
                .toList();
        return new SettingsView(names, names.size());
    }

    /**
     * Full replacement of the close-list. Every name must exist in the instance registry — a stale
     * name is a client error because the cascade already removed rows for deleted servers.
     */
    @Transactional
    public SettingsView replaceSettings(String actorUserId, String workspaceId, UpdateRequest request) {
        UUID workspaceUuid = requireWorkspace(workspaceId).getId();
        if (request == null || request.disabled() == null) {
            throw badRequest("disabled is required; send an empty array to re-enable everything");
        }
        Set<String> registered = servers.findAllByOrderByNameAsc().stream()
                .map(InstanceMcpServer::getName)
                .collect(Collectors.toSet());
        Set<String> names = new LinkedHashSet<>();
        for (String raw : request.disabled()) {
            String name = raw == null ? "" : raw.trim();
            if (name.isEmpty()) {
                throw badRequest("server names must not be blank");
            }
            if (name.length() > MAX_NAME_LENGTH) {
                throw badRequest("server names must be at most " + MAX_NAME_LENGTH + " characters");
            }
            if (!registered.contains(name)) {
                throw badRequest("Unknown instance MCP server: " + name);
            }
            names.add(name);
        }

        disabled.deleteByWorkspaceId(workspaceUuid);
        disabled.flush();
        for (String name : names) {
            disabled.save(new WorkspaceMcpDisabled(workspaceUuid, name));
        }
        audit.recordDurableChange(actorUserId, workspaceId, "workspace_mcp_settings_updated",
                RESOURCE_TYPE, workspaceId, "disabledCount=" + names.size());
        return new SettingsView(List.copyOf(names), names.size());
    }

    /**
     * Member-visible effective list: instance servers that are enabled and not closed by this
     * workspace. The response shape is fixed and carries no credential reference or endpoint value.
     */
    @Transactional(readOnly = true)
    public EffectiveList effective(String workspaceId) {
        UUID workspaceUuid = requireWorkspace(workspaceId).getId();
        Set<String> closed = disabled.findByWorkspaceIdOrderByServerNameAsc(workspaceUuid).stream()
                .map(WorkspaceMcpDisabled::getServerName)
                .collect(Collectors.toSet());
        List<EffectiveServer> list = new ArrayList<>();
        for (InstanceMcpServer row : servers.findAllByOrderByNameAsc()) {
            if (!row.isEnabled() || closed.contains(row.getName())) {
                continue;
            }
            // The registry has no provider column in the MVP; `label` is the display fallback.
            list.add(new EffectiveServer(row.getName(), row.getTransport(), row.getName(), true));
        }
        return new EffectiveList(list, list.size());
    }

    private Workspace requireWorkspace(String workspaceId) {
        return workspaces.requireActiveWorkspace(workspaceId);
    }

    private static CpApiException badRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    /** One workspace's close-list. */
    public record SettingsView(List<String> disabled, int count) {
    }

    /** PUT body: full replacement of the close-list. */
    public record UpdateRequest(List<String> disabled) {
    }

    /** Member-visible projection — intentionally no credentialId/credentialScope/url/toolAllowlist. */
    public record EffectiveServer(String name, String transport, String label, boolean enabled) {
    }

    /** Effective list for a workspace. */
    public record EffectiveList(List<EffectiveServer> servers, int count) {
    }
}
