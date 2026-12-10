package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.RuntimeInboundAuth;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Service
public class McpCatalogStartupVerifier {
    private static final String PLAYWRIGHT_NAVIGATE_PROBE =
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"browser_navigate\","
                    + "\"arguments\":{\"url\":\"https://example.com/\"}}}";
    private final WorkspaceService workspaces;
    private final InstanceMcpMaterializationService materialization;
    private final ObjectMapper json;
    private final String runtimeUrl;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public McpCatalogStartupVerifier(WorkspaceService workspaces,
            InstanceMcpMaterializationService materialization, ObjectMapper json,
            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
            @Value("${cp.runtime-inbound-token:}") String token) {
        this.workspaces = workspaces;
        this.materialization = materialization;
        this.json = json;
        this.runtimeUrl = runtimeUrl;
        this.token = token;
    }

    public String workspaceFor(String actorUserId) {
        return workspaces.findCurrentWorkspace(actorUserId)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "MCP_STARTUP_WORKSPACE_REQUIRED",
                        "A workspace is required to verify the MCP server."))
                .getId().toString();
    }

    public void verify(String workspaceId, String serverName) {
        verify(workspaceId, serverName, null);
    }

    /**
     * @param probeTool catalog id whose safe probe action may run after tools/list; null
     *                  keeps the verification read-only (tools/list only).
     */
    public void verify(String workspaceId, String serverName, String probeTool) {
        materialization.synchronize(workspaceId);
        try {
            JsonNode list = post(workspaceId, serverName,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
            if (!list.path("result").path("tools").isArray()
                    || list.path("result").path("tools").isEmpty()) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                        "MCP startup or tools/list failed.");
            }
            if ("playwright".equals(probeTool) && hasTool(list, "browser_navigate")) {
                JsonNode call = post(workspaceId, serverName, PLAYWRIGHT_NAVIGATE_PROBE);
                if (call.has("error") || call.path("result").path("isError").asBoolean(false)) {
                    throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                            "MCP startup probe tools/call failed.");
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                    "MCP startup was interrupted.", interrupted);
        } catch (CpApiException error) {
            throw error;
        } catch (Exception error) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                    "MCP startup or tools/list failed: " + error.getClass().getSimpleName(), error);
        }
    }

    private JsonNode post(String workspaceId, String serverName, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId
                        + "/mcp/stdio/" + serverName))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(90))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        RuntimeInboundAuth.apply(builder, token);
        HttpRequest request = builder.build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode parsed;
        try {
            parsed = json.readTree(response.body());
        } catch (Exception invalidJson) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                    "MCP startup request failed (HTTP " + response.statusCode()
                            + "); response body was not JSON.");
        }
        if (response.statusCode() / 100 != 2 || parsed == null || parsed.has("error")) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                    "MCP startup request failed (HTTP " + response.statusCode() + ").");
        }
        return parsed;
    }

    private static boolean hasTool(JsonNode body, String name) {
        for (JsonNode tool : body.path("result").path("tools")) {
            if (name.equals(tool.path("name").asText())) {
                return true;
            }
        }
        return false;
    }

    public boolean stop(String workspaceId, String serverName) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId
                            + "/mcp/servers/" + serverName))
                    .timeout(Duration.ofSeconds(10)).DELETE();
            RuntimeInboundAuth.apply(builder, token);
            HttpRequest request = builder.build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return status / 100 == 2;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception error) {
            return false;
        }
    }

    public void refreshProjection(String workspaceId) {
        materialization.synchronize(workspaceId);
    }
}
