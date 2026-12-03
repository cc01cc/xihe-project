package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.AtomNames;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGrants;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.policy.ResourceIdentity;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.run.RunWorkspaceRootsReader;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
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
import java.util.Set;
import java.util.UUID;

/**
 * task-1723 (D-1982): the CP owner of the root + access result.
 *
 * <p>There are two consumers: the execution spec (Runtime hydrate / MXC) and the Run permission
 * snapshot (what this Run was admitted with). Both read the same resolved list here, so a root
 * cannot be read-only in one surface and write in the other.</p>
 *
     * <p>{@code scoped} is resolved from the Run's subject. A HUMAN run reads the user's own file
     * atoms; an AGENT run reads the binding cap intersected with the agent-principal grant path.
     * The grant vocabulary still has one {@code fs:} namespace per <b>workspace</b>, so the
     * implementation can only narrow on the <b>access axis</b>: a subject without write/exec/delete
     * file atoms loses write on the primary root and {@code .git}; a subject without read file atoms
     * gets no roots at all (fail closed). Per-additional-root membership is not expressible and
     * remains UNMEASURED.</p>
 */
@Service
public class WorkspacePermissionRootsService implements RunWorkspaceRootsReader {

    public static final String ACCESS_READ = "read";
    public static final String ACCESS_WRITE = "write";

    private final WorkspaceRepository workspaces;
    private final WorkspaceRootRepository roots;
    private final AuthorizationGrantRepository grants;
    private final WorkspaceAgentRepository workspaceAgents;
    private final OrgUnitGrants orgUnitGrants;
    private final GrantIntersectionEvaluator evaluator;
    private final ObjectMapper objectMapper;

    public WorkspacePermissionRootsService(WorkspaceRepository workspaces,
                                           WorkspaceRootRepository roots,
                                           AuthorizationGrantRepository grants,
                                           WorkspaceAgentRepository workspaceAgents,
                                           OrgUnitGrants orgUnitGrants,
                                           GrantIntersectionEvaluator evaluator,
                                           ObjectMapper objectMapper) {
        this.workspaces = workspaces;
        this.roots = roots;
        this.grants = grants;
        this.workspaceAgents = workspaceAgents;
        this.orgUnitGrants = orgUnitGrants;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
    }

    /**
     * The Run's own subject facts. {@code principalKind}/{@code principalId} identify the agent or
     * human whose cap decides this run's file access; the caller resolves them once at admission
     * (the same identity the permission path already stamps), so no second roster read is needed.
     */
    public record Subject(String userId, String sessionId, String principalKind, UUID principalId) {}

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
            String primaryAccess = accessOf(workspace.getAccess());
            result.add(new Root(workspaceId, PathKey.runtimeHostPath(primary),
                    primaryAccess));
            Path git = gitDirectory(primary);
            if (git != null) {
                result.add(new Root(workspaceId + ":git", PathKey.runtimeHostPath(git.toString()),
                        primaryAccess));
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

    @Override
    @Transactional(readOnly = true)
    public List<Map<String, String>> declaredRootsForRun(String workspaceId) {
        return declaredRoots(workspaceId).stream().map(Root::asMap).toList();
    }

    /**
     * Root set frozen into one Run. {@code workspace} keeps the whole declaration (primary write
     * plus additional roots at their own access). {@code scoped} resolves the subject's file atoms
     * and applies the two provable rules:
     *
     * <ul>
     *   <li>no write/exec/delete file atom ⇒ every surviving root becomes read and
     *       {@code .git} is dropped;</li>
     *   <li>no read file atom ⇒ an empty root set (fail closed).</li>
     * </ul>
     *
     * <p>Additional roots keep their declared access only when the subject has the write axis;
     * otherwise they are narrowed to read as well. Per-root membership is not expressible in the
     * current {@code fs:} vocabulary.</p>
     */
    @Transactional(readOnly = true)
    public FrozenRoots freeze(String workspaceId, String isolationMode, Subject subject) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONTEXT_REQUIRED",
                    "A filesystem permission snapshot requires a workspace");
        }
        Workspace workspace = requireWorkspace(workspaceId);
        List<Root> declared = declaredRoots(workspaceId);
        String executionMode = normalizeExecutionMode(workspace.getExecutionMode());
        String isolation = normalizeIsolation(isolationMode);
        if (com.cc01cc.p.xihe.cp.entity.Session.ISOLATION_WORKSPACE.equals(isolation)) {
            return new FrozenRoots(isolation, executionMode, declared, false, null);
        }
        FileAccess access = resolveFileAccess(workspaceId, subject);
        if (!access.read()) {
            return new FrozenRoots(isolation, executionMode, List.of(), true,
                    "scoped subject has no read file atom in this workspace");
        }
        if (!access.write()) {
            List<Root> narrowed = new ArrayList<>();
            for (Root root : declared) {
                if (isGitRoot(root)) {
                    continue;
                }
                narrowed.add(new Root(root.rootId(), root.hostPath(), ACCESS_READ));
            }
            return new FrozenRoots(isolation, executionMode, List.copyOf(narrowed), true,
                    "scoped subject has no write/exec file atom in this workspace");
        }
        return new FrozenRoots(isolation, executionMode, declared, false, null);
    }

    /** Result of {@link #freeze}; {@code downgraded} says the scoped fallback was applied. */
    public record FrozenRoots(String isolation, String executionMode, List<Root> roots,
                              boolean downgraded, String degradedReason) {
        public List<Map<String, String>> asMaps() {
            return roots.stream().map(Root::asMap).toList();
        }
    }

    /** The two file axes this projection can prove from a cap. */
    record FileAccess(boolean read, boolean write) {}

    private FileAccess resolveFileAccess(String workspaceId, Subject subject) {
        if (subject == null || subject.principalId() == null
                || subject.principalKind() == null || subject.principalKind().isBlank()) {
            return new FileAccess(false, false);
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms;
        try {
            atoms = fileAtomsFor(workspaceId, subject);
        } catch (RuntimeException unavailable) {
            return new FileAccess(false, false);
        }
        if (atoms.isEmpty()) {
            return new FileAccess(false, false);
        }
        boolean read = false;
        boolean write = false;
        for (GrantIntersectionEvaluator.PermissionAtom atom : atoms) {
            if (!isFileAtomForWorkspace(atom, workspaceId)) {
                continue;
            }
            String action = AtomNames.bare(atom.actionClass());
            if (ToolFaceRegistry.ACTION_READ.equals(action)) {
                read = true;
            } else if (ToolFaceRegistry.ACTION_WRITE.equals(action)
                    || ToolFaceRegistry.ACTION_EXEC.equals(action)
                    || ToolFaceRegistry.ACTION_DELETE.equals(action)) {
                write = true;
            }
        }
        return new FileAccess(read, write);
    }

    /**
     * File atoms of the run's subject without touching {@code AgentPrincipalService} (which
     * depends on {@code WorkspaceService → WorkspaceExecutionSpecService → this service}). The
     * binding snapshot stays a ceiling, so a principal grant can never widen it.
     */
    private Set<GrantIntersectionEvaluator.PermissionAtom> fileAtomsFor(
            String workspaceId, Subject subject) {
        UUID workspace = UUID.fromString(workspaceId);
        if ("AGENT".equals(subject.principalKind())) {
            WorkspaceAgent binding = workspaceAgents.findById(
                    new WorkspaceAgentId(subject.principalId(), workspace)).orElse(null);
            if (binding == null) {
                return Set.of();
            }
            Set<GrantIntersectionEvaluator.PermissionAtom> principalAtoms = unionFor(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, subject.principalId(), workspace);
            Set<GrantIntersectionEvaluator.PermissionAtom> bindingAtoms =
                    evaluator.parse(binding.getPermissionsSnapshot());
            Set<GrantIntersectionEvaluator.PermissionAtom> effective =
                    new java.util.LinkedHashSet<>();
            for (GrantIntersectionEvaluator.PermissionAtom atom : principalAtoms) {
                for (GrantIntersectionEvaluator.PermissionAtom ceiling : bindingAtoms) {
                    if (atom.actionClass().equals(ceiling.actionClass())
                            && ToolFaceRegistry.resourceCovers(atom.actionClass(),
                            ceiling.resource(), atom.resource())) {
                        effective.add(atom);
                        break;
                    }
                }
            }
            return Set.copyOf(effective);
        }
        if ("HUMAN".equals(subject.principalKind())) {
            UUID humanId;
            try {
                humanId = subject.userId() == null || subject.userId().isBlank()
                        ? subject.principalId() : UUID.fromString(subject.userId());
            } catch (IllegalArgumentException malformed) {
                return Set.of();
            }
            return unionFor(GrantPrincipalPathResolver.USER, humanId, workspace);
        }
        return Set.of();
    }

    private Set<GrantIntersectionEvaluator.PermissionAtom> unionFor(
            String subjectType, UUID principalId, UUID workspace) {
        List<AuthorizationGrant> scoped = grants.findScopedGrants(
                subjectType, principalId, GrantSources.EVALUATION_SOURCES, workspace);
        java.util.Collection<AuthorizationGrant> expanded =
                orgUnitGrants.forPrincipal(subjectType, principalId);
        return evaluator.union(OrgUnitGrants.merge(scoped, expanded));
    }

    /**
     * An {@code fs:} atom counts only when its declaration key belongs to this workspace, or is the
     * bare {@code *} wildcard (which covers every workspace). A path key from another workspace must
     * never make this workspace writable.
     */
    private static boolean isFileAtomForWorkspace(
            GrantIntersectionEvaluator.PermissionAtom atom, String workspaceId) {
        if (atom == null || atom.resource() == null) {
            return false;
        }
        if ("*".equals(atom.resource())) {
            return true;
        }
        ResourceIdentity.FsKey key = ResourceIdentity.parseDeclaration(atom.resource());
        return key != null && workspaceId.equals(key.rootScopeId());
    }

    private static boolean isGitRoot(Root root) {
        return root != null && root.rootId() != null && root.rootId().endsWith(":git");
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
        root.put("executionMode", frozen.executionMode());
        root.put("rootsStatus", "frozen");
        root.put("downgraded", frozen.downgraded());
        if (frozen.downgraded()) {
            root.put("rootsStatus", "frozen-degraded");
            root.put("degradedReason", frozen.degradedReason());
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

    private static String normalizeExecutionMode(String value) {
        return value == null || value.isBlank() ? "docker" : value.trim();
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
