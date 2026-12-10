package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * task-1504 (tool-and-mcp-design §7): workspace-level MCP scope.
 *
 * <ul>
 *   <li>{@code GET/PUT /api/v1/workspaces/{workspaceId}/mcp-settings} — the close-list, gated by the
 *       {@code workspace:admin} capability atom (the {@code WS_OWNER} atom set contains it).</li>
 *   <li>{@code GET /api/v1/workspaces/{workspaceId}/mcp-effective} — members read the effective
 *       list; a non-member sees the same {@code 404 WORKSPACE_NOT_FOUND} as other member reads.</li>
 * </ul>
 *
 * <p>The controller forwards identity only; authorization and projection live in
 * {@link WorkspaceMcpScopeService} and {@link WorkspaceService}.</p>
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
public class WorkspaceMcpScopeController {

    private final WorkspaceMcpScopeService scope;
    private final WorkspaceService workspaces;
    private final AuthzContext authzContext;

    public WorkspaceMcpScopeController(WorkspaceMcpScopeService scope,
                                       WorkspaceService workspaces,
                                       AuthzContext authzContext) {
        this.scope = scope;
        this.workspaces = workspaces;
        this.authzContext = authzContext;
    }

    @GetMapping("/mcp-settings")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> getSettings(@PathVariable String workspaceId) {
        try {
            requireWorkspaceAdmin(workspaceId);
            return ResponseEntity.ok(scope.settings(workspaceId));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PutMapping("/mcp-settings")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> putSettings(@PathVariable String workspaceId,
                                         @RequestBody(required = false)
                                         WorkspaceMcpScopeService.UpdateRequest request) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return unauthorized();
        }
        try {
            requireWorkspaceAdmin(workspaceId);
            return ResponseEntity.ok(scope.replaceSettings(actorUserId, workspaceId, request));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @GetMapping("/mcp-effective")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> effective(@PathVariable String workspaceId) {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            return unauthorized();
        }
        try {
            workspaces.requireAccessibleWorkspace(workspaceId, userId);
            return ResponseEntity.ok(scope.effective(workspaceId));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    private void requireWorkspaceAdmin(String workspaceId) {
        if (!authzContext.canWorkspaceAdmin(workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                    "Only the workspace owner or a workspace admin can manage MCP settings");
        }
    }

    private static ResponseEntity<?> unauthorized() {
        return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                "AUTHORIZATION_REQUIRED", "Authentication required");
    }

    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
