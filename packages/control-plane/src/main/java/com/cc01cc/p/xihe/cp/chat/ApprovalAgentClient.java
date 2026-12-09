package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class ApprovalAgentClient {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private final ObjectMapper objectMapper;
    private final String agentBaseUrl;
    private final String agentApiToken;
    /** task-2185: the decision relay must never pin a caller thread for the old 10s budget. */
    private final Duration respondTimeout;

    public ApprovalAgentClient(
            ObjectMapper objectMapper,
            @Value("${cp.agent-base-url:http://localhost:12632}") String agentBaseUrl,
            @Value("${cp.agent-api-token:dev-token-not-secure}") String agentApiToken,
            @Value("${cp.agent-approval-respond-timeout-ms:2000}") long respondTimeoutMs) {
        this.objectMapper = objectMapper;
        this.agentBaseUrl = agentBaseUrl.replaceAll("/+$", "");
        this.agentApiToken = agentApiToken;
        this.respondTimeout = Duration.ofMillis(Math.max(500L, respondTimeoutMs));
    }

    /**
     * Forwards one decision to the Agent (PLAN-0328 M1): {@code decision} is the wire kind and
     * {@code feedback} the optional rejection note carried to the model (decision #23).
     */
    public Map<String, Object> respond(String requestId, boolean approved, String decision, String feedback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("approved", approved);
        if (decision != null && !decision.isBlank()) {
            body.put("decision", decision);
        }
        if (feedback != null && !feedback.isBlank()) {
            body.put("feedback", feedback);
        }
        return post("/internal/v1/agent/approval/respond", body, respondTimeout);
    }

    public Map<String, Object> status(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9-]{1,128}")) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "requestId is invalid");
        }
        return get("/internal/v1/agent/approval/" + requestId, Duration.ofSeconds(10));
    }

    private Map<String, Object> post(String path, Map<String, Object> body, Duration timeout) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(agentBaseUrl + path))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return parseResponse(response, "POST", path);
        } catch (CpApiException e) {
            throw e;
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_UNAVAILABLE", "Agent approval service is unavailable", e);
        }
    }

    private Map<String, Object> get(String path, Duration timeout) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(agentBaseUrl + path))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return parseResponse(response, "GET", path);
        } catch (CpApiException e) {
            throw e;
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_UNAVAILABLE", "Agent approval service is unavailable", e);
        }
    }

    private Map<String, Object> parseResponse(HttpResponse<String> response, String method, String path) throws Exception {
        Map<String, Object> payload = objectMapper.readValue(
                response.body(), new TypeReference<Map<String, Object>>() { });
        if (response.statusCode() == 404) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND", "Approval request not found");
        }
        if (response.statusCode() == 409) {
            throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_CONFLICT", "Approval decision conflicts with the existing decision");
        }
        if (response.statusCode() == 410) {
            throw new CpApiException(HttpStatus.GONE, "APPROVAL_EXPIRED", "Approval request expired");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_APPROVAL_FAILED",
                    "Agent approval request failed: " + method + " " + path);
        }
        return payload;
    }
}
