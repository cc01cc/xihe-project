package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalBindingAuthority;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentSpawnSessionReadService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/agents")
public class WorkspaceAgentController {
    private final AgentPrincipalService agentPrincipalService;
    private final AgentSpawnSessionReadService spawnSessionReadService;
    private final AgentPrincipalBindingAuthority bindingAuthority;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final AuditLogger auditLogger;
    public WorkspaceAgentController(AgentPrincipalService agentPrincipalService,
                                    AgentSpawnSessionReadService spawnSessionReadService,
                                    AgentPrincipalBindingAuthority bindingAuthority,
                                    ConfigService configService,
                                    ObjectMapper objectMapper,
                                    AuditLogger auditLogger) {
        this.agentPrincipalService = agentPrincipalService;
        this.spawnSessionReadService = spawnSessionReadService;
        this.bindingAuthority = bindingAuthority;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.auditLogger = auditLogger;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String workspaceId,
                                  @RequestParam(value = "includeBindable", required = false)
                                  Boolean includeBindable) {
        try {
            String actor = requireActor();
            UUID workspace = parseUuid(workspaceId);
            String defaultPrincipalId = trimToNull(configService.resolve(
                    "agent-config", "defaultAgentPrincipalId", UUID.fromString(actor), workspace));
            List<Map<String, Object>> views = agentPrincipalService.listWorkspaceAgents(
                    actor, workspace).stream()
                    .map(view -> toView(view, defaultPrincipalId)).toList();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("agents", views);
            if (Boolean.TRUE.equals(includeBindable)) {
                response.put("bindableCandidates", agentPrincipalService
                        .listBindableCandidates(actor, workspace).stream()
                        .map(this::toBindableCandidateView).toList());
            }
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{principalId}/default")
    public ResponseEntity<?> setDefault(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            AgentPrincipalBindingAuthority.Caller caller =
                    bindingAuthority.require(principalId, workspaceId);
            agentPrincipalService.requireActiveWorkspaceBinding(principalId, workspaceId);
            configService.putLayer("workspace", "agent-config",
                    Map.of("defaultAgentPrincipalId", principalId), caller.actorUserId(), null,
                    caller.workspaceId());
            auditLogger.record(null, "workspace-agent", "default_agent_set",
                    "principalId=" + principalId, workspaceId, caller.actorUserId());
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{principalId}/default")
    public ResponseEntity<?> clearDefault(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            AgentPrincipalBindingAuthority.Caller caller =
                    bindingAuthority.require(principalId, workspaceId);
            configService.deleteKey("workspace", "agent-config", "defaultAgentPrincipalId",
                    caller.actorUserId(), null, caller.workspaceId());
            auditLogger.record(null, "workspace-agent", "default_agent_cleared",
                    "principalId=" + principalId, workspaceId, caller.actorUserId());
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{principalId}/effective-cap")
    public ResponseEntity<?> effectiveCap(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            String actor = requireActor();
            AgentPrincipalService.EffectiveCapResult result =
                    agentPrincipalService.resolveCapWithSourceFor(actor, principalId, workspaceId);
            auditLogger.record(null, "workspace-agent", "effective_cap_read",
                    "principalId=" + principalId, workspaceId, actor);
            return ResponseEntity.ok(toEffectiveCapView(result));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{principalId}/spawn-sessions")
    public ResponseEntity<?> spawnSessions(@PathVariable String workspaceId,
                                           @PathVariable String principalId,
                                           @RequestParam(value = "depth", required = false) String depth,
                                           @RequestParam(value = "includeArchived", required = false)
                                           Boolean includeArchived,
                                           @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            AgentSpawnSessionReadService.Response result = spawnSessionReadService.read(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId),
                    depth, Boolean.TRUE.equals(includeArchived), limit);
            return ResponseEntity.ok(toSpawnSessionsView(result));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{principalId}")
    public ResponseEntity<?> update(@PathVariable String workspaceId, @PathVariable String principalId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        boolean hasPermissions = body != null && body.containsKey("permissions");
        if (body != null && (body.size() > 1
                || (hasPermissions && !(body.get("permissions") instanceof List<?>)))) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Body must be empty or contain only a permissions array");
        }
        JsonNode requestedPermissions = hasPermissions
                ? objectMapper.valueToTree(body.get("permissions"))
                : null;
        try {
            WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId),
                    requestedPermissions);
            return ResponseEntity.ok(Map.of(
                    "principalId", binding.getId().getPrincipalId(),
                    "workspaceId", binding.getId().getWorkspaceId(),
                    "permissions", toValue(binding.getPermissionsSnapshot()),
                    "capSource", binding.getCapSource()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{principalId}")
    public ResponseEntity<?> remove(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            boolean removed = agentPrincipalService.unbindWorkspace(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId));
            if (!removed) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND,
                        "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
            }
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    private Map<String, Object> toSpawnSessionsView(AgentSpawnSessionReadService.Response result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("workspaceId", result.workspaceId() == null ? null : result.workspaceId().toString());
        view.put("principalId", result.principalId() == null ? null : result.principalId().toString());
        view.put("depth", result.depth());
        view.put("includeArchived", result.includeArchived());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("all", result.counts().all());
        counts.put("direct", result.counts().direct());
        view.put("counts", counts);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (AgentSpawnSessionReadService.Row row : result.sessions()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.id().toString());
            item.put("parentSessionId",
                    row.parentSessionId() == null ? null : row.parentSessionId().toString());
            item.put("depth", row.depth());
            item.put("direct", row.direct());
            item.put("readable", row.readable());
            item.put("title", row.title());
            item.put("archived", row.archived());
            item.put("runStatus", row.runStatus());
            item.put("active", row.active());
            item.put("spawnedAt", row.spawnedAt() == null ? null : row.spawnedAt().toString());
            rows.add(item);
        }
        view.put("sessions", rows);
        view.put("truncated", result.truncated());
        view.put("limit", result.limit());
        return view;
    }
    private Map<String, Object> toEffectiveCapView(AgentPrincipalService.EffectiveCapResult result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("principalId", result.principalId().toString());
        view.put("workspaceId", result.workspaceId().toString());
        view.put("effectiveCap", JacksonNodeExit.toDocument(objectMapper, result.effectiveCap()));
        Map<String, Object> capSource = new LinkedHashMap<>();
        capSource.put("binding", result.bindingSource());
        view.put("capSource", capSource);
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("principalGrantIds", result.principalGrantIds().stream().map(UUID::toString).toList());
        provenance.put("bindingGrantIds", result.bindingGrantIds().stream().map(UUID::toString).toList());
        provenance.put("grantSources", new LinkedHashMap<>(result.grantSources()));
        view.put("provenance", provenance);
        view.put("defaultGrants", Map.of("readFace", List.of("workspace-member")));
        view.put("bound", result.bound());
        return view;
    }
    private Map<String, Object> toView(AgentPrincipalService.WorkspaceAgentView view,
                                       String defaultPrincipalId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", view.principalId());
        result.put("name", view.name());
        result.put("templateId", view.templateId());
        result.put("templateName", view.templateName());
        result.put("createdAt", view.createdAt().toString());
        result.put("origin", view.origin());
        result.put("permissionsSnapshot", toValue(view.permissions()));
        result.put("capSource", view.capSource());
        result.put("bound", view.bound());
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, view.hooks()));
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, view.contextPolicy()));
        result.put("disabled", view.disabled());
        result.put("isDefault", view.principalId().toString().equals(defaultPrincipalId));
        result.put("defaultModelProvider", view.defaultModelProvider());
        result.put("defaultModelName", view.defaultModelName());
        result.put("presetIds", view.roleIds());
        return result;
    }
    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
    private Map<String, Object> toBindableCandidateView(AgentPrincipalService.BindableCandidate candidate) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", candidate.principalId());
        result.put("name", candidate.name());
        result.put("origin", candidate.origin());
        result.put("disabled", candidate.disabled());
        result.put("bindable", candidate.bindable());
        result.put("unbindableReason", candidate.unbindableReason());
        return result;
    }
    private static List<Map<String, String>> toValue(JsonNode permissions) {
        List<Map<String, String>> result = new java.util.ArrayList<>();
        if (permissions != null && permissions.isArray()) {
            for (JsonNode permission : permissions) {
                Map<String, String> atom = new LinkedHashMap<>();
                atom.put("actionClass", permission.path("actionClass").asText());
                if (permission.has("resource")) {
                    atom.put("resource", permission.path("resource").asText());
                }
                result.add(atom);
            }
        }
        return result;
    }
    private String requireActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return actor;
    }
    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A valid UUID is required", e);
        }
    }
}
