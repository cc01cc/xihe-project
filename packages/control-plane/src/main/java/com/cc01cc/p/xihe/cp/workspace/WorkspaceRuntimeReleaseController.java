package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceRuntimeReleaseService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WorkspaceRuntimeReleaseController {
    private final WorkspaceService workspaceService;
    private final WorkspaceRuntimeReleaseService releaseService;
    private final RequesterAuthority requesterAuthority;
    public WorkspaceRuntimeReleaseController(WorkspaceService workspaceService,
                                             WorkspaceRuntimeReleaseService releaseService,
                                             RequesterAuthority requesterAuthority) {
        this.workspaceService = workspaceService;
        this.releaseService = releaseService;
        this.requesterAuthority = requesterAuthority;
    }
    private UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalidUuid) {
            return null;
        }
    }
    @PostMapping("/api/v1/workspaces/{workspaceId}/runtime/release")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> release(
            @PathVariable String workspaceId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        String userId = authentication == null ? TenantContext.getUserId() : authentication.getName();
        boolean canUseRuntime = requesterAuthority.holdsActionAtom(
                parseUuid(userId), ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME, parseUuid(workspaceId));
        Workspace workspace = workspaceService.findActiveWorkspace(workspaceId).orElse(null);
        if (workspace == null || (!canUseRuntime && !workspaceService.isWorkspaceMember(workspaceId, userId))) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found");
        }
        try {
            WorkspaceRuntimeReleaseService.ReleaseOutcome outcome =
                    releaseService.release(workspaceId, userId, idempotencyKey);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.ACCEPTED;
            return ResponseEntity.status(status).body(outcome.operation());
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
}
