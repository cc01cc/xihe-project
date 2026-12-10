package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.mcp.proxy.ToolCatalogMetadata;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * task-1857: descriptor read/write faces for the three configuration layers.
 *
 * <p>These routes are not a "unified tool config center". Each descriptor declares its own
 * parameter schema; the JSON body carries typed values and, at instance/workspace level, the
 * narrower bounds. Session writes accept values only.</p>
 */
@RestController
public class ToolDescriptorController {

    private final ToolDescriptorService service;
    private final ObjectMapper json;

    public ToolDescriptorController(ToolDescriptorService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/instance/tools")
    public ResponseEntity<?> listInstance(@RequestParam(required = false) String workspaceId,
                                          @RequestParam(required = false) String sessionId) {
        return ok(service.list(TenantContext.getUserId(), workspaceId, sessionId));
    }

    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @PutMapping("/api/v1/instance/tools/{toolId}")
    public ResponseEntity<?> putInstance(@PathVariable String toolId, @RequestBody Map<String, Object> body) {
        return write(ToolDescriptorService.LAYER_INSTANCE, toolId, null, null, body);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/tools")
    public ResponseEntity<?> listWorkspace(@PathVariable String workspaceId,
                                           @RequestParam(required = false) String sessionId) {
        try {
            return ok(service.list(TenantContext.getUserId(), workspaceId, sessionId));
        } catch (CpApiException e) {
            return problem(e);
        } catch (ToolDescriptorModel.ValidationException e) {
            return ProblemDetailsHandler.problemResponse(
                    org.springframework.http.HttpStatus.BAD_REQUEST, e.code(), e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/workspaces/{workspaceId}/tools/{toolId}")
    public ResponseEntity<?> putWorkspace(@PathVariable String workspaceId,
                                          @PathVariable String toolId,
                                          @RequestBody Map<String, Object> body) {
        return write(ToolDescriptorService.LAYER_WORKSPACE, toolId, workspaceId, null, body);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/sessions/{sessionId}/tools")
    public ResponseEntity<?> listSession(@PathVariable String sessionId) {
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            return ok(service.list(TenantContext.getUserId(), workspaceId, sessionId));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/sessions/{sessionId}/tools/{toolId}")
    public ResponseEntity<?> putSession(@PathVariable String sessionId,
                                        @PathVariable String toolId,
                                        @RequestBody Map<String, Object> body) {
        String workspaceId = TenantContext.getWorkspaceId();
        return write(ToolDescriptorService.LAYER_SESSION, toolId, workspaceId, sessionId, body);
    }

    private ResponseEntity<?> write(String layer, String toolId, String workspaceId,
                                    String sessionId, Map<String, Object> body) {
        try {
            JsonNode values = body == null ? json.createObjectNode() : json.valueToTree(body.get("values"));
            JsonNode bounds = body == null ? json.createObjectNode() : json.valueToTree(body.get("bounds"));
            ToolDescriptorModel.ResolvedTool resolved = service.write(
                    layer, toolId, workspaceId, sessionId == null
                            ? stringValue(body, "sessionId") : sessionId, values, bounds);
            return ok(resolved);
        } catch (CpApiException e) {
            return problem(e);
        } catch (ToolDescriptorModel.ValidationException e) {
            return ProblemDetailsHandler.problemResponse(
                    org.springframework.http.HttpStatus.BAD_REQUEST, e.code(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    private ResponseEntity<?> ok(ToolDescriptorModel.ResolvedTool resolved) {
        return ResponseEntity.ok(view(resolved));
    }

    private ResponseEntity<?> ok(List<ToolDescriptorModel.ResolvedTool> resolved) {
        return ResponseEntity.ok(resolved.stream().map(this::view).toList());
    }

    Map<String, Object> view(ToolDescriptorModel.ResolvedTool resolved) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", resolved.descriptor().id());
        result.put("displayName", resolved.descriptor().displayName());
        result.put("description", resolved.descriptor().description());
        result.put("source", resolved.descriptor().source());
        putCatalog(result, resolved.descriptor());
        result.put("parameterSchema", resolved.descriptor().parameterSchema());
        result.put("instanceDefaults", resolved.descriptor().instanceDefaults());
        result.put("hardBounds", resolved.descriptor().hardBounds());
        result.put("configurableLevels", resolved.descriptor().configurableLevels());
        result.put("capabilityAtom", resolved.descriptor().capabilityAtom());
        result.put("enabled", resolved.descriptor().enabled());
        result.put("revision", resolved.descriptor().revision());
        result.put("layers", resolved.layers());
        result.put("effectiveValues", resolved.effectiveValues());
        return result;
    }

    /**
     * task-2234: the resource page reads the same catalog fields that {@code tools/list}
     * publishes. Built-in Runtime descriptors come from the {@code __system__} server; a live MCP
     * alias has no server id on this descriptor row, so its issued prefix is the namespace name.
     */
    static Map<String, Object> catalogView(ToolDescriptorModel.DescriptorView descriptor) {
        String description = descriptor.description();
        String serverId = ToolDescriptorRegistry.SOURCE_RUNTIME.equals(descriptor.source())
                ? "__system__" : "__descriptor_mcp__:" + mcpServerNamespace(descriptor.id());
        Map<String, Object> catalog = ToolCatalogMetadata.catalog(
                descriptor.id(), serverId, description);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("namespace", catalog.get("namespace"));
        view.put("loading", catalog.get("loading"));
        view.put("alwaysLoad", catalog.get("alwaysLoad"));
        Object risk = catalog.get("risk");
        view.put("risk", risk == null ? "high" : risk);
        view.put("displayNameI18n", catalog.get("displayName"));
        view.put("descriptionI18n", catalog.get("description"));
        return view;
    }

    private static void putCatalog(Map<String, Object> result,
                                   ToolDescriptorModel.DescriptorView descriptor) {
        result.putAll(catalogView(descriptor));
    }

    private static String mcpServerNamespace(String toolId) {
        int separator = toolId.indexOf("__");
        return separator > 0 ? toolId.substring(0, separator) : toolId;
    }

    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }

    private static String stringValue(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
