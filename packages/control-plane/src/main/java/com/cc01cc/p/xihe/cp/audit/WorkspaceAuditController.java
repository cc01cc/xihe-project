package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Workspace governance-log read surface.
 *
 * <pre>
 * GET /api/v1/workspaces/{workspaceId}/audit-logs?action&amp;actorId&amp;from&amp;to&amp;page&amp;size
 * </pre>
 *
 * <p>Access is the same active-workspace membership gate as every other workspace read
 * ({@link AuditWorkspaceAccess}); a non-member and a missing workspace both answer the same
 * {@code 404 WORKSPACE_NOT_FOUND}. The handler parses query values only after that gate, so a
 * non-member cannot use malformed-query errors as an existence oracle.</p>
 */
@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceAuditController {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceAuditController.class);

    private final WorkspaceAuditReadService auditReadService;
    private final AuditWorkspaceAccess workspaceAccess;

    public WorkspaceAuditController(WorkspaceAuditReadService auditReadService,
                                    AuditWorkspaceAccess workspaceAccess) {
        this.auditReadService = auditReadService;
        this.workspaceAccess = workspaceAccess;
    }

    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    @GetMapping("/{workspaceId}/audit-logs")
    public ResponseEntity<?> list(
            @PathVariable String workspaceId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        try {
            String userId = requireUser();
            workspaceAccess.requireAccessibleWorkspace(workspaceId, userId);

            int safePage = Math.max(0, page);
            int safeSize = Math.max(1, Math.min(100, size));
            WorkspaceAuditListResponse result = auditReadService.list(
                    UUID.fromString(workspaceId), blankToNull(action),
                    optionalUuid(actorId, "actorId"), instant(from, "from"), instant(to, "to"),
                    safePage, safeSize);
            return ResponseEntity.ok(result);
        } catch (CpApiException e) {
            logger.warn("Workspace audit list rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Workspace audit list rejected: malformed query value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    private static String requireUser() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return userId;
    }

    private static UUID optionalUuid(String value, String name) {
        if (blankToNull(value) == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    name + " must be a UUID");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Instant instant(String value, String name) {
        if (blankToNull(value) == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    name + " must be an ISO-8601 instant");
        }
    }
}
