package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.rag.RagWorkspaceAccessPort;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.stereotype.Component;

/** Chat-owned adapter for workspace reachability used by the RAG settings surface. */
@Component
public class ChatRagWorkspaceAccessAdapter implements RagWorkspaceAccessPort {

    private final WorkspaceService workspaces;

    public ChatRagWorkspaceAccessAdapter(WorkspaceService workspaces) {
        this.workspaces = workspaces;
    }

    @Override
    public void requireAccessible(String workspaceId, String userId) {
        workspaces.requireAccessibleWorkspace(workspaceId, userId);
    }
}
