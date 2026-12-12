package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomLabels;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalBindingAuthority;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalPresetBindingService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/agent-principals/{principalId}/presets")
public class AgentPrincipalPresetBindingController {
    private static final Set<String> BIND_KEYS = Set.of("presetId");
    private final AgentPrincipalPresetBindingService bindingService;
    private final AgentPrincipalBindingAuthority authority;
    public AgentPrincipalPresetBindingController(AgentPrincipalPresetBindingService bindingService,
                                               AgentPrincipalBindingAuthority authority) {
        this.bindingService = bindingService;
        this.authority = authority;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String principalId,
                                  @RequestParam(required = false) String workspaceId,
                                  @RequestParam(required = false) String locale,
                                  @RequestHeader(value = "Accept-Language", required = false) String acceptLanguage) {
        try {
            AgentPrincipalBindingAuthority.Caller caller = authority.require(principalId, workspaceId);
            String resolvedLocale = resolveLocale(locale, acceptLanguage);
            List<Map<String, Object>> rows = bindingService.list(caller.principalId(), resolvedLocale)
                    .stream().map(AgentPrincipalPresetBindingController::toView).toList();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("items", rows);
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> bind(@PathVariable String principalId,
                                  @RequestParam(required = false) String workspaceId,
                                  @RequestParam(required = false) String locale,
                                  @RequestHeader(value = "Accept-Language", required = false) String acceptLanguage,
                                  @RequestBody(required = false) Map<String, Object> body) {
        try {
            AgentPrincipalBindingAuthority.Caller caller = authority.require(principalId, workspaceId);
            if (body == null || !BIND_KEYS.containsAll(body.keySet())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Body must contain only presetId");
            }
            UUID presetId = AgentPrincipalBindingAuthority.parseUuid(body.get("presetId"),
                    "presetId must be a UUID");
            UUID actor = caller.actorUuid();
            AgentPrincipalPresetBindingService.AgentRoleBindingView binding = bindingService.bind(
                    caller.principalId(), presetId, actor, caller.workspaceId(), caller.instanceTier(),
                    workspace -> authority.canManageWorkspace(actor, workspace),
                    resolveLocale(locale, acceptLanguage));
            return ResponseEntity.status(HttpStatus.CREATED).body(toView(binding));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{bindingId}")
    public ResponseEntity<?> unbind(@PathVariable String principalId,
                                    @PathVariable String bindingId,
                                    @RequestParam(required = false) String workspaceId) {
        try {
            AgentPrincipalBindingAuthority.Caller caller = authority.require(principalId, workspaceId);
            UUID actor = caller.actorUuid();
            bindingService.unbind(caller.principalId(),
                    AgentPrincipalBindingAuthority.parseUuid(bindingId, "A valid binding id is required"),
                    actor, caller.auditWorkspaceId(), caller.instanceTier(),
                    workspace -> authority.canManageWorkspace(actor, workspace));
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    private static String resolveLocale(String locale, String acceptLanguage) {
        return PermissionAtomLabels.normalize(locale != null ? locale : acceptLanguage);
    }
    private static Map<String, Object> toView(
            AgentPrincipalPresetBindingService.AgentRoleBindingView view) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("bindingId", view.bindingId());
        result.put("principalId", view.principalId());
        result.put("presetId", view.roleId());
        result.put("name", view.name());
        result.put("displayName", view.displayName());
        result.put("description", view.description());
        result.put("scopeType", view.scopeType());
        result.put("scopeId", view.scopeId());
        result.put("scopeName", view.scopeName());
        result.put("isSystem", view.isSeed());
        result.put("atomCount", view.atomCount());
        result.put("atoms", view.atoms());
        result.put("grantedBy", view.grantedBy());
        result.put("grantedAt", view.grantedAt() == null ? null : view.grantedAt().toString());
        return result;
    }
}
