package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import org.springframework.stereotype.Component;
import java.util.Optional;
import java.util.UUID;

@Component
public class FsResourceKeys {
    private final WorkspaceRepository workspaces;
    private final WorkspaceRootRepository roots;
    public FsResourceKeys(WorkspaceRepository workspaces, WorkspaceRootRepository roots) {
        this.workspaces = workspaces;
        this.roots = roots;
    }
    public static String declarationKey(String workspaceId, String rootHostPath, String candidatePath) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        String root = PathKey.lexical(rootHostPath);
        String candidate = PathKey.lexical(candidatePath);
        if (root == null || candidate == null || !PathKey.withinLexical(candidate, root)) {
            return null;
        }
        String relative = candidate.equals(root) ? "" : candidate.substring(root.length() + 1);
        if (relative.indexOf(':') >= 0) {
            return null;
        }
        String key = ResourceIdentity.DECLARATION_PREFIX + workspaceId.trim();
        return relative.isEmpty() ? key : key + "/" + relative;
    }
    private static final int MAX_RELATIVE_LENGTH = 1024;
    public static String declarationKeyFromRelative(String workspaceId, String rootHostPath,
                                                    String relativePath) {
        if (workspaceId == null || workspaceId.isBlank() || PathKey.lexical(rootHostPath) == null) {
            return null;
        }
        String relative = plainRelative(relativePath);
        if (relative == null) {
            return null;
        }
        return ResourceIdentity.DECLARATION_PREFIX + workspaceId.trim() + "/" + relative;
    }
    static String plainRelative(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().replace('\\', '/');
        if (value.isEmpty() || value.length() > MAX_RELATIVE_LENGTH || value.startsWith("/")) {
            return null;
        }
        if (value.indexOf(':') >= 0 || value.indexOf('*') >= 0 || value.indexOf('?') >= 0) {
            return null;
        }
        if (PathKey.isUncOrExtended(value) || PathKey.hasDotSegments(value)) {
            return null;
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty()) {
            return null;
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty()) {
                return null;
            }
        }
        return value;
    }
    public String declarationKeyForRelative(String workspaceId, String relativePath) {
        UUID id = parseWorkspaceId(workspaceId);
        if (id == null) {
            return null;
        }
        return workspaces.findById(id)
                .map(workspace -> declarationKeyFromRelative(id.toString(), workspace.getHostPath(),
                        relativePath))
                .orElse(null);
    }
    public String declarationKeyFor(String workspaceId, String candidatePath) {
        UUID id = parseWorkspaceId(workspaceId);
        if (id == null) {
            return null;
        }
        Optional<Workspace> workspace = workspaces.findById(id);
        return workspace.map(value -> declarationKey(id.toString(), value.getHostPath(), candidatePath))
                .orElse(null);
    }
    public ResourceIdentity.RootScope scopeFor(String rootScopeId) {
        UUID id = parseWorkspaceId(rootScopeId);
        if (id == null) {
            return null;
        }
        return workspaces.findById(id)
                .map(workspace -> new ResourceIdentity.RootScope(
                        ResourceIdentity.ScopeKind.WORKSPACE, workspace.getHostPath()))
                .orElse(null);
    }
    public UUID parseWorkspaceId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }
}
