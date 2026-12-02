package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final WorkspaceService workspaces;
    private final InstanceMcpMaterializationService materialization;
    private final ObjectMapper json;
    private final String runtimeUrl;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public McpCatalogStartupVerifier(WorkspaceService workspaces,
            InstanceMcpMaterializationService materialization, ObjectMapper json,
            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
            @Value("${cp.agent-api-token:dev-token-not-secure}") String token) {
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
        materialization.synchronize(workspaceId);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId
                            + "/mcp/stdio/" + serverName))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(90))
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}"))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = json.readTree(response.body());
            if (response.statusCode() / 100 != 2 || body == null || body.has("error")
                    || !body.path("result").path("tools").isArray()
                    || body.path("result").path("tools").isEmpty()) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                        "MCP startup or tools/list failed (HTTP " + response.statusCode() + ").");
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

    public boolean stop(String workspaceId, String serverName) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId
                            + "/mcp/servers/" + serverName))
                    .header("Authorization", "Bearer " + token)
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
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
