package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentOwnerResolver;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.Map;

@RestController
public class AgentPrincipalController {
    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid UUID is required", e);
        }
    }
    private final AgentPrincipalService agentPrincipalService;
    private final AgentOwnerResolver agentOwnerResolver;
    private final ObjectMapper objectMapper;
    public AgentPrincipalController(AgentPrincipalService agentPrincipalService,
                                     AgentOwnerResolver agentOwnerResolver,
                                     ObjectMapper objectMapper) {
        this.agentPrincipalService = agentPrincipalService;
        this.agentOwnerResolver = agentOwnerResolver;
        this.objectMapper = objectMapper;
    }
    @GetMapping("/api/v1/agent-principals")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> list(@RequestParam(required = false) String workspaceId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            List<Map<String, Object>> principals = agentPrincipalService
                    .listPrincipals(actorUserId, workspaceId).stream()
                    .map(view -> AgentPrincipalWireView.principalView(view, objectMapper)).toList();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("principals", principals);
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @GetMapping("/api/v1/agent-principals/{principalId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> get(@PathVariable String principalId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            var view = agentPrincipalService.getPrincipal(actorUserId, parseUuid(principalId));
            return ResponseEntity.ok(AgentPrincipalWireView.principalView(view, objectMapper));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/api/v1/agent-principals/{principalId}/disable")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> disable(@PathVariable String principalId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            agentPrincipalService.disablePrincipal(actorUserId, parseUuid(principalId));
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/api/v1/agent-principals/{principalId}/enable")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> enable(@PathVariable String principalId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            agentPrincipalService.enablePrincipal(actorUserId, parseUuid(principalId));
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/api/v1/agent-principals/{principalId}/owner")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> transferOwner(@PathVariable String principalId,
                                           @RequestBody(required = false) Map<String, Object> body) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            UUID newOwnerId = AgentPrincipalWireBody.parseOwnerTransfer(body);
            agentOwnerResolver.transfer(parseUuid(actorUserId), parseUuid(principalId), newOwnerId);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PatchMapping("/api/v1/agent-principals/{principalId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> updateDocuments(@PathVariable String principalId,
                                             @RequestBody(required = false) Map<String, Object> body) {
        String actorUserId = TenantContext.getUserId();
        try {
            var patch = AgentPrincipalWireBody.parseDocuments(body, objectMapper);
            if (actorUserId == null || actorUserId.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                        "AUTHORIZATION_REQUIRED", "Authentication required");
            }
            UUID principalUuid = parseUuid(principalId);
            AgentPrincipalService.PrincipalSettings stored = agentPrincipalService
                    .applyPrincipalSettings(actorUserId, principalUuid, patch);
            return ResponseEntity.ok(AgentPrincipalWireView.documentsView(principalUuid, stored,
                    objectMapper));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/api/v1/agent-principals")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> create(@RequestBody(required = false) Map<String, Object> body) {
        try {
            AgentPrincipalWireBody.CreateBody parsed = AgentPrincipalWireBody.parseCreate(body, objectMapper);
            String actorUserId = TenantContext.getUserId();
            if (actorUserId == null || actorUserId.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                        "AUTHORIZATION_REQUIRED", "Authentication required");
            }
            AgentPrincipal principal = agentPrincipalService.createPrincipalFromTemplate(
                    actorUserId, parsed.name(), parsed.templateId(), parsed.defaultModelProvider(),
                    parsed.defaultModelName(), parsed.allowedModels(), parsed.hooks(), null, null,
                    parsed.presetIds());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(AgentPrincipalWireView.createView(principal, parsed.presetIds(), objectMapper));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
}
