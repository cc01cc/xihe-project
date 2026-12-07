package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.service.workspace.WorkspaceEnvDeclaration;
import com.cc01cc.p.xihe.cp.service.workspace.WorkspaceEnvPolicy;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * WorkspaceLifecycleSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class WorkspaceLifecycleSupport {
    private final WorkspaceService s;

    WorkspaceLifecycleSupport(WorkspaceService s) {
        this.s = s;
    }

    public Workspace updateWorkspace(String workspaceId, String ownerId, String name, String description,
            WorkspaceEnvDeclaration runtimeEnv) {
        Workspace workspace = s.workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        s.access.ensureOwner(workspace, ownerId);
        if (name != null) {
            requireNonBlank(name, "name");
            workspace.setName(name.trim());
        }
        if (description != null) {
            workspace.setDescription(description);
        }
        workspace = s.workspaceRepository.save(workspace);
        if (runtimeEnv != null) {
            WorkspaceEnvDeclaration normalized = s.envPolicy.normalizeDeclaration(runtimeEnv);
            String nextSpec = normalized.mergeIntoSandboxSpec(workspace.getSandboxSpec());
            s.executionSpecService.createExecutionSpec(workspaceId, nextSpec, ownerId,
                    "runtime-env-update");
            recordRuntimeEnvChanged(ownerId, workspaceId, normalized);
        }
        return workspace;
    }

    private void recordRuntimeEnvChanged(String actorId, String workspaceId,
            WorkspaceEnvDeclaration declaration) {
        String summary = declaration.vars().entrySet().stream()
                .map(entry -> entry.getKey() + ":workspace:"
                        + WorkspaceEnvPolicy.fingerprint(entry.getValue()) + ":"
                        + entry.getValue().length())
                .collect(java.util.stream.Collectors.joining(","));
        s.auditLogger.recordDurableChange(actorId, workspaceId, "workspace_runtime_env_changed",
                "workspace", workspaceId, "vars=" + summary);
    }

    public Workspace changeExecutionMode(String workspaceId, String actorId, boolean admin,
            String executionMode) {
        Workspace workspace = s.workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        if (!admin && (actorId == null || !s.memberships.isOwner(workspace.getId(),
                UUID.fromString(actorId)))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
        String normalizedMode = s.creation.normalizeExecutionMode(executionMode, workspace.getStorageMode());
        if (normalizedMode.equals(workspace.getExecutionMode())) {
            return workspace;
        }
        if (s.jobStateService.hasRunningForWorkspace(workspaceId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "WORKSPACE_BUSY",
                    "Stop active jobs before changing execution mode");
        }
        if ("direct_attach".equals(workspace.getStorageMode())) {
            s.probe.probeDirectAttach("direct_attach", workspace.getHostPath(), normalizedMode);
        }
        String previousMode = workspace.getExecutionMode();
        workspace.setExecutionMode(normalizedMode);
        String sandboxSpec = workspace.getSandboxSpec();
        if (sandboxSpec == null || sandboxSpec.isBlank()) {
            sandboxSpec = "{\"image\":\"" + WorkspaceService.DEFAULT_IMAGE + "\",\"profile\":\"coding\"}";
        }
        s.workspaceRepository.save(workspace);
        s.executionSpecService.createExecutionSpec(workspaceId, sandboxSpec,
                actorId == null ? "admin" : actorId, "execution-mode-change");
        s.auditLogger.recordDurableChange(actorId, workspaceId, "workspace_execution_mode_changed",
                "workspace", workspaceId,
                "actorType=" + (admin ? "admin" : "user") + " from=" + previousMode + " to=" + normalizedMode);
        return workspace;
    }

    public Workspace deleteWorkspace(String workspaceId, String actorId) {
        Workspace workspace = s.workspaceRepository.findByIdForUpdate(UUID.fromString(workspaceId))
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
        authorizeWorkspaceDelete(workspace, actorId);
        workspace.setDeletedAt(Instant.now());
        s.workspaceRepository.save(workspace);
        recordWorkspaceDeleted(workspace, actorId);

        // Runtime owns the ephemeral Sandbox. WorkspaceStorage remains untouched.
        // STO-1: the Runtime notification must not run inside the delete
        // transaction (it would hold the workspace row lock across a remote call),
        // and a Runtime outage must not roll back an already-written logical
        // delete. Register it for after-commit and treat it as best-effort: the DB
        // delete is authoritative, and the Runtime reconciles orphan containers at
        // startup (cleanup_orphans).
        String storageRef = workspace.getStorageRef();
        Runnable cleanup = () -> {
            // PLAN-0344 T1.3：Runtime 在 destroying 窗口内枚举存活 job；
            // 枚举失败（null）→ CP 把该 workspace 全部 running 档案落 orphaned
            // （fail-closed），不留悬空 running。
            Set<String> aliveJobIds = notifyRuntimeDeleteBestEffort(workspaceId, storageRef);
            try {
                s.jobStateService.markOrphanedForWorkspace(workspaceId, aliveJobIds);
            } catch (RuntimeException e) {
                WorkspaceService.logger.error(
                        "JOB_ORPHAN_MARK_FAILED workspaceId={} reason={} (running archives stay for reconciliation)",
                        workspaceId, e.getMessage(), e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        cleanup.run();
                    } finally {
                        s.workspaceEventManager.completeWorkspace(workspaceId, "workspace_deleted");
                    }
                }
            });
        } else {
            try {
                cleanup.run();
            } finally {
                s.workspaceEventManager.completeWorkspace(workspaceId, "workspace_deleted");
            }
        }

        WorkspaceService.logger.info("Workspace logically deleted: id={} name={}", workspaceId, workspace.getName());
        return workspace;
    }

    void authorizeWorkspaceDelete(Workspace workspace, String actorId) {
        UUID actor = s.access.parseSubjectOrNull(actorId);
        if (actor != null
                && (s.memberships.isOwner(workspace.getId(), actor)
                        || s.authzContext.canWorkspaceAdmin(actor, workspace.getId()))) {
            return;
        }
        throw new CpApiException(
                org.springframework.http.HttpStatus.FORBIDDEN,
                "WORKSPACE_FORBIDDEN",
                "Workspace delete requires ownership or workspace administration");
    }

    void recordWorkspaceDeleted(Workspace workspace, String actorId) {
        String owner = s.memberships.ownerOf(workspace.getId()).map(UUID::toString).orElse(null);
        boolean crossOwner = owner != null && !owner.equals(actorId);
        s.auditLogger.recordDurableChange(actorId, workspace.getId().toString(), "workspace_deleted",
                "workspace", workspace.getId().toString(),
                "actor=" + (actorId == null ? "unknown" : actorId)
                        + " owner=" + (owner == null ? "none" : owner)
                        + " crossOwner=" + crossOwner);
    }

    Set<String> notifyRuntimeDeleteBestEffort(String workspaceId, String storageRef) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(s.serviceToken);
            Map<String, String> body = new LinkedHashMap<>();
            body.put("workspaceId", workspaceId);
            if (storageRef != null && !storageRef.isBlank()) {
                body.put("storageRef", storageRef);
            }
            ResponseEntity<String> response = s.restClient.post()
                    .uri(s.runtimeUrl + "/internal/v1/runtime/workspaces/delete")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                WorkspaceService.logger.error(
                        "RUNTIME_CLEANUP_FAILED workspaceId={} status={} (deferred to Runtime orphan reconciliation)",
                        workspaceId, response.getStatusCode());
                markTerminalProjectionUnknown(workspaceId, "RUNTIME_DELETE_REJECTED");
                return null;
            }
            markTerminalProjectionOrphaned(workspaceId);
            var root = s.objectMapper.readTree(response.getBody());
            if (root.path("jobsEnumerationFailed").asBoolean(false)) {
                return null;
            }
            Set<String> aliveJobIds = new LinkedHashSet<>();
            for (var node : root.path("jobIds")) {
                if (node.isTextual()) {
                    aliveJobIds.add(node.asText());
                }
            }
            return aliveJobIds;
        } catch (Exception e) {
            WorkspaceService.logger.error(
                    "RUNTIME_CLEANUP_FAILED workspaceId={} storageRef={} reason={} (deferred to Runtime orphan reconciliation)",
                    workspaceId, storageRef, e.getMessage(), e);
            markTerminalProjectionUnknown(workspaceId, "RUNTIME_DELETE_UNREACHABLE");
            return null;
        }
    }

    private void markTerminalProjectionOrphaned(String workspaceId) {
        if (s.terminalSandboxes == null) {
            return;
        }
        var registry = s.terminalSandboxes.getIfAvailable();
        if (registry == null) {
            return;
        }
        try {
            registry.orphanWorkspace(UUID.fromString(workspaceId), "WORKSPACE_DELETED");
        } catch (RuntimeException e) {
            WorkspaceService.logger.error(
                    "TERMINAL_PROJECTION_ORPHAN_FAILED workspaceId={} failureType={}",
                    workspaceId, e.getClass().getName(), e);
        }
    }

    private void markTerminalProjectionUnknown(String workspaceId, String reason) {
        if (s.terminalSandboxes == null) {
            return;
        }
        var registry = s.terminalSandboxes.getIfAvailable();
        if (registry == null) {
            return;
        }
        try {
            registry.unknownWorkspace(UUID.fromString(workspaceId), reason);
        } catch (RuntimeException e) {
            WorkspaceService.logger.error(
                    "TERMINAL_PROJECTION_UNKNOWN_FAILED workspaceId={} failureType={}",
                    workspaceId, e.getClass().getName(), e);
        }
    }

    boolean hasNonTerminalRuns(String workspaceId) {
        // T7.2 实测修正：ambiguous/partial 也是终态（capture 已落切片），否则一次异常终态会让
        // “声明根”永久 409 ROOT_IN_USE。与 RunCheckpointService 的非终态白名单保持一致。
        String sql = "SELECT COUNT(*) FROM chat_runs WHERE workspace_id = :workspaceId "
                + "AND status IN ('accepted','queued','running','streaming','awaiting_approval','dispatching','cancelling')";
        Object result = s.entityManager.createNativeQuery(sql)
                .setParameter("workspaceId", UUID.fromString(workspaceId))
                .getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    boolean hasNonTerminalRunForRoot(String workspaceId, String rootId) {
        String sql = "SELECT COUNT(*) FROM run_checkpoints rc "
                + "JOIN chat_runs cr ON cr.id = rc.source_run_id "
                + "WHERE rc.workspace_id = '" + workspaceId + "' AND rc.root_id = '" + rootId + "' "
                + "AND cr.status NOT IN ('succeeded','failed','cancelled')";
        Object result = s.entityManager.createNativeQuery(sql).getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    /** task-2088: a Session explicitly overriding its working root blocks root deletion. */
    boolean hasUnarchivedSessionUsingWorkingRoot(String workspaceId, UUID rootId) {
        String sql = "SELECT COUNT(*) FROM sessions "
                + "WHERE workspace_id = CAST(:workspaceId AS uuid) "
                + "AND working_root_id = CAST(:rootId AS uuid) "
                + "AND archived = false";
        Object result = s.entityManager.createNativeQuery(sql)
                .setParameter("workspaceId", workspaceId)
                .setParameter("rootId", rootId)
                .getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    /** task-2088: a non-terminal Run that froze this root blocks root deletion. */
    boolean hasNonTerminalRunUsingWorkingRoot(String workspaceId, UUID rootId) {
        String sql = "SELECT COUNT(*) FROM chat_runs "
                + "WHERE workspace_id = CAST(:workspaceId AS uuid) "
                + "AND working_root_id = CAST(:rootId AS uuid) "
                + "AND status IN ('accepted','queued','running','streaming','awaiting_approval',"
                + "'awaiting_child','dispatching','cancelling')";
        Object result = s.entityManager.createNativeQuery(sql)
                .setParameter("workspaceId", workspaceId)
                .setParameter("rootId", rootId)
                .getSingleResult();
        return result instanceof Number n && n.longValue() > 0;
    }

    void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    field + " is required");
        }
    }
}
