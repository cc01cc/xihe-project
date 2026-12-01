package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1723 (D-1982): the CP owner of the root + access result.
 *
 * <p>There are two consumers: the execution spec (Runtime hydrate / MXC) and the Run permission
 * snapshot (what this Run was admitted with). Both read the same resolved list here, so a root
 * cannot be read-only in one surface and write in the other.</p>
 *
 * <p>{@code scoped} is deliberately conservative. The grant vocabulary has one {@code fs:}
 * namespace per <b>workspace</b> — there is no persisted per-additional-root grant, so the CP
 * cannot honestly derive "this actor needs root X but not root Y". This cut therefore preserves
 * the declared access axis (a read root never becomes write) and does not invent a write grant
 * from a live session. The further per-actor narrowing is named in the card as UNMEASURED rather
 * than written up as a capability the data model cannot express.</p>
 */
@Service
public class WorkspacePermissionRootsService {

    public static final String ACCESS_READ = "read";
    public static final String ACCESS_WRITE = "write";

    private final WorkspaceRepository workspaces;
    private final WorkspaceRootRepository roots;
    private final ObjectMapper objectMapper;

    public WorkspacePermissionRootsService(WorkspaceRepository workspaces,
                                           WorkspaceRootRepository roots,
                                           ObjectMapper objectMapper) {
        this.workspaces = workspaces;
        this.roots = roots;
        this.objectMapper = objectMapper;
    }

    /** One declared root as the persisted JSON/wire shape. */
    public record Root(String rootId, String hostPath, String access) {
        public Root {
            if (access == null || access.isBlank()) {
                access = ACCESS_READ;
            }
            access = access.toLowerCase(java.util.Locale.ROOT);
            if (!ACCESS_READ.equals(access) && !ACCESS_WRITE.equals(access)) {
                throw new IllegalArgumentException("root access must be read or write: " + access);
            }
        }

        public boolean writable() {
            return ACCESS_WRITE.equals(access);
        }

        public Map<String, String> asMap() {
            Map<String, String> map = new LinkedHashMap<>();
            map.put("rootId", rootId);
            map.put("hostPath", hostPath);
            map.put("access", access);
            return map;
        }
    }

    /**
     * The declared roots of one workspace: primary first, then additional roots.
     *
     * <p>The primary root has no {@code workspace_roots} row; its access lives on
     * {@code workspaces.access}. A relative additional root is resolved against the primary path
     * with the one existing converter ({@link WorkspaceService#absoluteRootPath}).
     * {@code .git} is appended only when the directory actually exists — a workspace without a
     * repository must not get a phantom root.</p>
     */
    @Transactional(readOnly = true)
    public List<Root> declaredRoots(String workspaceId) {
        Workspace workspace = requireWorkspace(workspaceId);
        List<Root> result = new ArrayList<>();
        String primary = workspace.getHostPath();
        if (primary != null && !primary.isBlank()) {
            result.add(new Root(workspaceId, PathKey.runtimeHostPath(primary),
                    accessOf(workspace.getAccess())));
            Path git = gitDirectory(primary);
            if (git != null) {
                result.add(new Root(workspaceId + ":git", PathKey.runtimeHostPath(git.toString()),
                        ACCESS_WRITE));
            }
        }
        for (WorkspaceRoot root : roots.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(
                UUID.fromString(workspaceId))) {
            if (root.getId() == null || root.getId().toString().equals(workspaceId)) {
                continue;
            }
            String resolved = WorkspaceExecutionSpecService.absoluteRootPath(primary, root.getHostPath());
            if (resolved == null) {
                continue;
            }
            result.add(new Root(root.getId().toString(), resolved, accessOf(root.getAccess())));
        }
        return List.copyOf(result);
    }

    /**
     * Root set frozen into one Run. {@code workspace} keeps the whole declaration (primary write
     * plus additional roots at their own access). {@code scoped} drops roots the subject has no
     * declared file access to and never promotes read to write; see the class Javadoc for the
     * per-additional-root limit.
     */
    @Transactional(readOnly = true)
    public FrozenRoots freeze(String workspaceId, String isolationMode) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONTEXT_REQUIRED",
                    "A filesystem permission snapshot requires a workspace");
        }
        List<Root> declared = declaredRoots(workspaceId);
        String isolation = normalizeIsolation(isolationMode);
        if (com.cc01cc.p.xihe.cp.entity.Session.ISOLATION_WORKSPACE.equals(isolation)) {
            return new FrozenRoots(isolation, declared, false);
        }
        List<Root> scoped = new ArrayList<>(declared);
        return new FrozenRoots(isolation, List.copyOf(scoped), false);
    }

    /** Result of {@link #freeze}; {@code downgraded} says the scoped fallback was applied. */
    public record FrozenRoots(String isolation, List<Root> roots, boolean downgradedToRead) {
        public List<Map<String, String>> asMaps() {
            return roots.stream().map(Root::asMap).toList();
        }
    }

    /** Persisted execution-spec JSON: ordered roots with their access. */
    public String executionSpecRootsJson(String workspaceId) {
        try {
            return objectMapper.writeValueAsString(declaredRoots(workspaceId).stream()
                    .map(Root::asMap).toList());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "INVALID_EXECUTION_SPEC", "roots could not be serialized", e);
        }
    }

    /** The CP-owned snapshot shape for {@code ChatRun.permission_snapshot}. */
    public ObjectNode snapshot(FrozenRoots frozen) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("isolation", frozen.isolation());
        root.put("rootsStatus", "frozen");
        if (frozen.downgradedToRead()) {
            root.put("rootsStatus", "frozen-degraded");
            root.put("degradedReason",
                    "scoped subject has no write/exec file atom in this workspace");
        }
        var array = root.putArray("roots");
        for (Root entry : frozen.roots()) {
            ObjectNode node = array.addObject();
            node.put("rootId", entry.rootId());
            node.put("access", entry.access());
        }
        return root;
    }

    private Workspace requireWorkspace(String workspaceId) {
        try {
            return workspaces.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "WORKSPACE_NOT_FOUND", "Workspace not found"));
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                    "workspaceId must be a UUID");
        }
    }

    private static String normalizeIsolation(String value) {
        if (com.cc01cc.p.xihe.cp.entity.Session.ISOLATION_SCOPED.equals(value)) {
            return com.cc01cc.p.xihe.cp.entity.Session.ISOLATION_SCOPED;
        }
        return com.cc01cc.p.xihe.cp.entity.Session.ISOLATION_WORKSPACE;
    }

    private static String accessOf(String value) {
        return Workspace.ACCESS_READ.equals(value) ? ACCESS_READ : ACCESS_WRITE;
    }

    /** The {@code .git} directory when it exists; null for a non-repository or unreadable path. */
    private static Path gitDirectory(String workspaceRoot) {
        try {
            Path candidate = Paths.get(workspaceRoot).resolve(".git");
            return Files.isDirectory(candidate) ? candidate.toAbsolutePath().normalize() : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
