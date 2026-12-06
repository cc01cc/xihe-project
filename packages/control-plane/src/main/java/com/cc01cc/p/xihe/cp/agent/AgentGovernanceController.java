package com.cc01cc.p.xihe.cp.agent;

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

@RestController
@RequestMapping("/api/v1/agent-principals/{principalId}")
public class AgentGovernanceController {

    private final AgentGovernanceService governance;

    public AgentGovernanceController(AgentGovernanceService governance) {
        this.governance = governance;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/governance")
    public ResponseEntity<?> get(@PathVariable String principalId,
                                 @RequestParam("workspaceId") String workspaceId) {
        try {
            return ResponseEntity.ok(governance.read(actorId(), parseUuid(workspaceId),
                    parseUuid(principalId)));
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

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid UUID is required", invalid);
        }
    }
}
