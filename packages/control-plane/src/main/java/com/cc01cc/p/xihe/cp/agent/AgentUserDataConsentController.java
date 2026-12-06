package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import tools.jackson.databind.JsonNode;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;

@RestController
public class AgentUserDataConsentController {

    private static final Set<String> REQUEST_FIELDS =
            Set.of("resourceType", "resourceId", "expiresAt");

    private final AgentUserDataConsentService service;

    public AgentUserDataConsentController(AgentUserDataConsentService service) {
        this.service = service;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/agent-principals/{principalId}/user-data-consents")
    public ResponseEntity<AgentUserDataConsentService.ConsentList> list(
            @PathVariable UUID principalId) {
        return ResponseEntity.ok(service.list(callerId(), principalId));
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/agent-principals/{principalId}/user-data-consents")
    public ResponseEntity<AgentUserDataConsentService.ConsentView> grant(
            @PathVariable UUID principalId,
            @RequestBody JsonNode body) {
        return ResponseEntity.ok(service.grant(callerId(), principalId, parseRequest(body)));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/v1/agent-principals/{principalId}/user-data-consents/{consentId}")
    public ResponseEntity<Void> revoke(@PathVariable UUID principalId,
                                       @PathVariable UUID consentId) {
        service.revoke(callerId(), principalId, consentId);
        return ResponseEntity.noContent().build();
    }

    private static UUID callerId() {
        if (AgentRunTokenAuthentication.contextOf(
                SecurityContextHolder.getContext().getAuthentication()).isPresent()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "HUMAN_CONSENT_REQUIRED",
                    "Only an authenticated human may manage user-data consent");
        }
        try {
            return UUID.fromString(TenantContext.getUserId());
        } catch (RuntimeException missingOrInvalidPrincipal) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
    }

    private static AgentUserDataConsentService.ConsentRequest parseRequest(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalidRequest();
        }
        Iterator<String> fields = body.propertyNames().iterator();
        while (fields.hasNext()) {
            if (!REQUEST_FIELDS.contains(fields.next())) {
                throw invalidRequest();
            }
        }
        JsonNode resourceType = body.get("resourceType");
        JsonNode resourceId = body.get("resourceId");
        JsonNode expiresAt = body.get("expiresAt");
        if (resourceType == null || !resourceType.isTextual()
                || resourceId == null || !resourceId.isTextual()
                || expiresAt == null || !expiresAt.isTextual()) {
            throw invalidRequest();
        }
        try {
            return new AgentUserDataConsentService.ConsentRequest(
                    resourceType.asText(), resourceId.asText(), Instant.parse(expiresAt.asText()));
        } catch (RuntimeException invalidTimestamp) {
            throw invalidRequest();
        }
    }

    private static CpApiException invalidRequest() {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "The request must contain only resourceType, resourceId and expiresAt");
    }
}
