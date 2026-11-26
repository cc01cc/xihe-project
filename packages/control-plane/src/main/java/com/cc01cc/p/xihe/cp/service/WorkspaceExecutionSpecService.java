package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;

import java.util.UUID;
import com.cc01cc.p.xihe.cp.entity.Workspace;

import com.cc01cc.p.xihe.cp.entity.WorkspaceExecutionSpec;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;

import com.cc01cc.p.xihe.cp.repository.WorkspaceExecutionSpecRepository;

import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;

import com.cc01cc.p.xihe.cp.util.SandboxSpecHashUtil;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
public class WorkspaceExecutionSpecService {

    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceExecutionSpecRepository specRepository;

    /** PLAN-0641 T7.5/T7.2: execution-spec roots are the Runtime's declared-root truth. */
    @org.springframework.beans.factory.annotation.Autowired
    private WorkspaceRootRepository workspaceRootRepository;

    @org.springframework.beans.factory.annotation.Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    public WorkspaceExecutionSpecService(WorkspaceRepository workspaceRepository,
                                         WorkspaceExecutionSpecRepository specRepository) {
        this.workspaceRepository = workspaceRepository;
        this.specRepository = specRepository;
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

        // We intentionally use a non-locking find here. The caller (AuthService /
        // WorkspaceService) already holds a pessimistic lock on either the user row
        // or the workspace row within the same transaction; re-locking with
        // findByIdForUpdate after a save() can produce a stale entity copy and
        // triggers StaleObjectStateException.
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
        // PLAN-0641 T7.5：把有序 roots（绝对 hostPath）写进 spec，Runtime hydrate 以它为
        // declared-root 真相；legacy hostPath 形态只有一个合成主根（rootId = workspaceId）。
        spec.setRoots(resolveRootsJson(workspace, workspaceId));
        spec.setActor(actor);
        spec.setReason(reason);
        specRepository.save(spec);

        workspace.setGeneration(generation);
        workspace.setSandboxSpecHash(hash);
        workspace.setSandboxSpec(sandboxSpecJson);
        // saveAndFlush forces the row to leave the session state with the new generation
        // before downstream readers observe the workspace; this also prevents
        // StaleObjectStateException when the workspace was loaded earlier in the
        // same transaction.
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

    /** Ordered roots [{rootId, hostPath}] with absolute host paths (primary first). */
    private String resolveRootsJson(Workspace workspace, String workspaceId) {
        java.util.List<Map<String, String>> pairs = new java.util.ArrayList<>();
        String primaryPath = workspace.getHostPath();
        if (primaryPath != null && !primaryPath.isBlank()) {
            pairs.add(Map.of("rootId", workspaceId, "hostPath", primaryPath));
        }
        List<WorkspaceRoot> roots = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        for (WorkspaceRoot root : roots) {
            if (root.getId() == null || root.getId().toString().equals(workspaceId)) {
                continue;
            }
            String path = absoluteRootPath(primaryPath, root.getHostPath());
            if (path != null) {
                pairs.add(Map.of("rootId", root.getId().toString(), "hostPath", path));
            }
        }
        try {
            return objectMapper.writeValueAsString(pairs);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "INVALID_EXECUTION_SPEC", "roots could not be serialized", e);
        }
    }

    /**
     * 相对声明根路径按主根 hostPath 解析为绝对路径（Runtime 要求绝对 hostPath）。
     *
     * <p>task-1167：这里原来有一份 {@code WorkspaceService.absoluteRootPath} 的<b>复制品</b>，
     * 两条同族缺陷（盘符根二级根出 {@code "d:"}、盘符根主根下相对根出 {@code "c:sub\\dir"}）
     * 各存在两份。复制品已经删除，改为委托到唯一实现 —— 否则本卡的修法会只覆盖注册路由，
     * spec 路由继续写错值（人肉记住"两处都要改"就是这类缺陷的复发机制）。</p>
     *
     * <p>委托之后仍套一次 {@code lexical}，因为本类的历史契约是返回 <b>存储形态</b>（小写、
     * 正斜杠、去尾分隔符，与 root[0] 同形，task-517）——那是非盘符根路径上的既有差异，
     * 本卡不动它。盘符根会因此退化回 {@code "d:"}，所以再补一次 {@code runtimeHostPath}。
     * 两条残留（{@code "d:"} 与 {@code "c:sub\\dir"}）在两种主根下都由这一条链修好。</p>
     */
    static String absoluteRootPath(String primaryPath, String rootPath) {
        String resolved = WorkspaceService.absoluteRootPath(primaryPath, rootPath);
        if (resolved == null) {
            return null;
        }
        return PathKey.runtimeHostPath(PathKey.lexical(resolved));
    }
}
