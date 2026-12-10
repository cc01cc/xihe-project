package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * task-2182: the instance operation record read surface.
 *
 * <pre>
 * GET /api/v1/audit/instance?action&amp;resourceType&amp;from&amp;to&amp;page&amp;size
 * </pre>
 *
 * <p>This is deliberately a separate route from {@code /api/v1/audit/entries}: the latter stays the
 * session/MCP four-domain view ({@code v_audit_entries}) with its owner-scoped behavior unchanged,
 * while this route reads only explicitly instance-scoped {@code audit_logs} plus
 * {@code config_audit} at instance layer.</p>
 *
 * <p>Visibility is the capability atom {@code cap:instance:admin}, evaluated as an authority —
 * never a role-name branch and never {@code hasRole}. A caller without it is refused before any
 * query runs, with the same 403 for an empty or non-empty record (the record is instance-wide, so
 * there is no per-row existence to leak).</p>
 */
@RestController
@RequestMapping("/api/v1/audit/instance")
public class AuditInstanceController {

    private static final Logger logger = LoggerFactory.getLogger(AuditInstanceController.class);

    private final AuditInstanceReadService auditInstanceReadService;

    public AuditInstanceController(AuditInstanceReadService auditInstanceReadService) {
        this.auditInstanceReadService = auditInstanceReadService;
    }

    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @PolicyChecked(atom = "cap:instance:admin")
    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        try {
            int safePage = Math.max(0, page);
            int safeSize = Math.max(1, Math.min(100, size));
            AuditInstanceReadService.AuditInstancePage result =
                    auditInstanceReadService.list(blankToNull(action), blankToNull(resourceType),
                            instant(from, "from"), instant(to, "to"), safePage, safeSize);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("entries", result.entries());
            body.put("page", result.page());
            body.put("size", result.size());
            body.put("totalElements", result.totalElements());
            body.put("totalPages", result.totalPages());
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            logger.warn("Instance audit list rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Instance audit list rejected: malformed query value");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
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
