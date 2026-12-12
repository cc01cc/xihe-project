package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.runtime.RuntimeMcpSessionClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class McpSessionStatusController {
    private final WorkspaceService workspaceService;
    private final RuntimeMcpSessionClient runtimeMcpSessionClient;
    private final ObjectMapper objectMapper;
    public McpSessionStatusController(WorkspaceService workspaceService,
                                      RuntimeMcpSessionClient runtimeMcpSessionClient,
                                      ObjectMapper objectMapper) {
        this.workspaceService = workspaceService;
        this.runtimeMcpSessionClient = runtimeMcpSessionClient;
        this.objectMapper = objectMapper;
    }
    private static final Map<String, HttpStatus> RUNTIME_ERROR_STATUS = Map.of(
            "WORKSPACE_NOT_FOUND", HttpStatus.NOT_FOUND,
            "WORKSPACE_DESTROYING", HttpStatus.CONFLICT,
            "WORKSPACE_BUSY", HttpStatus.CONFLICT,
            "WORKSPACE_MATERIALIZATION_FAILED", HttpStatus.SERVICE_UNAVAILABLE);
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/mcp/servers")
    public ResponseEntity<?> mcpServers(@PathVariable String workspaceId) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("Authentication context is required");
        }
        try {
            workspaceService.requireAccessibleWorkspace(workspaceId, userId);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        RuntimeMcpSessionClient.Result result = runtimeMcpSessionClient.fetchServers(workspaceId);
        if (result.unreachable()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_GATEWAY, "RUNTIME_UNAVAILABLE", "Runtime MCP session query failed");
        }
        JsonNode root = readJson(result.body());
        if (result.status() / 100 != 2) {
            return errorResponse(result.status(), root);
        }
        if (root == null || !root.path("servers").isArray()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_GATEWAY, "RUNTIME_UNAVAILABLE", "Runtime MCP session query failed");
        }
        return ResponseEntity.ok(mapServers(root));
    }
    private ResponseEntity<Map<String, Object>> errorResponse(int status, JsonNode root) {
        String code = root == null ? null : root.path("code").asText(null);
        HttpStatus mapped = code == null ? null : RUNTIME_ERROR_STATUS.get(code);
        if (mapped == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_GATEWAY, "RUNTIME_UNAVAILABLE", "Runtime MCP session query failed");
        }
        return ProblemDetailsHandler.problemResponse(mapped, code, null);
    }
    Map<String, Object> mapServers(JsonNode root) {
        List<Map<String, Object>> servers = new ArrayList<>();
        for (JsonNode server : root.path("servers")) {
            Map<String, Object> mapped = new LinkedHashMap<>();
            mapped.put("serverId", server.path("server_id").asText(""));
            mapped.put("state", server.path("state").asText(""));
            mapped.put("attempt", server.path("attempt").asInt(0));
            JsonNode lastError = server.path("last_error");
            mapped.put("lastError", lastError.isMissingNode() || lastError.isNull()
                    ? null : lastError.asText());
            mapped.put("sinceMs", server.path("since_ms").asLong(0));
            mapped.put("epoch", server.path("epoch").asLong(0));
            servers.add(mapped);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("servers", servers);
        body.put("count", servers.size());
        body.put("executionMode", root.path("executionMode").asText(""));
        if (root.path("hostLane").isObject()) {
            body.put("hostLane", objectMapper.convertValue(root.get("hostLane"), Map.class));
        }
        return body;
    }
    private JsonNode readJson(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }
}
