package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cross-session pending-approval indicator.
 *
 * <p>Counts only — never tool arguments or approval details. Visible scope is resolved from the
 * authenticated identity: the caller's own userId + workspaceId. Approval state contract:
 * {@code spec/security/approval.md}.</p>
 */
@RestController
@RequestMapping("/api/v1/approvals")
public class PendingApprovalsController {

    private final ApprovalService approvalService;

    public PendingApprovalsController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/pending")
    public ResponseEntity<?> pending() {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        return ResponseEntity.ok(approvalService.pendingSummaries(userId, workspaceId));
    }
}
