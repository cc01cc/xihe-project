package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceExecutionSpec;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceExecutionSpecService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/internal/v1/runtime")
public class RuntimeExecutionSpecController {

    private static final Logger logger = LoggerFactory.getLogger(RuntimeExecutionSpecController.class);

    private final WorkspaceExecutionSpecService executionSpecService;
    private final WorkspaceService workspaceService;
    private final ObjectMapper objectMapper;

    public RuntimeExecutionSpecController(WorkspaceExecutionSpecService executionSpecService,
                                          WorkspaceService workspaceService,
                                          ObjectMapper objectMapper) {
        this.executionSpecService = executionSpecService;
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/workspaces/{workspaceId}/execution-spec")
    public WorkspaceExecutionSpecResponse getCurrentSpec(@PathVariable String workspaceId) {
        WorkspaceExecutionSpec spec = executionSpecService.findCurrentExecutionSpec(workspaceId);
        try {
            Map<String, Object> sandboxSpec = objectMapper.readValue(
                    spec.getSandboxSpec(), new TypeReference<>() { });
            var workspace = workspaceService.requireActiveWorkspace(workspaceId);
            // Roots 是 Runtime declared-root 的唯一真相（绝对 hostPath）。
            // A spec row can carry NULL/empty roots (the column was added without a
            // backfill). An empty root list is not a legal declaration — Runtime would index
            // root[0] and panic — so synthesize the primary root here (rootId=workspaceId) and
            // never send roots:[].
            java.util.List<java.util.Map<String, Object>> roots = spec.getRoots() == null
                    ? java.util.List.of()
                    : objectMapper.readValue(spec.getRoots(), new TypeReference<>() { });
            if (roots.isEmpty() && workspace.getHostPath() != null && !workspace.getHostPath().isBlank()) {
                roots = java.util.List.of(java.util.Map.<String, Object>of(
                        "rootId", workspaceId,
                        "hostPath", PathKey.runtimeHostPath(workspace.getHostPath())));
            } else {
                // This route is the Runtime's declared-root truth, and the persisted
                // JSON is the lexical form (a drive-root workspace is stored as "c:"). Normalise on
                // the way OUT rather than in createExecutionSpec, so already-persisted spec rows and
                // the empty-roots fallback above are covered too. Non-root values are unchanged.
                java.util.List<java.util.Map<String, Object>> outbound = new java.util.ArrayList<>();
                for (java.util.Map<String, Object> root : roots) {
                    java.util.Map<String, Object> copy = new java.util.LinkedHashMap<>(root);
                    copy.computeIfPresent("hostPath",
                            (key, value) -> value instanceof String text
                                    ? PathKey.runtimeHostPath(text)
                                    : value);
                    outbound.add(copy);
                }
                roots = outbound;
            }
            return new WorkspaceExecutionSpecResponse(
                    spec.getWorkspaceId(),
                    spec.getGeneration(),
                    spec.getSandboxSpecHash(),
                    sandboxSpec,
                    spec.getStorageBackend(),
                    spec.getStorageRef(),
                    workspace.getStorageMode(),
                    // Same outbound boundary — Runtime falls back to this field as a
                    // root when roots is absent (hydrate.rs:88), so it must not leave as "c:".
                    PathKey.runtimeHostPath(workspace.getHostPath()),
                    workspace.getExecutionMode(),
                    roots);
        } catch (JacksonException e) {
            logger.error("Invalid persisted sandbox spec workspaceId={} generation={}",
                    spec.getWorkspaceId(), spec.getGeneration(), e);
            throw new CpApiException(
                    org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
                    "INVALID_EXECUTION_SPEC",
                    "Persisted sandboxSpec is not valid JSON",
                    e);
        }
    }

    public record WorkspaceExecutionSpecResponse(
            String workspaceId,
            Integer generation,
            String sandboxSpecHash,
            Map<String, Object> sandboxSpec,
            String storageBackend,
            String storageRef,
            String storageMode,
            String hostPath,
            String executionMode,
            java.util.List<java.util.Map<String, Object>> roots) {
    }
}
