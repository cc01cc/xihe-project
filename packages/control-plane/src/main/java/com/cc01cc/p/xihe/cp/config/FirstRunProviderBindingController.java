package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * task-1727: one authenticated call after the wizard's provider verification. The UI never lists or
 * writes Agent principals itself; the service owns the owner check and the seeded-subject filter.
 */
@RestController
@RequestMapping("/api/v1/bootstrap/first-run-provider")
public class FirstRunProviderBindingController {

    private final FirstRunProviderBindingService service;

    public FirstRunProviderBindingController(FirstRunProviderBindingService service) {
        this.service = service;
    }

    @PostMapping("/bind-agents")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> bindAgents(@RequestBody(required = false) Map<String, Object> body) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        if (body == null || body.size() != 1
                || !(body.get("providerId") instanceof String providerId)
                || providerId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Body must contain only providerId");
        }
        try {
            int updated = service.bindSeededAgents(actorUserId, providerId);
            return ResponseEntity.ok(Map.of("updated", updated, "providerId", providerId));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }
}
