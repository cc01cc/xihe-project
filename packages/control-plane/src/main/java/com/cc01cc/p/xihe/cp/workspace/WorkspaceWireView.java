package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.WorkspaceWriteGuard;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.AtomNames;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceEnvPolicy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Workspace wire projection (kept out of the controller so its routing surface stays bounded). */
final class WorkspaceWireView {

    private WorkspaceWireView() {
    }

    static Map<String, Object> toMap(Workspace workspace, String ownerId, String userId,
            boolean canSeeHostPaths, String workspaceRole, List<WorkspaceRoot> roots,
            WorkspaceEnvPolicy envPolicy, boolean includeRuntimeEnvValues) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", workspace.getId());
        view.put("name", workspace.getName());
        view.put("description", workspace.getDescription());
        view.put("ownerId", ownerId);
        view.put("storageBackend", workspace.getStorageBackend());
        view.put("storageRef", workspace.getStorageRef());
        view.put("storageMode", workspace.getStorageMode());
        view.put("hostPath", canSeeHostPaths ? workspace.getHostPath() : null);
        view.put("defaultWorkingRootId", workspace.getDefaultWorkingRootId());
        view.put("roots", roots == null ? List.of() : roots.stream()
                .map(root -> rootToMap(workspace, root, canSeeHostPaths)).toList());
        view.put("executionMode", workspace.getExecutionMode());
        view.put("generation", workspace.getGeneration());
        view.put("workspaceRole", workspaceRole);
        view.put("canWrite", WorkspaceWriteGuard.atomsFor(workspaceRole)
                .contains(AtomNames.action(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT)));
        view.put("runtimeEnv", envPolicy.view(workspace, includeRuntimeEnvValues, canSeeHostPaths));
        view.put("createdAt", workspace.getCreatedAt() == null ? null : workspace.getCreatedAt().toString());
        view.put("updatedAt", workspace.getUpdatedAt() == null ? null : workspace.getUpdatedAt().toString());
        return view;
    }

    static Map<String, Object> rootToMap(Workspace workspace, WorkspaceRoot root,
            boolean canSeePaths) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", root.getId());
        view.put("alias", root.getAlias());
        view.put("position", root.getPosition());
        view.put("default", root.getId() != null
                && root.getId().equals(workspace.getDefaultWorkingRootId()));
        view.put("access", root.getAccess() == null ? WorkspaceRoot.ACCESS_WRITE : root.getAccess());
        view.put("path", canSeePaths ? workspaceRelativeRootPath(workspace, root) : null);
        return view;
    }

    private static String workspaceRelativeRootPath(Workspace workspace, WorkspaceRoot root) {
        String base = workspace.getHostPath();
        String candidate = root.getHostPath();
        if (base == null || candidate == null) {
            return null;
        }
        String normalizedBase = PathKey.lexical(base);
        String normalizedCandidate = PathKey.lexical(candidate);
        if (normalizedBase == null || normalizedBase.isEmpty() || normalizedCandidate == null) {
            return null;
        }
        if (PathKey.sameLexical(candidate, base) || !PathKey.withinLexical(candidate, base)) {
            return null;
        }
        String relative = normalizedCandidate.substring(normalizedBase.length() + 1);
        return relative.isEmpty() ? null : relative;
    }
}
