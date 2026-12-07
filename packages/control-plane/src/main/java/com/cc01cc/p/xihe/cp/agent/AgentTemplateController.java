package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateCreateRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateUpdateRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.service.AgentTemplateCrudService;
import com.cc01cc.p.xihe.cp.service.AgentTemplateReadService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/agent-templates")
public class AgentTemplateController {

    private static final Set<String> LAYERS = Set.of("instance", "user", "workspace-default", "workspace");

    private final AgentTemplateService agentTemplateService;
    private final AgentTemplateCrudService templateCrud;
    private final AgentTemplateReadService templateRead;
    private final ObjectMapper objectMapper;

    public AgentTemplateController(AgentTemplateService agentTemplateService,
                                   AgentTemplateCrudService templateCrud,
                                   AgentTemplateReadService templateRead,
                                   ObjectMapper objectMapper) {
        this.agentTemplateService = agentTemplateService;
        this.templateCrud = templateCrud;
        this.templateRead = templateRead;
        this.objectMapper = objectMapper;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@RequestParam(value = "layer", required = false) String layer,
                                  @RequestParam(value = "workspaceId", required = false) String workspaceId) {
        if (layer == null || !LAYERS.contains(layer)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "layer must be one of instance, user, workspace");
        }
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        String resolvedWorkspaceId = workspaceId == null || workspaceId.isBlank() ? null : workspaceId;
        TenantContext.requireWorkspaceMatches(resolvedWorkspaceId);
        if ("workspace".equals(layer) && resolvedWorkspaceId == null) {
            resolvedWorkspaceId = TenantContext.getWorkspaceId();
        }
        UUID workspaceUuid = null;
        if (resolvedWorkspaceId != null) {
            try {
                workspaceUuid = UUID.fromString(resolvedWorkspaceId);
            } catch (IllegalArgumentException e) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "workspaceId must be a valid UUID");
            }
        }
        try {
            AgentTemplateService.TemplateListView view = agentTemplateService.listForCaller(
                    actorUserId, layer, "workspace".equals(layer) ? workspaceUuid : null);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("layer", view.layer());
            body.put("workspaceId", view.workspaceId() == null ? null : view.workspaceId().toString());
            body.put("templates", objectMapper.convertValue(view.templates(), List.class));
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-1926: version history of one template. Reads only; the previous versions stay visible
     * after {@code bump-version}, so a caller can compare what changed and when.
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{templateId}/versions")
    public ResponseEntity<?> versions(@PathVariable String templateId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateRead.versionHistory(actorUserId, parseUuid(templateId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    /** task-1926: principals that reference this template (ids + count, no principal content). */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{templateId}/references")
    public ResponseEntity<?> references(@PathVariable String templateId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateRead.references(actorUserId, parseUuid(templateId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{templateId}")
    public ResponseEntity<?> get(@PathVariable String templateId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateCrud.getForCaller(actorUserId, parseUuid(templateId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    /** task-1914: create one template row; the scope is authorised server-side. */
    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> create(@RequestBody AgentTemplateCreateRequest request) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(templateCrud.create(actorUserId, request));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    /** task-1914: field-wise edit; scope and preset stay immutable. */
    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{templateId}")
    public ResponseEntity<?> update(@PathVariable String templateId,
                                    @RequestBody AgentTemplateUpdateRequest request) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateCrud.update(
                    actorUserId, parseUuid(templateId), request));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    /** task-1914: new registered version; the previous active row is archived, not rewritten. */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{templateId}/bump-version")
    public ResponseEntity<?> bumpVersion(@PathVariable String templateId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateCrud.bumpVersion(actorUserId, parseUuid(templateId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    /** task-1914: archive is the terminal template action; no hard delete exists. */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{templateId}/archive")
    public ResponseEntity<?> archive(@PathVariable String templateId) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(templateCrud.archive(actorUserId, parseUuid(templateId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (com.cc01cc.p.xihe.cp.config.ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
        }
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid UUID is required", e);
        }
    }
}
