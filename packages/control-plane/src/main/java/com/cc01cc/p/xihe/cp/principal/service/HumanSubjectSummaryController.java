package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Human-side subject detail read face; every row is workspace-scoped. */
@RestController
@RequestMapping("/api/v1/members/{userId}")
public class HumanSubjectSummaryController {

    private final HumanSubjectSummaryService service;

    public HumanSubjectSummaryController(HumanSubjectSummaryService service) {
        this.service = service;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/subject-summary")
    public ResponseEntity<?> get(@PathVariable String userId,
                                 @RequestParam("workspaceId") String workspaceId) {
        try {
            return ResponseEntity.ok(service.read(actorId(), parseUuid(workspaceId, "workspaceId"),
                    parseUuid(userId, "userId")));
        } catch (CpApiException exception) {
            return ProblemDetailsHandler.problemResponse(exception.getStatus(),
                    exception.getCode(), exception.getMessage());
        }
    }

    private static UUID actorId() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID", invalid);
        }
    }
}
