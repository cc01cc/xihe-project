package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceMemberPermissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * task-1689: one member's new-session permission default.
 *
 * <p>This is a workspace-management face, not a runtime authorization endpoint. The service
 * validates that the configured atoms are a subset of the member's live base.</p>
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}"
        + "/permission-default")
public class WorkspaceMemberPermissionController {

    private final WorkspaceMemberPermissionService permissionService;

    public WorkspaceMemberPermissionController(
            WorkspaceMemberPermissionService permissionService) {
        this.permissionService = permissionService;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public WorkspaceMemberPermissionService.MemberPermissionView get(
            @PathVariable String workspaceId,
            @PathVariable String principalKind,
            @PathVariable String principalId) {
        return permissionService.get(workspaceId, principalKind, principalId,
                TenantContext.getUserId());
    }

    @PutMapping
    @PreAuthorize("isAuthenticated()")
    public WorkspaceMemberPermissionService.MemberPermissionView update(
            @PathVariable String workspaceId,
            @PathVariable String principalKind,
            @PathVariable String principalId,
            @Valid @RequestBody UpdateRequest request) {
        return permissionService.update(workspaceId, principalKind, principalId,
                request.atoms().stream()
                        .map(atom -> new WorkspaceMemberPermissionService.PermissionAtomInput(
                                atom.actionClass(), atom.resource()))
                        .toList(),
                TenantContext.getUserId());
    }

    @DeleteMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> clear(
            @PathVariable String workspaceId,
            @PathVariable String principalKind,
            @PathVariable String principalId) {
        permissionService.clear(workspaceId, principalKind, principalId,
                TenantContext.getUserId());
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }

    public record UpdateRequest(@NotNull List<AtomInput> atoms) {
    }

    public record AtomInput(String actionClass, String resource) {
    }
}
