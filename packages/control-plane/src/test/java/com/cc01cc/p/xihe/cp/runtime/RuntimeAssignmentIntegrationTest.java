package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceExecutionSpecService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class RuntimeExecutionSpecIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired
    private WorkspaceExecutionSpecService executionSpecService;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Test
    void runtimeHeartbeatRequiresBearerAndIsAccepted() {
        ResponseEntity<Map> unauthorized = restClient.postForEntity(
                url("/internal/v1/runtime/heartbeat"),
                Map.of("deviceId", "device-test", "status", "ready"),
                Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthorized.getStatusCode());

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-runtime-service-token");
        ResponseEntity<Map> response = restClient.exchange(
                url("/internal/v1/runtime/heartbeat"),
                HttpMethod.POST,
                new HttpEntity<>(Map.of("deviceId", "device-test", "status", "ready"), headers),
                Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("accepted", response.getBody().get("status"));
    }

    @Test
    void targetedExecutionSpecRequiresBearerAndReturnsSpec() {
        // Targeted endpoint must reject missing bearer.
        ResponseEntity<Map> unauthorized = restClient.getForEntity(
                url("/internal/v1/runtime/workspaces/unknown/execution-spec"), Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthorized.getStatusCode());

        String email = "execspec-" + System.currentTimeMillis() + "@test.com";
        ResponseEntity<AuthResponse> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "ExecutionSpec Test"),
                AuthResponse.class);
        // PLAN-0614 (blank start): registration no longer creates a workspace, so the fixture
        // creates the caller's own before an execution spec can exist for it.
        String workspaceId = workspaceFixture.ensureOwnedWorkspace(
                java.util.UUID.fromString(registration.getBody().getUser().getId()),
                "Execution spec workspace").getId().toString();
        assertNotNull(workspaceId);

        executionSpecService.createExecutionSpec(
                workspaceId,
                "{\"image\":\"xihe/workspace:latest\",\"profile\":\"strict\"}",
                "test-actor",
                "test-update");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-runtime-service-token");
        ResponseEntity<Map<String, Object>> response = restClient.exchange(
                url("/internal/v1/runtime/workspaces/" + workspaceId + "/execution-spec"),
                HttpMethod.GET,
                new HttpEntity<>(headers),
                new ParameterizedTypeReference<Map<String, Object>>() { });

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> spec = response.getBody();
        assertNotNull(spec);
        assertEquals(workspaceId, spec.get("workspaceId"));
        assertNotEquals(0, spec.get("generation"));
        assertNotEquals("", spec.get("sandboxSpecHash"));
        assertEquals("strict", ((Map<?, ?>) spec.get("sandboxSpec")).get("profile"));
    }

    @Test
    void targetedExecutionSpecReturns404ForUnknownWorkspace() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-runtime-service-token");
        ResponseEntity<Map> response = restClient.exchange(
                url("/internal/v1/runtime/workspaces/00000000-0000-0000-0000-000000000000/execution-spec"),
                HttpMethod.GET,
                new HttpEntity<>(headers),
                Map.class);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }
}
