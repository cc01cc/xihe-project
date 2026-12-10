package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.SessionConfigWriteGuard;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * task-1723 (D-1982): the session-level isolation switch.
 *
 * <p>Read uses the same session read predicate as the config face (owner or invited readable
 * human); write reuses {@link SessionConfigWriteGuard} so the owner / {@code
 * MANAGE_SESSION_CONFIG} rule is not duplicated. The switch changes only the <b>next</b> Run:
 * existing {@code chat_runs.permission_snapshot} rows are never touched.</p>
 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/isolation")
public class SessionIsolationController {

    private final SessionService sessionService;
    private final SessionConfigWriteGuard writeGuard;

    public SessionIsolationController(SessionService sessionService,
                                      SessionConfigWriteGuard writeGuard) {
        this.sessionService = sessionService;
        this.writeGuard = writeGuard;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> get(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            Session session = sessionService.requireReadable(sessionId, userId, workspaceId);
            return ResponseEntity.ok(view(session));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping
    public ResponseEntity<?> patch(@PathVariable String sessionId,
                                   @RequestBody(required = false) Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        Object raw = body == null ? null : body.get("isolation");
        if (!(raw instanceof String isolation) || isolation.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "isolation is required (scoped|workspace)");
        }
        String normalized = isolation.trim().toLowerCase(java.util.Locale.ROOT);
        if (!Session.ISOLATION_SCOPED.equals(normalized)
                && !Session.ISOLATION_WORKSPACE.equals(normalized)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "isolation must be scoped or workspace");
        }
        try {
            writeGuard.require(userId, workspaceId, sessionId);
            Session session = sessionService.updateIsolation(sessionId, normalized);
            return ResponseEntity.ok(view(session));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    private static Map<String, Object> view(Session session) {
        return Map.of(
                "sessionId", session.getId().toString(),
                "isolation", session.getIsolationMode() == null
                        ? Session.ISOLATION_WORKSPACE : session.getIsolationMode());
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
