package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * WorkspaceRootSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class WorkspaceRootSupport {
    private final WorkspaceService s;

    WorkspaceRootSupport(WorkspaceService s) {
        this.s = s;
    }

    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias) {
        return addRoot(workspaceId, actorId, path, alias, null);
    }

    public WorkspaceRoot addRoot(String workspaceId, String actorId, String path, String alias,
                                 String access) {
        Workspace workspace = s.access.requireActiveWorkspace(workspaceId);
        s.access.requireOwnerOrAdmin(workspace, actorId);
        // PLAN-0641 M2 T3.2 (conservative ruling): declaring a root changes the root set
        // of every later capture, so an in-flight run's rollback target would be
        // incomplete at declaration time. The B1 two-step confirm lets the user wait.
        if (s.lifecycle.hasNonTerminalRuns(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_IN_USE",
                    "The workspace has a run in progress; declare roots after it finishes");
        }

        List<WorkspaceRoot> existing = s.workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        // task-958 (R50/R54/R55): declaring a second root is allowed only where the
        // runtime file layer can address it; "selectable" must mean "manageable".
        WorkspaceBackendPolicy.requireRootCountSupported(
                workspace.getExecutionMode(), existing.size() + 1);
        int nextPosition = existing.stream().mapToInt(WorkspaceRoot::getPosition).max().orElse(-1) + 1;

        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("path", path);
        if (alias != null) {
            entry.put("alias", alias);
        }
        List<WorkspaceRoot> validated = s.creation.normalizeRoots(List.of(entry), workspace.getStorageMode());

        WorkspaceRoot root = validated.get(0);

        // PLAN-0639 M1: pre-check against active roots to map DB unique-key violations to 409.
        String canonical = root.getHostPath();
        boolean duplicatePath = existing.stream()
                .anyMatch(r -> r.getHostPath() != null
                        && PathKey.sameLexical(r.getHostPath(), canonical));
        if (duplicatePath) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_PATH_CONFLICT",
                    "An active root already exists at path: " + canonical);
        }

        // PLAN-0639 D39-3 (task-17): POST /roots must honour the same "no partial overlap"
        // rule as creation. normalizeRoots only sees this one entry, so compare it against the
        // active set here (fully-nested still allowed, partial overlap → 400 INVALID_ROOT_OVERLAP).
        for (WorkspaceRoot existingRoot : existing) {
            s.creation.requireNoPartialOverlap(root.getHostPath(), existingRoot.getHostPath());
        }

        root.setId(UUID.randomUUID());
        root.setWorkspaceId(UUID.fromString(workspaceId));
        root.setPosition(nextPosition);
        root.setCreatedBy("user:" + actorId);
        root.setAccess(normalizeAccess(access));
        s.workspaceRootRepository.save(root);

        // Bump execution spec so Runtime picks up the new root.
        s.executionSpecService.createExecutionSpec(workspaceId, "{}", actorId, "root_added");
        // PLAN-0641 T2.4: the new root must re-project into the discovery face immediately.
        s.nestedReposCache.evict(workspaceId);
        // PLAN-0641 M2 T3.3: declaration is a durable change (actor, rootId, relative path).
        s.auditLogger.recordDurableChange(actorId, workspaceId, "workspace_root_declared",
                "workspace_root", root.getId().toString(),
                "position=" + root.getPosition()
                        + " path=" + auditRootPath(workspace, root));
        // PLAN-0641 T7.5 (BL-260)：声明后推全量 roots（覆盖语义，天然幂等）。
        List<WorkspaceRoot> allRoots = new java.util.ArrayList<>(existing);
        allRoots.add(root);
        Workspace currentWorkspace = workspace;
        scheduleAfterCommit(() -> pushWorkspaceRegistration(currentWorkspace, allRoots));
        return root;
    }

    public void deleteRoot(String workspaceId, String rootId, String actorId) {
        Workspace workspace = s.access.requireActiveWorkspace(workspaceId);
        s.access.requireOwnerOrAdmin(workspace, actorId);

        if (rootId.equals(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "PRIMARY_ROOT_IMMUTABLE",
                    "The primary root cannot be deleted: it equals the workspace itself");
        }

        WorkspaceRoot root = s.workspaceRootRepository.findByIdAndDeletedAtIsNull(UUID.fromString(rootId))
                .filter(r -> r.getWorkspaceId().equals(UUID.fromString(workspaceId)))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "ROOT_NOT_FOUND",
                        "Root not found or already deleted"));

        // Guard: refuse if any non-terminal run has slices attributed to this root.
        if (s.lifecycle.hasNonTerminalRunForRoot(workspaceId, rootId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ROOT_IN_USE",
                    "Root has slices from non-terminal runs; wait or cancel those runs first");
        }

        root.setDeletedAt(Instant.now());
        s.workspaceRootRepository.save(root);
        s.executionSpecService.createExecutionSpec(workspaceId, "{}", actorId, "root_deleted");
        // PLAN-0641 T2.4: undeleted roots must re-enter the discovery face.
        s.nestedReposCache.evict(workspaceId);
        // PLAN-0641 M2 T3.3: undeclaration is a durable change (actor, rootId, relative path).
        s.auditLogger.recordDurableChange(actorId, workspaceId, "workspace_root_deleted",
                "workspace_root", rootId,
                "position=" + root.getPosition() + " path=" + auditRootPath(workspace, root));
        // PLAN-0641 T7.5 (BL-260)：删除后重推剩余 roots，避免 Runtime 保留已删根。
        List<WorkspaceRoot> remainingRoots = s.workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        Workspace currentWorkspace = workspace;
        scheduleAfterCommit(() -> pushWorkspaceRegistration(currentWorkspace, remainingRoots));
    }

    public WorkspaceRoot patchRoot(String workspaceId, String rootId, String actorId,
                                   String alias, Integer position) {
        return patchRoot(workspaceId, rootId, actorId, alias, position, null);
    }

    public WorkspaceRoot patchRoot(String workspaceId, String rootId, String actorId,
                                   String alias, Integer position, String access) {
        Workspace workspace = s.access.requireActiveWorkspace(workspaceId);
        s.access.requireOwnerOrAdmin(workspace, actorId);

        WorkspaceRoot root = s.workspaceRootRepository.findByIdAndDeletedAtIsNull(UUID.fromString(rootId))
                .filter(r -> r.getWorkspaceId().equals(UUID.fromString(workspaceId)))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "ROOT_NOT_FOUND",
                        "Root not found or already deleted"));

        if (alias != null) {
            root.setAlias(alias.isBlank() ? null
                    : (alias.trim().length() > 128 ? alias.trim().substring(0, 128) : alias.trim()));
        }
        if (access != null) {
            root.setAccess(normalizeAccess(access));
        }

        if (position != null && !position.equals(root.getPosition())) {
            List<WorkspaceRoot> siblings = s.workspaceRootRepository
                    .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
            int oldPos = root.getPosition();
            int newPos = Math.max(0, Math.min(position, siblings.size() - 1));
            for (WorkspaceRoot sibling : siblings) {
                if (sibling.getId().equals(root.getId())) {
                    continue;
                }
                int sp = sibling.getPosition();
                if (oldPos < newPos && sp > oldPos && sp <= newPos) {
                    sibling.setPosition(sp - 1);
                    s.workspaceRootRepository.save(sibling);
                } else if (oldPos > newPos && sp >= newPos && sp < oldPos) {
                    sibling.setPosition(sp + 1);
                    s.workspaceRootRepository.save(sibling);
                }
            }
            root.setPosition(newPos);
        }

        s.workspaceRootRepository.save(root);
        // PLAN-0641 T2.4: alias/position changes must not keep stale discovery answers.
        s.nestedReposCache.evict(workspaceId);
        return root;
    }

    private static String normalizeAccess(String access) {
        if (access == null || access.isBlank()) {
            return WorkspaceRoot.ACCESS_WRITE;
        }
        String normalized = access.trim().toLowerCase(java.util.Locale.ROOT);
        if (!WorkspaceRoot.ACCESS_READ.equals(normalized)
                && !WorkspaceRoot.ACCESS_WRITE.equals(normalized)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "access must be read or write");
        }
        return normalized;
    }

    public List<WorkspaceRoot> listRoots(String workspaceId) {
        return s.workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
    }

    boolean pushWorkspaceRegistration(Workspace workspace, List<WorkspaceRoot> roots) {
        if (workspace == null || s.runtimeWorkspaceClient == null
                || !"direct_attach".equals(workspace.getStorageMode())) {
            return false;
        }
        String primaryPath = workspace.getHostPath();
        if (primaryPath == null || primaryPath.isBlank()) {
            return false;
        }
        // task-1164: primaryPath is the STORED lexical form, so a drive-root workspace holds "c:".
        // The Runtime registration route rejects that with 400 (`Path::is_absolute()` is false for
        // a bare drive letter), which used to surface as 502. Wrap on the way out only.
        String outboundPrimary = PathKey.runtimeHostPath(primaryPath);
        List<Map<String, String>> payload = new java.util.ArrayList<>();
        payload.add(Map.of("rootId", workspace.getId().toString(), "hostPath", outboundPrimary,
                "access", workspace.getAccess() == null
                        ? Workspace.ACCESS_WRITE : workspace.getAccess()));
        if (roots != null) {
            for (WorkspaceRoot root : roots) {
                if (root == null || root.getId() == null || root.getHostPath() == null
                        || root.getHostPath().isBlank()) {
                    continue;
                }
                if (root.getId().equals(workspace.getId())) {
                    continue; // 主根已按 workspace 身份放在首位
                }
                // 声明根行可能保存 workspace 相对路径（legacy hostPath 形态）；Runtime 注册
                // 契约要求绝对宿主路径，这里统一解析到绝对路径再下发（T7.2 实测 400 修复）。
                payload.add(Map.of("rootId", root.getId().toString(),
                        "hostPath", WorkspaceService.absoluteRootPath(primaryPath, root.getHostPath()),
                        "access", root.getAccess() == null
                                ? WorkspaceRoot.ACCESS_WRITE : root.getAccess()));
            }
        }
        String executionMode = workspace.getExecutionMode() == null || workspace.getExecutionMode().isBlank()
                ? "windows-host" : workspace.getExecutionMode();
        return s.runtimeWorkspaceClient.registerWorkspace(
                workspace.getId().toString(), outboundPrimary, executionMode, payload);
    }

    public boolean registerWorkspaceWithRuntimeBestEffort(String workspaceId) {
        Workspace workspace = s.access.requireActiveWorkspace(workspaceId);
        if (!"direct_attach".equals(workspace.getStorageMode())
                || workspace.getHostPath() == null || workspace.getHostPath().isBlank()) {
            return false;
        }
        List<WorkspaceRoot> roots = s.workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId));
        return pushWorkspaceRegistration(workspace, roots);
    }

    void scheduleAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    static String auditRootPath(Workspace workspace, WorkspaceRoot root) {
        String base = workspace.getHostPath();
        String candidate = root.getHostPath();
        if (base == null || candidate == null) {
            return "<unknown>";
        }
        String normalizedBase = PathKey.lexical(base);
        String normalizedCandidate = PathKey.lexical(candidate);
        if (normalizedBase == null || normalizedBase.isEmpty() || normalizedCandidate == null) {
            return "<unknown>";
        }
        if (PathKey.sameLexical(candidate, base)) {
            return ".";
        }
        if (!PathKey.withinLexical(candidate, base)) {
            return "<outside-workspace>";
        }
        return normalizedCandidate.substring(normalizedBase.length() + 1);
    }
}
