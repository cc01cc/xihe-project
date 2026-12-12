package com.cc01cc.p.xihe.cp.checkpoint.service;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.workspace.service.LegacySliceBoundary;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Checkpoint listing, view projection and descendant analysis. */
final class RunCheckpointViewService {
    private static final Logger logger = LoggerFactory.getLogger(RunCheckpointService.class);
    private final RunCheckpointService owner;
    private final RunCheckpointRepository checkpoints;
    private final ChatRunRepository chatRuns;
    private final SessionRepository sessions;
    private final WorkspaceRootRepository workspaceRoots;
    private final ObjectMapper objectMapper;

    RunCheckpointViewService(RunCheckpointService owner, RunCheckpointRepository checkpoints,
                             ChatRunRepository chatRuns, SessionRepository sessions,
                             WorkspaceRootRepository workspaceRoots, ObjectMapper objectMapper) {
        this.owner = owner;
        this.checkpoints = checkpoints;
        this.chatRuns = chatRuns;
        this.sessions = sessions;
        this.workspaceRoots = workspaceRoots;
        this.objectMapper = objectMapper;
    }
    public List<RunCheckpointService.View> list(String workspaceId) {
        List<RunCheckpoint> rows = checkpoints.findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(
                        workspaceId, RunCheckpoint.STATE_EXPIRED)
                .stream()
                .sorted(Comparator.comparing(RunCheckpoint::getCapturedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        Map<String, String> principals = actorPrincipalsByRunId(rows);
        return rows.stream().map(row -> toView(row, principals)).toList();
    }
    Map<String, String> actorPrincipalsByRunId(List<RunCheckpoint> rows) {
        List<UUID> runIds = rows.stream()
                .map(RunCheckpoint::getSourceRunId)
                .filter(Objects::nonNull)
                .filter(RunCheckpointViewService::isUuid)
                .distinct()
                .map(UUID::fromString)
                .toList();
        if (runIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> principals = new LinkedHashMap<>();
        for (ChatRun run : chatRuns.findAllById(runIds)) {
            principals.put(run.getId().toString(),
                    run.getAgentPrincipalId() == null ? null : run.getAgentPrincipalId().toString());
        }
        return principals;
    }
    static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
    RunCheckpointService.View toView(RunCheckpoint row, Map<String, String> principals) {
        List<RuntimeCheckpointClient.ChangedFile> changed = parseChangedFiles(row.getChangedFiles());
        List<RuntimeCheckpointClient.ChangedFile> capped = changed.size() > RunCheckpointService.MAX_VIEW_FILES
                ? List.copyOf(changed.subList(0, RunCheckpointService.MAX_VIEW_FILES))
                : changed;
        return new RunCheckpointService.View(row.getId(), row.getSliceRef(), row.getCapturedAt(), row.getSourceRunId(),
                row.getSourceSessionId(), principals.get(row.getSourceRunId()), row.getPredecessorRef(),
                row.getState(), row.getUnrollableReason(), changed.size(), capped,
                changed.size() > RunCheckpointService.MAX_VIEW_FILES, owner.parseStringList(row.getOpaqueNestedRepos()), owner.revertSupport.revertView(row));
    }
    List<LegacySliceBoundary.LegacyRoot> legacySliceConflicts(RunCheckpoint row) {
        String workspaceId = row.getWorkspaceId();
        if (RunCheckpointService.isBlank(workspaceId)) {
            return List.of();
        }
        String sliceRootId = RunCheckpointService.isBlank(row.getRootId()) ? workspaceId : row.getRootId();
        Workspace workspace = owner.workspaceRepository
                .findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                .orElse(null);
        String primaryPath = workspace == null ? null : workspace.getHostPath();
        java.util.List<LegacySliceBoundary.RootRef> roots = new java.util.ArrayList<>();
        roots.addAll(workspaceRoots
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId))
                .stream()
                .filter(root -> root.getId() != null)
                .map(root -> new LegacySliceBoundary.RootRef(
                        root.getId() == null ? null : root.getId().toString(),
                        absoluteRootPath(primaryPath, root.getHostPath()),
                        root.getCreatedAt()))
                .toList());
        return LegacySliceBoundary.legacyChildRoots(roots, sliceRootId, row.getCapturedAt());
    }
    static String absoluteRootPath(String primaryPath, String rootPath) {
        if (rootPath == null || rootPath.isBlank()) {
            return null;
        }
        java.nio.file.Path candidate = java.nio.file.Path.of(rootPath);
        if (candidate.isAbsolute()) {
            return candidate.normalize().toString();
        }
        if (primaryPath == null || primaryPath.isBlank()) {
            return null;
        }
        return java.nio.file.Path.of(primaryPath).resolve(candidate).normalize().toString();
    }
    List<RunCheckpointService.DescendantImpact> computeDescendantsAffected(RunCheckpoint targetRow) {
        try {
            if (targetRow.getCapturedAt() == null) {
                return List.of();
            }
            Set<String> descendantIds = descendantSessionIds(targetRow.getSourceSessionId());
            if (descendantIds.isEmpty()) {
                return List.of();
            }
            Set<String> rollbackPaths = new LinkedHashSet<>();
            Map<String, Set<String>> descendantPaths = new LinkedHashMap<>();
            for (RunCheckpoint row : checkpoints.findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(
                    targetRow.getWorkspaceId(), RunCheckpoint.STATE_EXPIRED)) {
                if (!RunCheckpointService.isCapturedState(row.getState()) || row.getCapturedAt() == null
                        || !row.getCapturedAt().isAfter(targetRow.getCapturedAt())) {
                    continue;
                }
                List<String> paths = parseChangedFiles(row.getChangedFiles()).stream()
                        .map(RuntimeCheckpointClient.ChangedFile::path)
                        .filter(Objects::nonNull)
                        .toList();
                rollbackPaths.addAll(paths);
                if (row.getSourceSessionId() != null && descendantIds.contains(row.getSourceSessionId())) {
                    descendantPaths.computeIfAbsent(row.getSourceSessionId(), ignored -> new LinkedHashSet<>())
                            .addAll(paths);
                }
            }
            List<RunCheckpointService.DescendantImpact> impacted = new ArrayList<>();
            for (Map.Entry<String, Set<String>> entry : descendantPaths.entrySet()) {
                List<String> overlapping = entry.getValue().stream()
                        .filter(rollbackPaths::contains)
                        .sorted()
                        .toList();
                if (!overlapping.isEmpty()) {
                    impacted.add(new RunCheckpointService.DescendantImpact(entry.getKey(), overlapping));
                }
            }
            if (!impacted.isEmpty()) {
                logger.info("[LIFECYCLE] service=cp event=run_checkpoint_descendants_affected "
                                + "workspaceId={} sliceRef={} descendants={} impacts={}",
                        targetRow.getWorkspaceId(), targetRow.getSliceRef(), impacted.size(), impacted);
            }
            return impacted;
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_descendants_probe_failed "
                            + "workspaceId={} failureType={}",
                    targetRow.getWorkspaceId(), e.getClass().getName());
            return List.of();
        }
    }
    Set<String> descendantSessionIds(String rootSessionId) {
        Set<String> descendantIds = new HashSet<>();
        if (RunCheckpointService.isBlank(rootSessionId)) {
            return descendantIds;
        }
        Set<String> visited = new HashSet<>();
        Deque<String> frontier = new ArrayDeque<>();
        visited.add(rootSessionId);
        frontier.add(rootSessionId);
        while (!frontier.isEmpty()) {
            String current = frontier.poll();
            List<Session> children;
            try {
                children = sessions.findBySpawnedFromSessionIdAndKind(
                        UUID.fromString(current), Session.KIND_SPAWN);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (Session child : children) {
                String childId = child.getId().toString();
                if (visited.add(childId)) {
                    descendantIds.add(childId);
                    frontier.add(childId);
                }
            }
        }
        return descendantIds;
    }
    static Map<String, Object> problemDetails(Map<String, Object> problem, String... keys) {
        if (problem == null || problem.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        for (String key : keys) {
            Object value = problem.get(key);
            if (value != null) {
                details.put(key, value);
            }
        }
        return details;
    }
    List<RuntimeCheckpointClient.ChangedFile> parseChangedFiles(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(json,
                    new TypeReference<List<Map<String, Object>>>() {});
            List<RuntimeCheckpointClient.ChangedFile> files = new ArrayList<>();
            for (Map<String, Object> entry : raw) {
                files.add(new RuntimeCheckpointClient.ChangedFile(
                        RunCheckpointService.asString(entry.get("status")), RunCheckpointService.asString(entry.get("path"))));
            }
            return List.copyOf(files);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=run_checkpoint_changed_files_unparsable");
            return List.of();
        }
    }
}
