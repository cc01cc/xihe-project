package com.cc01cc.p.xihe.cp.workspace;

import java.util.UUID;

public interface WorkspaceTerminalLifecyclePort {
    int releaseWorkspace(UUID workspaceId, String reason);
    int orphanWorkspace(UUID workspaceId, String reason);
    int unknownWorkspace(UUID workspaceId, String reason);
}
