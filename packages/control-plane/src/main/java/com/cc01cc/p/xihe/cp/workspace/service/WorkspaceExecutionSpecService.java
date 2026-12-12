package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceExecutionSpec;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceExecutionSpecRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.util.SandboxSpecHashUtil;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;

@Service
public class WorkspaceExecutionSpecService {
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceExecutionSpecRepository specRepository;
    private final WorkspacePermissionRootsService permissionRoots;
    @org.springframework.beans.factory.annotation.Autowired
    private tools.jackson.databind.ObjectMapper objectMapper;
    public WorkspaceExecutionSpecService(WorkspaceRepository workspaceRepository,
                                         WorkspaceExecutionSpecRepository specRepository,
                                         WorkspacePermissionRootsService permissionRoots) {
        this.workspaceRepository = workspaceRepository;
        this.specRepository = specRepository;
        this.permissionRoots = permissionRoots;
    }
    @Transactional
    public WorkspaceExecutionSpec createExecutionSpec(
            String workspaceId, String sandboxSpecJson, String actor, String reason) {
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "actor is required");
        }
        if (reason == null || reason.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "reason is required");
        }
        if (sandboxSpecJson == null || sandboxSpecJson.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sandboxSpec is required");
        }
        Workspace workspace = workspaceRepository.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));
        int generation = workspace.getGeneration() == null ? 1 : workspace.getGeneration() + 1;
        String hash = SandboxSpecHashUtil.hash(sandboxSpecJson);
        WorkspaceExecutionSpec spec = new WorkspaceExecutionSpec();
        spec.setWorkspaceId(workspaceId);
        spec.setGeneration(generation);
        spec.setSandboxSpecHash(hash);
        spec.setSandboxSpec(sandboxSpecJson);
        spec.setStorageBackend(nonBlankOrDefault(workspace.getStorageBackend(), "host_directory"));
        spec.setStorageRef(nonBlankOrDefault(workspace.getStorageRef(), workspaceId));
        spec.setRoots(resolveRootsJson(workspace, workspaceId));
        spec.setActor(actor);
        spec.setReason(reason);
        specRepository.save(spec);
        workspace.setGeneration(generation);
        workspace.setSandboxSpecHash(hash);
        workspace.setSandboxSpec(sandboxSpecJson);
        workspaceRepository.saveAndFlush(workspace);
        return spec;
    }
    @Transactional(readOnly = true)
    public WorkspaceExecutionSpec findCurrentExecutionSpec(String workspaceId) {
        workspaceRepository.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));
        return specRepository.findTopByWorkspaceIdOrderByGenerationDesc(workspaceId)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND,
                        "WORKSPACE_EXECUTION_SPEC_NOT_FOUND",
                        "Workspace execution spec not found"));
    }
    @Transactional(readOnly = true)
    public Map<String, Object> currentSummary(String workspaceId) {
        WorkspaceExecutionSpec spec = findCurrentExecutionSpec(workspaceId);
        return Map.of(
                "generation", spec.getGeneration(),
                "sandboxSpecHash", spec.getSandboxSpecHash(),
                "storageBackend", spec.getStorageBackend(),
                "storageRef", spec.getStorageRef());
    }
    private String nonBlankOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
    private String resolveRootsJson(Workspace workspace, String workspaceId) {
        return permissionRoots.executionSpecRootsJson(workspaceId);
    }
    static String absoluteRootPath(String primaryPath, String rootPath) {
        String resolved = WorkspaceService.absoluteRootPath(primaryPath, rootPath);
        if (resolved == null) {
            return null;
        }
        return PathKey.runtimeHostPath(PathKey.lexical(resolved));
    }
}
