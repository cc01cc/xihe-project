package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.service.MxcManagedInstallService;
import com.cc01cc.p.xihe.cp.service.WorkspaceNestedReposService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.service.workspace.WorkspaceEnvDeclaration;
import com.cc01cc.p.xihe.cp.service.workspace.WorkspaceEnvPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceController {

    private final WorkspaceService workspaceService;
    private final WorkspaceBackendPolicy backendPolicy;
    private final WorkspaceNestedReposService nestedReposService;
    private final RequesterAuthority requesterAuthority;
    private final WorkspaceImportSourceService importSourceService;
    private final WorkspaceEnvPolicy envPolicy;

    /**
     * task-992: optional so existing constructor-based tests keep working; production
     * wiring always provides it. A missing bean degrades to 503, never to a fake "managed" state.
     */
    @Autowired(required = false)
    private MxcManagedInstallService mxcManagedInstallService;

    @Autowired
    public WorkspaceController(WorkspaceService workspaceService, WorkspaceBackendPolicy backendPolicy,
                               WorkspaceNestedReposService nestedReposService,
                               RequesterAuthority requesterAuthority,
                               WorkspaceImportSourceService importSourceService,
                               WorkspaceEnvPolicy envPolicy) {
        this.workspaceService = workspaceService;
        this.backendPolicy = backendPolicy;
        this.nestedReposService = nestedReposService;
        this.requesterAuthority = requesterAuthority;
        this.importSourceService = importSourceService;
        this.envPolicy = envPolicy;
    }

    WorkspaceController(WorkspaceService workspaceService, WorkspaceBackendPolicy backendPolicy,
            WorkspaceNestedReposService nestedReposService,
            RequesterAuthority requesterAuthority,
            WorkspaceImportSourceService importSourceService) {
        this(workspaceService, backendPolicy, nestedReposService, requesterAuthority,
                importSourceService, new WorkspaceEnvPolicy());
    }

    private MxcManagedInstallService mxcInstaller() {
        if (mxcManagedInstallService == null) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, "MXC_INSTALL_UNAVAILABLE",
                    "The managed MXC installer is not available on this instance.");
        }
        return mxcManagedInstallService;
    }

    /** task-992: install state for the execution-mode selector (managed|system|missing + version/size). */
    @GetMapping("/mxc-install")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> mxcInstallSnapshot() {
        try {
            return ResponseEntity.ok(mxcInstaller().snapshot());
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    /**
     * task-992: one-click managed install. Instance-owner write face; the archive is
     * checksum-pinned, extracted only from {@code x64/**}, and lands atomically under the
     * product-owned directory. A failure never blocks workspace creation (host mode remains).
     */
    @PostMapping("/mxc-install")
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PolicyChecked(atom = "action:WRITE_INSTANCE_CONTENT")
    public ResponseEntity<?> mxcInstall() {
        try {
            return ResponseEntity.ok(mxcInstaller().install());
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    /** task-992: instance-owner override to an already installed executable (file-based, no DB channel). */
    @org.springframework.web.bind.annotation.PutMapping("/mxc-install/override")
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PolicyChecked(atom = "action:WRITE_INSTANCE_CONTENT")
    public ResponseEntity<?> mxcInstallOverride(@RequestBody(required = false) Map<String, String> body) {
        try {
            return ResponseEntity.ok(mxcInstaller().setOverride(body == null ? null : body.get("executablePath")));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    @DeleteMapping("/mxc-install/override")
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PolicyChecked(atom = "action:WRITE_INSTANCE_CONTENT")
    public ResponseEntity<?> clearMxcInstallOverride() {
        try {
            return ResponseEntity.ok(mxcInstaller().clearOverride());
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    /**
     * task-980: host roots for the workspace import wizard. It exposes root names only
     * (Windows drive letters / POSIX root), never directory contents; per-directory reads
     * stay on the Runtime-backed {@code /workspaces/import-sources} face. Reuses the
     * existing workspace read atom instead of inventing a new permission.
     */
    @GetMapping("/import-source-roots")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> importSourceRoots() {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return ResponseEntity.ok(importSourceService.listRoots());
    }

    @GetMapping("/current")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> current() {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return workspaceService.findCurrentWorkspace(userId)
                .<ResponseEntity<?>>map(workspace -> ResponseEntity.ok(toMap(workspace,
                        workspaceService.ownerIdOf(workspace.getId()),
                        userId, canSeeHostPaths(workspace), roleFor(workspace, userId),
                        workspaceService.listRoots(workspace.getId().toString()), envPolicy, false)))
                .orElseGet(() -> ProblemDetailsHandler.problemResponse(
                        HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> list() {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return ResponseEntity.ok(workspaceService.getWorkspacesByUser(userId).stream()
                .map(workspace -> toMap(workspace, workspaceService.ownerIdOf(workspace.getId()),
                        userId, canSeeHostPaths(workspace), roleFor(workspace, userId),
                        workspaceService.listRoots(workspace.getId().toString()), envPolicy, false)).toList());
    }

    @GetMapping("/{workspaceId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> get(@PathVariable String workspaceId,
            @RequestParam(name = "includeRuntimeEnvValues", required = false, defaultValue = "false")
            boolean includeRuntimeEnvValues) {
        String userId = TenantContext.getUserId();
        try {
            return toView(workspaceService.requireAccessibleWorkspace(workspaceId, userId), userId,
                    includeRuntimeEnvValues);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    ResponseEntity<?> get(String workspaceId) {
        return get(workspaceId, false);
    }

    /**
     * PLAN-0641 T2.3: nested-repository discovery read face (TTL-cached CP-side;
     * contract F2). Unknown/inaccessible workspace → the same 404/403 problem as
     * {@link #get}, decided before the Runtime is touched.
     */
    @GetMapping("/{workspaceId}/nested-repos")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> nestedRepos(@PathVariable String workspaceId) {
        String userId = TenantContext.getUserId();
        try {
            return ResponseEntity.ok(nestedReposService.listNestedRepos(workspaceId, userId));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> create(
            @RequestBody(required = false) CreateWorkspaceRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            // PLAN-0612 M4: the frozen docker backend is refused at creation time with a
            // stable 409 before any row/spec is written. A blank storageMode is the
            // historical default (managed_import → docker), so it is gated too.
            String requestedStorageMode = request == null ? null : request.storageMode();
            if (requestedStorageMode == null || requestedStorageMode.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "storageMode is required: the docker workspace backend is frozen, so create"
                                + " the workspace explicitly as direct_attach with hostPath + executionMode"
                                + " (windows-mxc|windows-host)");
            }
            if ("managed_import".equalsIgnoreCase(requestedStorageMode.trim())) {
                backendPolicy.requireCreationAllowed();
            }
            String name = request == null || request.name() == null ? "Default Workspace" : request.name();
            String description = request == null ? null : request.description();
            String profile = request == null ? null : request.profile();
            String image = request == null ? null : request.image();
            String storageMode = request == null ? null : request.storageMode();
            String hostPath = request == null ? null : request.hostPath();
            List<Map<String, String>> roots = request == null ? null : request.roots();
            String defaultRootPath = request == null ? null : request.defaultRootPath();
            String executionMode = request == null ? null : request.executionMode();
            // D-1961 D1: the ack rule lives in WorkspaceBackendPolicy (next to the other backend gates).
            WorkspaceBackendPolicy.requireNoIsolationAck(executionMode,
                    request != null && request.isNoIsolationAcknowledged());
            Workspace workspace = defaultRootPath == null
                    ? workspaceService.createWorkspaceWithRuntimeEnv(
                            name, description, userId, profile, image,
                            storageMode, hostPath, roots, executionMode, idempotencyKey,
                            request == null ? null : request.runtimeEnv())
                    : workspaceService.createWorkspaceWithRuntimeEnv(
                            name, description, userId, profile, image,
                            storageMode, hostPath, roots, defaultRootPath, executionMode,
                            idempotencyKey, request == null ? null : request.runtimeEnv());
            // toView already returns a ResponseEntity. Nesting it as the body
            // serializes `{body, headers, statusCode}` and hides workspace.id
            // from the UI response.
            // PLAN-0610 W4b: the creator is the owner through the WS_OWNER binding written by the service.
        return ResponseEntity.status(HttpStatus.CREATED).body(toMap(workspace,
                workspaceService.ownerIdOf(workspace.getId()), userId, canSeeHostPaths(workspace),
                "OWNER",
                workspaceService.listRoots(workspace.getId().toString()), envPolicy, false));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @PatchMapping("/{workspaceId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> update(
            @PathVariable String workspaceId,
            @RequestBody(required = false) UpdateWorkspaceRequest request) {
        String userId = TenantContext.getUserId();
        try {
            String name = request == null ? null : request.name();
            String description = request == null ? null : request.description();
            WorkspaceEnvDeclaration runtimeEnv = request == null ? null : request.runtimeEnv();
            String defaultWorkingRootId = request == null ? null : request.defaultWorkingRootId();
            Workspace workspace = defaultWorkingRootId == null
                    ? workspaceService.updateWorkspace(workspaceId, userId, name, description,
                            runtimeEnv)
                    : workspaceService.updateWorkspace(workspaceId, userId, name, description,
                            runtimeEnv, defaultWorkingRootId);
            return toView(workspace, userId, false);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @DeleteMapping("/{workspaceId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:delete")
    public ResponseEntity<?> delete(@PathVariable String workspaceId) {
        String userId = TenantContext.getUserId();
        try {
            workspaceService.deleteWorkspace(workspaceId, userId);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    // ---------------------------------------------------------------- PLAN-0639 M1: root CRUD

    @PostMapping("/{workspaceId}/roots")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> addRoot(
            @PathVariable String workspaceId,
            @RequestBody(required = false) RootCreateRequest request) {
        String userId = TenantContext.getUserId();
        try {
            String path = request == null ? null : request.path();
            String alias = request == null ? null : request.alias();
            String access = request == null ? null : request.access();
            WorkspaceRoot root = workspaceService.addRoot(workspaceId, userId, path, alias, access);
            Workspace workspace = workspaceService.requireAccessibleWorkspace(workspaceId, userId);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(WorkspaceWireView.rootToMap(workspace, root, canSeeHostPaths(workspace)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @PatchMapping("/{workspaceId}/roots/{rootId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> patchRoot(
            @PathVariable String workspaceId,
            @PathVariable String rootId,
            @RequestBody(required = false) RootPatchRequest request) {
        String userId = TenantContext.getUserId();
        try {
            String alias = request == null ? null : request.alias();
            Integer position = request == null ? null : request.position();
            String access = request == null ? null : request.access();
            WorkspaceRoot root = workspaceService.patchRoot(workspaceId, rootId, userId, alias, position, access);
            Workspace workspace = workspaceService.requireAccessibleWorkspace(workspaceId, userId);
            return ResponseEntity.ok(WorkspaceWireView.rootToMap(workspace, root, canSeeHostPaths(workspace)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @DeleteMapping("/{workspaceId}/roots/{rootId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> deleteRoot(
            @PathVariable String workspaceId,
            @PathVariable String rootId) {
        String userId = TenantContext.getUserId();
        try {
            workspaceService.deleteRoot(workspaceId, rootId, userId);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-859: host-path visibility is an <b>atom + resource</b> decision, never
     * {@code userId.equals(ownerId)}. The atom is {@code action:MANAGE_WORKSPACE_RUNTIME}
     * (the workspace's runtime root is what a host path describes) and the resource is that
     * workspace's {@code fs:<id>} tree. Default seeds keep today's population exactly: instance
     * ADMIN and workspace WS_OWNER hold it; WS_EDITOR/WS_VIEWER do not.
     */
    private boolean canSeeHostPaths(Workspace workspace) {
        if (requesterAuthority == null) {
            return false;
        }
        String workspaceId = workspace.getId() == null ? null : workspace.getId().toString();
        if (workspaceId == null) {
            return false;
        }
        try {
            return requesterAuthority.allowsForUser(new PolicyRequest(
                    "workspace.hostpath.read",
                    List.of(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
                    List.of("fs:" + workspaceId),
                    ToolShape.OPAQUE,
                    TenantContext.getUserId(),
                    workspaceId,
                    null, null, null), UUID.fromString(workspaceId));
        } catch (IllegalArgumentException e) {
            // A non-UUID subject/workspace has no grant scope; fail closed instead of widening.
            return false;
        }
    }

    public record RootCreateRequest(String path, String alias, String access) {}
    public record RootPatchRequest(String alias, Integer position, String access) {}

    private ResponseEntity<Map<String, Object>> toView(Workspace workspace, String userId,
            boolean includeRuntimeEnvValues) {
        return ResponseEntity.ok(toMap(workspace, workspaceService.ownerIdOf(workspace.getId()),
                userId, canSeeHostPaths(workspace), roleFor(workspace, userId),
                workspaceService.listRoots(workspace.getId().toString()), envPolicy,
                includeRuntimeEnvValues));
    }

    private String roleFor(Workspace workspace, String userId) {
        return workspaceService.resolveWorkspaceRole(workspace.getId().toString(), userId);
    }

    /**
     * task-859: {@code canSeeHostPaths} is supplied by the caller after an atom + resource decision
     * ({@link #canSeeHostPaths(Workspace)}); {@code ownerId} stays in the signature for the view's
     * {@code ownerId} field and is no longer a visibility input.
     */
    static Map<String, Object> toMap(Workspace workspace, String ownerId, String userId,
            boolean canSeeHostPaths, String workspaceRole, java.util.List<WorkspaceRoot> roots) {
        return toMap(workspace, ownerId, userId, canSeeHostPaths, workspaceRole, roots,
                new WorkspaceEnvPolicy(), false);
    }

    static Map<String, Object> toMap(Workspace workspace, String ownerId, String userId,
            boolean canSeeHostPaths, String workspaceRole, java.util.List<WorkspaceRoot> roots,
            WorkspaceEnvPolicy envPolicy, boolean includeRuntimeEnvValues) {
        return WorkspaceWireView.toMap(workspace, ownerId, userId, canSeeHostPaths, workspaceRole,
                roots, envPolicy, includeRuntimeEnvValues);
    }

    // task-859 supersedes the D51-06 "keep admin-or-owner, do not atomize" residue: host-path
    // visibility is now the MANAGE_WORKSPACE_RUNTIME atom on the workspace fs: resource, which the
    // default seeds populate with exactly the old population (instance ADMIN + workspace WS_OWNER).

    public record CreateWorkspaceRequest( // OK: 纯 DTO record，非 Spring 组件；两个构造器是 8 参/7 参向后兼容重载
            String name,
            String description,
            String profile,
            String image,
            String storageMode,
            String hostPath,
            List<Map<String, String>> roots,
            String executionMode,
            Boolean acknowledgeNoIsolation,
            WorkspaceEnvDeclaration runtimeEnv,
            String defaultRootPath) {
        /** D-1961 D1: absent means false. Name differs from the component: a record cannot override
         *  an accessor with a different return type ({@code Boolean} vs {@code boolean}). */
        public boolean isNoIsolationAcknowledged() {
            return Boolean.TRUE.equals(acknowledgeNoIsolation);
        }

        /** Back-compat for the pre-1664 acknowledgement call sites. */
        public CreateWorkspaceRequest(String name, String description, String profile, String image,
                String storageMode, String hostPath, List<Map<String, String>> roots,
                String executionMode, Boolean acknowledgeNoIsolation, WorkspaceEnvDeclaration runtimeEnv) {
            this(name, description, profile, image, storageMode, hostPath, roots, executionMode,
                    acknowledgeNoIsolation, runtimeEnv, null);
        }

        /** Back-compat for the pre-2088 10-arg call sites. */
        public CreateWorkspaceRequest(String name, String description, String profile, String image,
                String storageMode, String hostPath, List<Map<String, String>> roots,
                String executionMode, Boolean acknowledgeNoIsolation) {
            this(name, description, profile, image, storageMode, hostPath, roots, executionMode,
                    acknowledgeNoIsolation, null, null);
        }

        /** Back-compat for the pre-D-1961 8-arg call sites (no acknowledgement). */
        public CreateWorkspaceRequest(String name, String description, String profile, String image,
                String storageMode, String hostPath, List<Map<String, String>> roots, String executionMode) {
            this(name, description, profile, image, storageMode, hostPath, roots, executionMode,
                    null, null, null);
        }

        /** Back-compat for the pre-0639 7-arg call sites. */
        public CreateWorkspaceRequest(String name, String description, String profile,
                String image, String storageMode, String hostPath, String executionMode) {
            this(name, description, profile, image, storageMode, hostPath, null, executionMode,
                    null, null, null);
        }
    }
    public record UpdateWorkspaceRequest(String name, String description,
            WorkspaceEnvDeclaration runtimeEnv, String defaultWorkingRootId) {
        public UpdateWorkspaceRequest(String name, String description,
                WorkspaceEnvDeclaration runtimeEnv) {
            this(name, description, runtimeEnv, null);
        }
    }
}
