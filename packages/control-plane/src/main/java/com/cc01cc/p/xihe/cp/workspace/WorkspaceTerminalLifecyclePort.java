package com.cc01cc.p.xihe.cp.workspace;

import java.util.UUID;

/**
 * Workspace-owned lifecycle projection for terminal sandboxes.
 *
 * <p>The workspace slice owns release/orphan/unknown decisions. The MCP terminal
 * registry implements this port without making workspace depend on MCP
 * implementation types.</p>
 */
public interface WorkspaceTerminalLifecyclePort {
    int releaseWorkspace(UUID workspaceId, String reason);

    int orphanWorkspace(UUID workspaceId, String reason);

    int unknownWorkspace(UUID workspaceId, String reason);
}
