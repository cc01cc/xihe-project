package com.cc01cc.p.xihe.cp.run;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * task-1723 / D-1982: the CP-frozen root set of one Run.
 *
 * <p>This service is the single reader of {@code ChatRun.permission_snapshot.roots}.
 * Runtime consumes the result; it never re-resolves grants. A missing run or a
 * non-scoped snapshot returns {@code Optional.empty()} (workspace mode), while a
 * scoped snapshot with no roots returns {@code Optional.of(List.of())} so the
 * caller can fail closed.</p>
 */
@Service
public class RunRootGrantsService implements RunRootGrants {

    private final RunPermissionSnapshotReader snapshots;
    private final RunWorkspaceRootsReader roots;
    private final ObjectMapper objectMapper;

    public RunRootGrantsService(RunPermissionSnapshotReader snapshots,
                                ObjectMapper objectMapper) {
        this(snapshots, null, objectMapper);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RunRootGrantsService(RunPermissionSnapshotReader snapshots,
                                RunWorkspaceRootsReader roots,
                                ObjectMapper objectMapper) {
        this.snapshots = snapshots;
        this.roots = roots;
        this.objectMapper = objectMapper;
    }

    private List<Map<String, String>> declaredRootsFor(String runId) {
        if (roots == null) {
            return List.of();
        }
        String workspaceId = snapshots.workspaceIdForRun(runId);
        if (workspaceId == null || workspaceId.isBlank()) {
            return List.of();
        }
        return roots.declaredRootsForRun(workspaceId);
    }

    /**
     * The frozen run grant is a ceiling, not an expansion: a snapshot written under an older
     * declaration must never turn a declared {@code read} root into {@code write}. The declared
     * root set is the current workspace declaration, and the snapshot can only remove roots or
     * reduce access.
     */
    private List<Map<String, String>> narrowToDeclaration(List<Map<String, String>> grants,
                                                          Map<String, RootGrantPath> declared) {
        List<Map<String, String>> narrowed = new ArrayList<>();
        for (Map<String, String> grant : grants) {
            RootGrantPath declaredRoot = declared.get(grant.get("rootId"));
            if (declaredRoot == null) {
                continue;
            }
            String access = "write".equals(declaredRoot.access()) ? grant.get("access") : "read";
            narrowed.add(Map.of("rootId", grant.get("rootId"), "access", access));
        }
        return List.copyOf(narrowed);
    }

    public Optional<List<Map<String, String>>> forRun(String runId) {
        JsonNode snapshot = snapshots.snapshotForRun(runId).orElse(null);
        if (snapshot == null || !"scoped".equals(snapshot.path("isolation").asText(""))) {
            return Optional.empty();
        }
        JsonNode roots = snapshot.path("roots");
        if (!roots.isArray()) {
            return Optional.of(List.of());
        }
        List<Map<String, String>> grants = new ArrayList<>();
        for (JsonNode root : roots) {
            String rootId = root.path("rootId").asText("");
            String access = root.path("access").asText("");
            if (rootId.isBlank() || !("read".equals(access) || "write".equals(access))) {
                return Optional.of(List.of());
            }
            Map<String, String> grant = new LinkedHashMap<>();
            grant.put("rootId", rootId);
            grant.put("access", access);
            grants.add(Map.copyOf(grant));
        }
        return Optional.of(List.copyOf(grants));
    }

    private static final Set<String> CWD_TOOLS = Set.of(
            "execute_command", "start_background_process", "terminal_start");

    private static final Set<String> GIT_MUTATING_SUBCOMMANDS = Set.of(
            "commit", "add", "rm", "mv", "restore", "reset", "checkout", "merge",
            "rebase", "cherry-pick", "revert", "stash", "tag", "branch",
            "update-ref", "gc", "prune");

    /**
     * task-1745: narrow one tool call inside the Run's frozen result.
     *
     * <p>{@code declaredRoots} is the workspace's current declaration, used
     * only to recover the host path matching a frozen {@code rootId}. The
     * snapshot remains the authority for <b>which roots and which access</b>
     * the Run owns; a root that is not frozen is never added, and a frozen
     * root that no longer has a declaration fails closed. The output keeps the
     * Runtime wire shape ({@code rootId/access}) and never carries host paths.</p>
     *
     * <p>Filesystem tools narrow by their own target path. Command tools
     * narrow only by an explicit {@code cwd}; without one they keep the whole
     * frozen set and the caller must record {@code narrowing=run-default}.
     * A {@code git} mutation additionally needs the independent {@code .git}
     * root when it is frozen; it is never inferred into the work-tree grant.</p>
     */
    public Optional<List<Map<String, String>>> forCall(String runId, String toolName,
                                                       JsonNode arguments,
                                                       List<Map<String, String>> declaredRoots) {
        Optional<List<Map<String, String>>> frozen = forRun(runId);
        if (frozen.isEmpty() || toolName == null || toolName.isBlank()) {
            return frozen;
        }
        List<Map<String, String>> grants = frozen.get();
        if (grants.isEmpty() || declaredRoots == null || declaredRoots.isEmpty()) {
            return Optional.of(grants);
        }
        Map<String, RootGrantPath> declared = declaredByRootId(declaredRoots);
        if (declared.isEmpty()) {
            return Optional.of(List.of());
        }
        grants = narrowToDeclaration(grants, declared);
        List<RootGrantPath> resolved = new ArrayList<>();
        for (Map<String, String> grant : grants) {
            String rootId = grant.get("rootId");
            RootGrantPath root = declared.get(rootId);
            if (root == null) {
                return Optional.of(List.of());
            }
            resolved.add(new RootGrantPath(root.rootId(),
                    root.path(), grant.get("access")));
        }
        List<Target> targets = targetsOf(toolName, arguments);
        if (targets.isEmpty()) {
            return Optional.of(grants);
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        String primary = resolved.isEmpty() ? null : resolved.get(0).path();
        for (Target target : targets) {
            String normalized = normalizeTarget(target.path(), primary);
            if (normalized == null) {
                return Optional.of(List.of());
            }
            RootGrantPath match = deepestContaining(resolved, normalized);
            if (match == null) {
                return Optional.of(List.of());
            }
            if (isGitMetadata(normalized) && !match.isGit()) {
                return Optional.of(List.of());
            }
            if (target.write() && !"write".equals(match.access())) {
                return Optional.of(List.of());
            }
            selected.add(match.rootId());
        }
        if (CWD_TOOLS.contains(toolName) && isGitMutation(arguments)) {
            RootGrantPath git = resolved.stream()
                    .filter(RootGrantPath::isGit)
                    .filter(root -> "write".equals(root.access()))
                    .findFirst()
                    .orElse(null);
            if (git == null) {
                return Optional.of(List.of());
            }
            selected.add(git.rootId());
        }
        List<Map<String, String>> narrowed = new ArrayList<>();
        for (RootGrantPath root : resolved) {
            if (selected.contains(root.rootId())) {
                narrowed.add(Map.of("rootId", root.rootId(), "access", root.access()));
            }
        }
        return Optional.of(List.copyOf(narrowed));
    }

    /** Per-call grants using the Run's own workspace declaration. */
    public Optional<List<Map<String, String>>> forCall(String runId, String toolName,
                                                       JsonNode arguments) {
        Optional<List<Map<String, String>>> frozen = forRun(runId);
        if (frozen.isEmpty()) {
            return Optional.empty();
        }
        List<Map<String, String>> declared = declaredRootsFor(runId);
        if (declared.isEmpty()) {
            // No declaration source: a call with no explicit target keeps the
            // CP-frozen run set as run-default; a target-bearing call cannot be
            // matched to a path and must fail closed.
            return targetsOf(toolName, arguments).isEmpty()
                    ? frozen : Optional.of(List.of());
        }
        return forCall(runId, toolName, arguments, declared);
    }

    /** Serialized per-call grants using the Run's workspace declaration. */
    public Optional<String> headerForCall(String runId, String toolName, JsonNode arguments) {
        Optional<List<Map<String, String>>> grants = forCall(runId, toolName, arguments);
        if (grants.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.writeValueAsString(grants.get()));
        } catch (Exception error) {
            throw new IllegalStateException("root grants could not be serialized", error);
        }
    }

    private record RootGrantPath(String rootId, String path, String access) {
        boolean isGit() {
            return rootId.endsWith(":git") || path.endsWith("/.git");
        }
    }

    private record Target(String path, boolean write) {}

    private static Map<String, RootGrantPath> declaredByRootId(List<Map<String, String>> roots) {
        Map<String, RootGrantPath> result = new LinkedHashMap<>();
        for (Map<String, String> root : roots) {
            String rootId = root.get("rootId");
            String hostPath = root.get("hostPath");
            String access = root.get("access");
            String normalized = normalize(hostPath);
            if (rootId == null || rootId.isBlank() || normalized == null
                    || !isAbsolute(normalized)) {
                continue;
            }
            result.put(rootId, new RootGrantPath(rootId, normalized, access));
        }
        return result;
    }

    private static List<Target> targetsOf(String toolName, JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            return CWD_TOOLS.contains(toolName) ? List.of() : List.of(new Target("", false));
        }
        List<Target> targets = new ArrayList<>();
        switch (toolName) {
            case "read_file", "read_file_range", "list_directory", "glob", "grep",
                    "get_file_info", "watch_directory", "extract_pdf_text" ->
                    add(targets, arguments, "path", false);
            case "write_file", "mkdir", "delete_file", "delete_directory" ->
                    add(targets, arguments, "path", true);
            case "edit_file" -> add(targets, arguments, "file_path", true);
            case "move_file", "copy_file" -> {
                add(targets, arguments, "from", false);
                add(targets, arguments, "to", true);
            }
            case "apply_patch" -> {
                JsonNode patches = arguments.path("patches");
                if (patches.isArray()) {
                    for (JsonNode patch : patches) {
                        add(targets, patch, "path", true);
                    }
                } else {
                    targets.add(new Target("", true));
                }
            }
            case "execute_command", "start_background_process", "terminal_start" ->
                    addOptional(targets, arguments, "cwd", true);
            default -> { }
        }
        return targets;
    }

    /** A command's cwd is optional: absent means no narrowing input, not an empty target. */
    private static void addOptional(List<Target> targets, JsonNode args, String key,
                                    boolean write) {
        JsonNode node = args == null ? null : args.get(key);
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isTextual() || node.textValue().isBlank()) {
            targets.add(new Target("", write));
            return;
        }
        targets.add(new Target(node.textValue(), write));
    }

    private static void add(List<Target> targets, JsonNode args, String key, boolean write) {
        JsonNode node = args == null ? null : args.get(key);
        if (node == null || node.isNull()) {
            targets.add(new Target("", write));
            return;
        }
        if (!node.isTextual() || node.textValue().isBlank()) {
            targets.add(new Target("", write));
            return;
        }
        targets.add(new Target(node.textValue(), write));
    }

    private static boolean isGitMutation(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            return false;
        }
        String command = arguments.path("command").asText("");
        String base = command.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        if (!base.equalsIgnoreCase("git")) {
            return false;
        }
        JsonNode args = arguments.path("args");
        if (!args.isArray()) {
            return false;
        }
        for (JsonNode arg : args) {
            String value = arg.asText("");
            if (!value.startsWith("-") && !value.isBlank()) {
                return GIT_MUTATING_SUBCOMMANDS.contains(value.toLowerCase(Locale.ROOT));
            }
        }
        return false;
    }

    private static RootGrantPath deepestContaining(
            List<RootGrantPath> roots, String target) {
        RootGrantPath selected = null;
        int depth = -1;
        for (RootGrantPath root : roots) {
            if (!within(target, root.path())) {
                continue;
            }
            int current = root.path().split("/").length;
            if (current > depth) {
                selected = root;
                depth = current;
            }
        }
        return selected;
    }

    private static boolean within(String child, String parent) {
        if (child.equals(parent)) {
            return true;
        }
        String prefix = parent.endsWith("/") ? parent : parent + "/";
        return child.startsWith(prefix);
    }

    private static String normalizeTarget(String raw, String primary) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().replace('\\', '/');
        boolean absolute = value.startsWith("/")
                || (value.length() >= 3 && Character.isLetter(value.charAt(0))
                && value.charAt(1) == ':' && value.charAt(2) == '/');
        String normalized = normalize(value);
        if (normalized == null) {
            return null;
        }
        if (absolute) {
            return normalized;
        }
        if (primary == null) {
            return null;
        }
        String joined = primary.endsWith("/")
                ? primary + normalized.substring(1)
                : primary + normalized;
        return normalize(joined);
    }

    private static boolean isGitMetadata(String path) {
        for (String segment : path.split("/")) {
            if (segment.equals(".git")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAbsolute(String normalized) {
        return normalized.startsWith("/")
                || (normalized.length() >= 3
                && normalized.charAt(1) == ':'
                && normalized.charAt(2) == '/');
    }

    /** Windows-style comparison: drive upper, path lower, no `..`. */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().replace('\\', '/');
        if (value.isEmpty()) {
            return null;
        }
        for (String segment : value.split("/")) {
            if (segment.equals("..")) {
                return null;
            }
        }
        String drive = "";
        if (value.length() >= 2 && Character.isLetter(value.charAt(0)
                ) && value.charAt(1) == ':') {
            drive = String.valueOf(Character.toUpperCase(value.charAt(0))) + ":";
            value = value.substring(2);
        }
        String[] parts = value.split("/");
        List<String> kept = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            kept.add(part.toLowerCase(Locale.ROOT));
        }
        String body = String.join("/", kept);
        if (body.isEmpty()) {
            return drive.isEmpty() ? "/" : drive + "/";
        }
        return drive.isEmpty() ? "/" + body : drive + "/" + body;
    }

    /** JSON array for the Runtime MCP header; empty for workspace-mode runs. */
    public Optional<String> headerForRun(String runId) {
        Optional<List<Map<String, String>>> grants = forRun(runId);
        if (grants.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.writeValueAsString(grants.get()));
        } catch (Exception error) {
            throw new IllegalStateException("root grants could not be serialized", error);
        }
    }

    @Override
    public Optional<String> workingRootIdForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return snapshots.workingRootIdForRun(runId)
                .filter(rootId -> !rootId.isBlank());
    }

    /** task-1745: serialized per-call grants for the Runtime MCP header. */
    public Optional<String> headerForCall(String runId, String toolName, JsonNode arguments,
                                          List<Map<String, String>> declaredRoots) {
        Optional<List<Map<String, String>>> grants =
                forCall(runId, toolName, arguments, declaredRoots);
        if (grants.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.writeValueAsString(grants.get()));
        } catch (Exception error) {
            throw new IllegalStateException("root grants could not be serialized", error);
        }
    }

}
