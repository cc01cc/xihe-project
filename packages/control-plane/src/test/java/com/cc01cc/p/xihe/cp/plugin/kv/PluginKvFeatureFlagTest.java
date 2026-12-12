package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@TestPropertySource(properties = {
        "XIHE_WORKSPACE_DOCKER_BACKEND=disabled",
        "cp.plugin.enabled=false"})
class PluginKvFeatureFlagTest extends AbstractIntegrationTest {
    private static final String KV_PATH = "/internal/v1/plugin-bindings/"
            + UUID.randomUUID() + "/kv/default/any";
    private final ObjectMapper objectMapper = new ObjectMapper();
    @Test
    void kvSurfaceIsNotFoundWhenTheFeatureIsOff() {
        ResponseEntity<String> response = get(KV_PATH, null);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(),
                "PLAN-0691/D-66: feature-off answers 404, got " + response.getStatusCode() + " " + response.getBody());
        assertFalse(response.getBody() != null && response.getBody().contains("AUTHORIZATION_REQUIRED"),
                "a flagged-off surface must not ask for credentials");
    }
    @Test
    void aBearerTokenDoesNotChangeTheAnswer() {
        ResponseEntity<String> response = get(KV_PATH, "anything-at-all");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(),
                "the answer must not depend on the credential when the feature is off");
    }
    @Test
    void otherProtectedPathsStillAnswerUnauthorized() {
        ResponseEntity<String> response = get("/api/v1/workspaces", null);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals("AUTHORIZATION_REQUIRED", objectMapper.readTree(response.getBody())
                .get("code").asText());
    }
    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON,
                MediaType.valueOf("application/problem+json")));
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return restClient.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(null, headers), String.class);
    }
}
