package com.cc01cc.p.xihe.cp.mcp;

import java.util.UUID;

public interface TerminalWorkspaceProjection {
    int releaseWorkspace(UUID workspaceId, String reason);

    int orphanWorkspace(UUID workspaceId, String reason);

    int unknownWorkspace(UUID workspaceId, String reason);
}
