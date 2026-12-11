package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Registration now provisions a lightweight personal workspace; login/refresh only resolve it.
 *
 * <p>A fresh ordinary account authenticates successfully (201) with a non-null {@code workspaceId};
 * the workspace has no roots and is owned by the account. Later auth calls resolve the same first
 * active workspace, and an existing workspace is never replaced.</p>
 */
class BlankStartAuthenticationIntegrationTest extends AbstractH2Test {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;

    @Autowired
    private WorkspaceService workspaceService;

    @Test
    void freshAccountRegistersWithLightweightDefaultWorkspace() {
        String email = "plan0614-blank-" + UUID.randomUUID() + "@test.local";

        ResponseEntity<Map> registered = register(email);

        assertEquals(HttpStatus.CREATED, registered.getStatusCode(), String.valueOf(registered.getBody()));
        assertTrue(registered.getBody().containsKey("workspaceId"));
        String workspaceId = (String) registered.getBody().get("workspaceId");
        assertNotNull(workspaceId, "a fresh ordinary account gets its lightweight personal workspace");
        String token = (String) registered.getBody().get("accessToken");
        assertNotNull(token);

        ResponseEntity<List> workspaces = restClient.exchange(url("/api/v1/workspaces"),
                HttpMethod.GET, authEntity(token), List.class);
        assertEquals(HttpStatus.OK, workspaces.getStatusCode());
        assertEquals(1, workspaces.getBody().size(), "registration creates exactly one workspace");
        assertEquals(workspaceId, ((Map<?, ?>) workspaces.getBody().get(0)).get("id"));

        // The account can enter the resolved workspace immediately.
        ResponseEntity<Map> current = restClient.exchange(
                url("/api/v1/workspaces/current"), HttpMethod.GET, authEntity(token), Map.class);
        assertEquals(HttpStatus.OK, current.getStatusCode(), String.valueOf(current.getBody()));
        assertEquals(workspaceId, current.getBody().get("id"));

        // Login and refresh resolve the same workspace.
        ResponseEntity<Map> login = restClient.postForEntity(url("/api/v1/auth/login"),
                new HttpEntity<>(Map.of("identifier", email, "password", "pw-12345678"), jsonHeaders()),
                Map.class);
        assertEquals(HttpStatus.OK, login.getStatusCode(), String.valueOf(login.getBody()));
        assertEquals(workspaceId, login.getBody().get("workspaceId"));

        ResponseEntity<Map> refresh = restClient.postForEntity(url("/api/v1/auth/refresh"),
                new HttpEntity<>(Map.of("refreshToken", login.getBody().get("refreshToken")), jsonHeaders()),
                Map.class);
        assertEquals(HttpStatus.OK, refresh.getStatusCode(), String.valueOf(refresh.getBody()));
        assertEquals(workspaceId, refresh.getBody().get("workspaceId"));
    }

    @Test
    void existingAccountStillGetsItsFirstWorkspace() {
        String email = "plan0614-existing-" + UUID.randomUUID() + "@test.local";
        ResponseEntity<Map> registered = register(email);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(), String.valueOf(registered.getBody()));
        String userId = ((Map<?, ?>) registered.getBody().get("user")).get("id").toString();
        String defaultWorkspaceId = (String) registered.getBody().get("workspaceId");
        assertNotNull(defaultWorkspaceId);

        Workspace second = workspaceFixture.createOwnedWorkspace("Second explicit workspace", userId);

        ResponseEntity<Map> login = restClient.postForEntity(url("/api/v1/auth/login"),
                new HttpEntity<>(Map.of("identifier", email, "password", "pw-12345678"), jsonHeaders()),
                Map.class);

        assertEquals(HttpStatus.OK, login.getStatusCode(), String.valueOf(login.getBody()));
        assertEquals(defaultWorkspaceId, login.getBody().get("workspaceId"),
                "an account with more than one workspace still receives its first active one");
        assertEquals(UUID.fromString(defaultWorkspaceId),
                workspaceService.firstActiveWorkspace(userId).map(Workspace::getId).orElseThrow());
        assertNotNull(second.getId());
    }

    // ------------------------------------------------------------------ helpers

    private ResponseEntity<Map> register(String email) {
        return restClient.postForEntity(url("/api/v1/auth/register"),
                new HttpEntity<>(Map.of("email", email, "password", "pw-12345678",
                        "name", "Blank Start"), jsonHeaders()), Map.class);
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static HttpEntity<Void> authEntity(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return new HttpEntity<>(headers);
    }
}
