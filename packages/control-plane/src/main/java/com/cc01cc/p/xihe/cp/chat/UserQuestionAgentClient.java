package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.ObjectMapper;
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
import java.util.UUID;

@Component
public class UserQuestionAgentClient {
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ObjectMapper objectMapper;
    private final String agentBaseUrl;
    private final String agentApiToken;
    public UserQuestionAgentClient(
            ObjectMapper objectMapper,
            @Value("${cp.agent-base-url:http://localhost:12632}") String agentBaseUrl,
            @Value("${cp.agent-api-token:}") String agentApiToken) {
        this.objectMapper = objectMapper;
        this.agentBaseUrl = agentBaseUrl.replaceAll("/+$", "");
        this.agentApiToken = agentApiToken;
    }
    public void respond(String questionId, String sessionId, String runId, String answer) {
        requireUuid(questionId, "questionId");
        requireUuid(sessionId, "sessionId");
        requireUuid(runId, "runId");
        if (answer == null || answer.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "answer is required");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("questionId", questionId);
        body.put("sessionId", sessionId);
        body.put("runId", runId);
        body.put("answer", answer);
        post("/internal/v1/agent/user-question/respond", body);
    }
    private void post(String path, Map<String, Object> body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(agentBaseUrl + path))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_QUESTION_DELIVERY_FAILED",
                        "Agent did not accept the answer (status " + response.statusCode() + ")");
            }
        } catch (CpApiException e) {
            throw e;
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_QUESTION_DELIVERY_FAILED",
                    "Agent user-question service is unavailable", e);
        }
    }
    private static void requireUuid(String value, String field) {
        try {
            UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is not a uuid", invalid);
        }
    }
}
