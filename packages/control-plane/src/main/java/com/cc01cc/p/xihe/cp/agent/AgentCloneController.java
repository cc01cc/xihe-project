package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.agent.model.AgentCloneRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentSaveAsTemplateRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.service.AgentCloneService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** task-1914: clone and save-as-template are Agent-adjacent entry points, not template CRUD. */
@RestController
public class AgentCloneController {

    private final AgentCloneService clones;
    private final ObjectMapper objectMapper;

    public AgentCloneController(AgentCloneService clones, ObjectMapper objectMapper) {
        this.clones = clones;
        this.objectMapper = objectMapper;
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/agent-principals/{principalId}/clone")
    public ResponseEntity<?> clone(@PathVariable String principalId,
                                   @RequestBody AgentCloneRequest request) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            UUID principalUuid = UUID.fromString(principalId);
            if (AgentCloneRequest.MODE_TEMPLATE.equals(request.mode())) {
                return ResponseEntity.status(HttpStatus.CREATED)
                        .body(clones.cloneAsTemplate(actorUserId, principalUuid, request));
            }
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(AgentPrincipalWireView.createView(
                            clones.cloneRuntime(actorUserId, principalUuid, request),
                            request.presetIds(), objectMapper));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "A valid principal UUID is required");
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/agent-principals/{principalId}/save-as-template")
    public ResponseEntity<?> saveAsTemplate(@PathVariable String principalId,
                                            @RequestBody AgentSaveAsTemplateRequest request) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(
                    clones.cloneAsTemplate(actorUserId, UUID.fromString(principalId),
                            new AgentCloneRequest(request.name(), AgentCloneRequest.MODE_TEMPLATE, null)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "A valid principal UUID is required");
        }
    }
}
