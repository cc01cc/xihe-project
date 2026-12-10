package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * task-2088: the CP owner of "which declared root is this Run's working root".
 *
 * <p>The resolver is deliberately strict: a configured default/override is never replaced with
 * "the first active root" or the Workspace host path. A missing, cross-workspace, soft-deleted or
 * unavailable root fails closed at admission. The Run row keeps the resolved identity and a
 * CP-private path snapshot; Runtime still resolves paths from {@code rootId}.</p>
 */
@Service
public class WorkingRootService {

    public static final String SOURCE_WORKSPACE_DEFAULT = "workspace_default";
    public static final String SOURCE_SESSION_OVERRIDE = "session_override";
    public static final String SOURCE_CONTINUATION = "continuation";

    private final WorkspaceRepository workspaces;
    private final WorkspaceRootRepository roots;

    public WorkingRootService(WorkspaceRepository workspaces, WorkspaceRootRepository roots) {
        this.workspaces = workspaces;
        this.roots = roots;
    }

    /** One immutable admission result. {@code hostPath} is CP-private audit state. */
    public record Resolved(UUID rootId, String hostPath, String source, Instant resolvedAt) {
    }

    /** The two display states a Session read can expose. */
    public record Effective(UUID rootId, String source) {
    }

    /**
     * Resolve the Run working root once. Session override wins; an absent override inherits the
     * Workspace default at this moment. The root must belong to the Session workspace, be active
     * and still be a readable directory.
     */
    @Transactional(readOnly = true)
    public Resolved resolveForRun(Session session) {
        if (session == null || session.getWorkspaceId() == null
                || session.getWorkspaceId().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_REQUIRED",
                    "This Run has no workspace working root");
        }
        Workspace workspace = requireWorkspace(session.getWorkspaceId());
        UUID rootId = session.getWorkingRootId();
        String source = SOURCE_SESSION_OVERRIDE;
        if (rootId == null) {
            rootId = workspace.getDefaultWorkingRootId();
            source = SOURCE_WORKSPACE_DEFAULT;
        }
        if (rootId == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_REQUIRED",
                    "The workspace has no default working root");
        }
        WorkspaceRoot root = requireActiveRoot(workspace, rootId);
        String hostPath = requireUsablePath(root);
        return new Resolved(root.getId(), hostPath, source, Instant.now());
    }

    /**
     * Read-side projection only: it names the explicit override or the current Workspace default
     * without validating path availability. Admission always goes through {@link #resolveForRun}.
     */
    @Transactional(readOnly = true)
    public Optional<Effective> effective(Session session) {
        if (session == null) {
            return Optional.empty();
        }
        if (session.getWorkingRootId() != null) {
            return Optional.of(new Effective(session.getWorkingRootId(), SOURCE_SESSION_OVERRIDE));
        }
        if (session.getWorkspaceId() == null || session.getWorkspaceId().isBlank()) {
            return Optional.empty();
        }
        try {
            return workspaces.findByIdAndDeletedAtIsNull(UUID.fromString(session.getWorkspaceId()))
                    .map(Workspace::getDefaultWorkingRootId)
                    .filter(rootId -> rootId != null)
                    .map(rootId -> new Effective(rootId, SOURCE_WORKSPACE_DEFAULT));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /**
     * Validate a Session override write. The caller keeps the transaction; this method only
     * enforces workspace membership, active state and a usable directory.
     */
    @Transactional(readOnly = true)
    public WorkspaceRoot requireOverrideRoot(String workspaceId, String rootId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKING_ROOT_INVALID",
                    "A workspace is required for a Session working root");
        }
        Workspace workspace = requireWorkspace(workspaceId);
        UUID parsed;
        try {
            parsed = UUID.fromString(rootId);
        } catch (RuntimeException malformed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKING_ROOT_INVALID",
                    "workingRootId must be a root UUID");
        }
        WorkspaceRoot root = requireActiveRoot(workspace, parsed);
        requireUsablePath(root);
        return root;
    }

    /**
     * The working root must be one of the Run's frozen declared roots, never a derived
     * {@code :git} metadata root.
     */
    public void requireInPermissionSnapshot(Resolved working, JsonNode permissionSnapshot) {
        String expected = working.rootId().toString();
        JsonNode frozen = permissionSnapshot == null ? null : permissionSnapshot.path("roots");
        if (frozen != null && frozen.isArray()) {
            for (JsonNode root : frozen) {
                String rootId = root.path("rootId").asText("");
                if (expected.equals(rootId) && !rootId.endsWith(":git")) {
                    return;
                }
            }
        }
        throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_NOT_PERMITTED",
                "The working root is not part of this Run's frozen permission roots");
    }

    private Workspace requireWorkspace(String workspaceId) {
        try {
            return workspaces.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId))
                    .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                            "WORKING_ROOT_INVALID", "The workspace is missing or deleted"));
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_INVALID",
                    "The workspace id is invalid");
        }
    }

    private WorkspaceRoot requireActiveRoot(Workspace workspace, UUID rootId) {
        WorkspaceRoot root = roots.findById(rootId)
                .filter(candidate -> candidate.getDeletedAt() == null)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                        "WORKING_ROOT_INVALID", "The working root is missing or deleted"));
        if (!workspace.getId().equals(root.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_INVALID",
                    "The working root belongs to another workspace");
        }
        return root;
    }

    private static String requireUsablePath(WorkspaceRoot root) {
        String lexical = PathKey.lexical(root.getHostPath());
        if (lexical == null || lexical.isBlank() || !isAbsolute(lexical)) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_INVALID",
                    "The working root path is not an absolute host path");
        }
        try {
            if (!Files.isDirectory(Path.of(PathKey.runtimeHostPath(lexical)))) {
                throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_UNAVAILABLE",
                        "The working root directory is not accessible");
            }
        } catch (RuntimeException invalidPath) {
            if (invalidPath instanceof CpApiException api) {
                throw api;
            }
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_INVALID",
                    "The working root path is invalid");
        }
        return lexical;
    }

    private static boolean isAbsolute(String lexical) {
        try {
            return Path.of(PathKey.runtimeHostPath(lexical)).isAbsolute();
        } catch (RuntimeException invalid) {
            return false;
        }
    }
}
