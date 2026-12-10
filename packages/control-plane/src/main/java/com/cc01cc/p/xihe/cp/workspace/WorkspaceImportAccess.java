package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.stereotype.Service;

@Service
public class WorkspaceImportAccess {
    private final WorkspaceService workspaces;
    private final WorkspaceBackendPolicy backendPolicy;

    public WorkspaceImportAccess(WorkspaceService workspaces, WorkspaceBackendPolicy backendPolicy) {
        this.workspaces = workspaces;
        this.backendPolicy = backendPolicy;
    }

    public void requireReadable(String workspaceId, String userId) {
        workspaces.requireAccessibleWorkspace(workspaceId, userId);
    }

    public void requireWritable(String workspaceId, String userId) {
        Workspace workspace = workspaces.requireAccessibleWorkspace(workspaceId, userId);
        backendPolicy.requireOperationAllowed(workspace);
    }
}
