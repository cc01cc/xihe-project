package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * task-1912: the read and revert face of applied guard-surface narrowings.
 *
 * <p>Read routes are workspace-scoped (the same {@code requireAccessibleWorkspace} rule every
 * other workspace read uses). Revert is an explicit product action with the same workspace access
 * gate; the durable audit row records the actor and the reason. This route is deliberately added
 * to {@code RouteContractParityTest.KNOWN_GAPS} until {@code task-2009} merges it into the
 * OpenAPI contract — the same pattern the other new routes in this MVP use.</p>
 */
@RestController
public class GuardSurfaceApplyController {

    private final GuardSurfaceApplyService applies;

    public GuardSurfaceApplyController(GuardSurfaceApplyService applies) {
        this.applies = applies;
    }

    @GetMapping("/api/v1/workspaces/{workspaceId}/guards/applications")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AGENT_GOVERNANCE_READ")
    public ResponseEntity<?> list(
            @PathVariable String workspaceId,
            @RequestParam(name = "runId", required = false) String runId,
            @RequestParam(name = "limit", required = false, defaultValue = "50") int limit) {
        try {
            UUID workspace = uuid(workspaceId, "workspaceId");
            UUID caller = caller();
            if (runId != null && !runId.isBlank()) {
                return ResponseEntity.ok(Map.of("applications", applies
                        .appliedForRun(workspace, uuid(runId, "runId"), caller, limit).stream()
                        .map(GuardSurfaceApplyService.ApplicationView::of).toList()));
            }
            return ResponseEntity.ok(Map.of("applications",
                    applies.appliedForWorkspace(workspace, caller, limit).stream()
                            .map(GuardSurfaceApplyService.ApplicationView::of).toList()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PostMapping("/api/v1/workspaces/{workspaceId}/guards/applications/{id}/revert")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AGENT_CONFIGURE")
    public ResponseEntity<?> revert(@PathVariable String workspaceId, @PathVariable String id,
                                    @RequestBody(required = false) Map<String, Object> request) {
        try {
            String reason = request == null || request.get("reason") == null
                    ? null : String.valueOf(request.get("reason"));
            GuardSurfaceApplyService.Reverted reverted = applies.revert(
                    uuid(workspaceId, "workspaceId"), uuid(id, "id"), caller(), reason);
            return ResponseEntity.ok(Map.of(
                    "application", GuardSurfaceApplyService.ApplicationView.of(reverted.record()),
                    "auditId", reverted.auditId()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private static UUID caller() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Authentication context is required");
        }
        return uuid(userId, "userId");
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID");
        }
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException error) {
        return error.getRequestId() == null
                ? ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage())
                : ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage(), error.getRequestId());
    }
}
