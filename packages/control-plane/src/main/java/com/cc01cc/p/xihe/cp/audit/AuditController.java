package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0466 T1.2: the user-facing audit read surface.
 *
 * <pre>
 * GET /api/v1/audit/entries?sessionId&amp;workspaceId&amp;principalId&amp;type&amp;status&amp;page&amp;size
 * GET /api/v1/audit/entries/{type}/{id}
 * GET /api/v1/audit/entries/principals?from&amp;to&amp;limit
 * GET /api/v1/audit/entries/principals/{principalId}?from&amp;to
 * </pre>
 *
 * <p>Unified audit read model over the current domain owners. Scope is the TenantContext user plus optional
 * session/workspace/type/status filters; a wrong-owner detail id answers the same
 * 404 as a missing one.</p>
 *
 * <p>task-1238 (B5): the principal views are read-only aggregations of the same owner scope. There
 * is no role/instance-admin branch anywhere on this surface: the answer is decided by the owner
 * predicate in SQL, and a principal with no attributable activity for the caller is refused with a
 * single indistinguishable 403 (existence included) that is written to the audit sink.</p>
 *
 * <p>task-1261: those two routes no longer sit on bare {@code isAuthenticated()}. They declare the
 * atom they actually enforce ({@code action:read} — the same verb the SQL owner predicate is built
 * on) and gate on it, so the L2 route-coverage gate can see the decision and a caller without the
 * read face is refused before any aggregate query runs. The decision stays an atom, never a role
 * name.</p>
 */
@RestController
@RequestMapping("/api/v1/audit/entries")
public class AuditController {

    private static final Logger logger = LoggerFactory.getLogger(AuditController.class);

    private final AuditReadService auditReadService;
    private final WorkspaceService workspaceService;
    private final AuditLogger auditLogger;

    public AuditController(AuditReadService auditReadService, WorkspaceService workspaceService,
                           AuditLogger auditLogger) {
        this.auditReadService = auditReadService;
        this.workspaceService = workspaceService;
        this.auditLogger = auditLogger;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workspaceId,
            @RequestParam(required = false) String principalId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        try {
            String userId = requireUser();
            UUID session = optionalUuid(sessionId, "sessionId");
            UUID workspace = optionalUuid(workspaceId, "workspaceId");
            UUID principal = optionalUuid(principalId, "principalId");
            if (workspace != null) {
                // Cross-workspace negative: a workspace the caller cannot access is
                // answered like any other missing resource, not filtered away.
                workspaceService.requireAccessibleWorkspace(workspace.toString(), userId);
            }
            int safePage = Math.max(0, page);
            int safeSize = Math.max(1, Math.min(100, size));
            AuditReadService.AuditPage result = auditReadService.list(userId,
                    session == null ? null : session.toString(), workspace, principal,
                    blankToNull(type), blankToNull(status), safePage, safeSize);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("entries", result.entries().stream().map(AuditViews::toUserEntry).toList());
            body.put("page", result.page());
            body.put("size", result.size());
            body.put("totalElements", result.totalElements());
            body.put("totalPages", result.totalPages());
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            logger.warn("Audit list rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Audit list rejected: malformed scope value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{type}/{id}")
    public ResponseEntity<?> detail(@PathVariable String type, @PathVariable String id) {
        try {
            String userId = requireUser();
            AuditReadService.AuditDetail detail =
                    auditReadService.detail(type, uuid(id, "id"), userId);
            return ResponseEntity.ok(AuditViews.envelope(detail));
        } catch (CpApiException e) {
            logger.warn("Audit detail rejected: type={} code={}", type, e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Audit detail rejected: malformed owner scope value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    @PreAuthorize("@requesterAuthority.holdsActionAtom('read')")
    @GetMapping("/principals")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> principals(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            String userId = requireUser();
            return ResponseEntity.ok(AuditViews.principalEnvelope(auditReadService.principalSummary(
                    userId, null, instant(from, "from"), instant(to, "to"), limit)));
        } catch (CpApiException e) {
            logger.warn("Audit principal list rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Audit principal list rejected: malformed scope value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    @PreAuthorize("@requesterAuthority.holdsActionAtom('read')")
    @GetMapping("/principals/{principalId}")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> principalSummary(
            @PathVariable String principalId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        try {
            String userId = requireUser();
            return ResponseEntity.ok(AuditViews.principalEnvelope(
                    auditReadService.principalSummaryForCaller(userId,
                            uuid(principalId, "principalId"),
                            instant(from, "from"), instant(to, "to"))));
        } catch (CpApiException e) {
            if ("PRINCIPAL_NOT_VISIBLE".equals(e.getCode())) {
                recordPrincipalDenied(principalId);
            }
            logger.warn("Audit principal summary rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Audit principal summary rejected: malformed scope value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    /**
     * task-1238: a refused principal probe is an audit event like any other refused action. It uses
     * the existing {@link AuditLogger} sink (JSONL + bounded in-memory view) — no new write path, no
     * new table; the detail carries the principal id and the actor, never a row of data.
     */
    private void recordPrincipalDenied(String principalId) {
        auditLogger.record(null, "audit", "principal_summary_denied",
                "principalId=" + principalId + " actor=" + TenantContext.getUserId());
    }

    private String requireUser() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return userId;
    }

    private static UUID optionalUuid(String value, String name) {
        return blankToNull(value) == null ? null : uuid(value, name);
    }

    private static UUID uuid(String value, String name) {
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

    /** ISO-8601 instant query parameter; absent means "no bound" on that side of the window. */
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
