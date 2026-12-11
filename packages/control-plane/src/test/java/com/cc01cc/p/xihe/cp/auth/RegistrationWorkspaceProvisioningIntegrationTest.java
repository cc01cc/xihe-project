package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-2 ③: every ordinary registration gets a lightweight personal workspace, idempotently.
 *
 * <p>The H2 lane seeds {@code admin@xihe.local} without content, so accounts created here are
 * ordinary (non-owner) accounts and take the provisioner path. The lightweight shape is
 * {@code managed_import + docker}: no roots, no host path and no Runtime capability probe.</p>
 */
class RegistrationWorkspaceProvisioningIntegrationTest extends AbstractH2Test {

    private static final String PASSWORD = "register-workspace-pass";

    @Autowired
    private WorkspaceRepository workspaces;

    @Autowired
    private WorkspaceRootRepository roots;

    @Autowired
    private UserRepository users;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private RegistrationWorkspaceProvisioner provisioner;

    @MockitoSpyBean
    private WorkspaceService workspaceService;

    @Test
    void secondOrdinaryAccountGetsAnOwnedLightweightWorkspace() {
        AuthResponse first = register("regular-one-" + UUID.randomUUID() + "@test.local");
        AuthResponse second = register("regular-two-" + UUID.randomUUID() + "@test.local");

        assertNotNull(first.getWorkspaceId(), "the first ordinary account also gets a workspace");
        assertNotNull(second.getWorkspaceId(), "the second ordinary account must not fall to an empty state");
        String userId = second.getUser().getId();
        Workspace workspace = workspaces.findById(UUID.fromString(second.getWorkspaceId()))
                .orElseThrow();
        assertEquals("managed_import", workspace.getStorageMode());
        assertEquals("docker", workspace.getExecutionMode());
        assertNull(workspace.getHostPath());
        assertTrue(roots.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspace.getId()).isEmpty());
        assertEquals(userId, workspaceService.ownerIdOf(workspace.getId()));
        assertEquals(RegistrationWorkspaceProvisioner.IDEMPOTENCY_KEY_PREFIX + userId,
                workspace.getCreateIdempotencyKey());
        assertEquals(1, workspaceService.getWorkspacesByUser(userId).size());
    }

    @Test
    void repeatLoginAndProvisioningKeepTheSameWorkspace() {
        String email = "regular-idempotent-" + UUID.randomUUID() + "@test.local";
        AuthResponse registered = register(email);
        String workspaceId = registered.getWorkspaceId();
        assertNotNull(workspaceId);

        AuthResponse login = login(email);
        assertEquals(workspaceId, login.getWorkspaceId(), "login must resolve, not replace, the workspace");

        User user = users.findByEmail(email).orElseThrow();
        Optional<Workspace> repeated = provisioner.provision(user);
        assertTrue(repeated.isPresent());
        assertEquals(workspaceId, repeated.orElseThrow().getId().toString());
        assertEquals(1, workspaceService.getWorkspacesByUser(user.getId().toString()).size());
    }

    @Test
    void existingWorkspaceIsNotReplaced() {
        User user = users.save(new User(
                "first-run-existing-" + UUID.randomUUID() + "@test.local", "hash", "Existing"));
        Workspace existing = workspaceFixture.createOwnedWorkspace("Seeded first-run workspace",
                user.getId().toString());

        Optional<Workspace> resolved = provisioner.provision(user);

        assertTrue(resolved.isPresent());
        assertEquals(existing.getId(), resolved.orElseThrow().getId());
        assertEquals(1, workspaceService.getWorkspacesByUser(user.getId().toString()).size());
        assertEquals("Seeded first-run workspace", resolved.orElseThrow().getName());
    }

    @Test
    void quotaFailureLeavesRegistrationSuccessfulWithNullWorkspace() {
        doThrow(new CpApiException(HttpStatus.CONFLICT, "WORKSPACE_QUOTA_EXCEEDED", "quota"))
                .when(workspaceService).createWorkspace(
                        anyString(), anyString(), anyString(),
                        nullable(String.class), nullable(String.class), anyString(),
                        nullable(String.class), anyString(), anyString());

        String email = "regular-quota-" + UUID.randomUUID() + "@test.local";
        ResponseEntity<Map> response = registerRaw(email);

        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNull(response.getBody().get("workspaceId"));
        assertTrue(users.findByEmail(email).isPresent(), "the registration itself must commit");
    }

    @Test
    void firstRunOwnerLeavesTheWorkspaceToTheContentSeeder() {
        WorkspaceService service = mock(WorkspaceService.class);
        InstanceOwnershipService ownership = mock(InstanceOwnershipService.class);
        User user = new User("first-owner@test.local", "hash", "First Owner");
        user.setId(UUID.randomUUID());
        when(service.firstActiveWorkspace(user.getId().toString())).thenReturn(Optional.empty());
        when(ownership.isCurrentOwner(user.getId().toString())).thenReturn(true);

        RegistrationWorkspaceProvisioner firstRunProvisioner = new RegistrationWorkspaceProvisioner(
                service, ownership, mock(PlatformTransactionManager.class), "auto");

        assertTrue(firstRunProvisioner.provision(user).isEmpty());
        verify(service, never()).createWorkspace(
                anyString(), anyString(), anyString(),
                nullable(String.class), nullable(String.class), anyString(),
                nullable(String.class), anyString(), anyString());
    }

    private AuthResponse register(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new HttpEntity<>(Map.of("email", email, "password", PASSWORD, "name", "Regular"),
                        jsonHeaders()),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private ResponseEntity<Map> registerRaw(String email) {
        return restClient.postForEntity(url("/api/v1/auth/register"),
                new HttpEntity<>(Map.of("email", email, "password", PASSWORD, "name", "Regular"),
                        jsonHeaders()),
                Map.class);
    }

    private AuthResponse login(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/login"),
                new HttpEntity<>(Map.of("identifier", email, "password", PASSWORD), jsonHeaders()),
                AuthResponse.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
