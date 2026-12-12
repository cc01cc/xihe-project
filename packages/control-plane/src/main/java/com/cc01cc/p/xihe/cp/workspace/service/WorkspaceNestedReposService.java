package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.List;

@Service
public class WorkspaceNestedReposService {
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceNestedReposService.class);
    private static final String CODE_RUNTIME_UNAVAILABLE = "RUNTIME_UNAVAILABLE";
    private final WorkspaceService workspaces;
    private final RuntimeCheckpointClient runtime;
    private final WorkspaceNestedReposCache cache;
    public WorkspaceNestedReposService(WorkspaceService workspaces,
                                       RuntimeCheckpointClient runtime,
                                       WorkspaceNestedReposCache cache) {
        this.workspaces = workspaces;
        this.runtime = runtime;
        this.cache = cache;
    }
    public WorkspaceNestedReposView listNestedRepos(String workspaceId, String userId) {
        workspaces.requireAccessibleWorkspace(workspaceId, userId);
        return cache.getFresh(workspaceId)
                .map(entry -> new WorkspaceNestedReposView(workspaceId, entry.cachedAt(), entry.items()))
                .orElseGet(() -> {
                    List<RuntimeCheckpointClient.NestedRepoItem> items = runtime.nestedReposProbe(workspaceId)
                            .orElse(null);
                    if (items == null) {
                        items = reRegisterAndRetryOnce(workspaceId);
                    }
                    if (items == null) {
                        throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE,
                                CODE_RUNTIME_UNAVAILABLE,
                                "nested-repos probe is unavailable (Runtime unreachable)");
                    }
                    cache.put(workspaceId, items);
                    return new WorkspaceNestedReposView(workspaceId, Instant.now(), items);
                });
    }
    private List<RuntimeCheckpointClient.NestedRepoItem> reRegisterAndRetryOnce(String workspaceId) {
        boolean reRegistered;
        try {
            reRegistered = workspaces.registerWorkspaceWithRuntimeBestEffort(workspaceId);
        } catch (Exception e) {
            logger.warn("nestedRepos: lazy re-registration failed ws={} error={}",
                    workspaceId, e.getMessage());
            return null;
        }
        if (!reRegistered) {
            return null; // managed workspace / no hostPath / registration rejected
        }
        logger.info("nestedRepos: re-registered ws={} then retried (source=lazy)", workspaceId);
        return runtime.nestedReposProbe(workspaceId).orElse(null);
    }
    public void warmFromCapture(String workspaceId, String rootId, List<String> paths) {
        try {
            if (rootId == null || !rootId.equals(workspaceId) || paths == null || paths.isEmpty()) {
                return; // only primary-root captures carry workspace-relative paths
            }
            runtime.classifyNestedRepos(workspaceId, paths)
                    .ifPresent(items -> cache.put(workspaceId, items));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=nested_repos_warm_failed workspaceId={} error={}",
                    workspaceId, e.getMessage());
        }
    }
    public void evict(String workspaceId) {
        cache.evict(workspaceId);
    }
    public record WorkspaceNestedReposView(String workspaceId,
                                           Instant cachedAt,
                                           List<RuntimeCheckpointClient.NestedRepoItem> items) {}
}
