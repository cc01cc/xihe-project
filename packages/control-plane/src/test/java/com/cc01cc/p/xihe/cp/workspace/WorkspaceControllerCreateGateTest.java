package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceNestedReposService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0612 M4: `POST /api/v1/workspaces` refuses docker creation (409 BACKEND_DISABLED)
 * before any service call, and leaves direct_attach creation untouched.
 */
class WorkspaceControllerCreateGateTest {

    private WorkspaceService workspaceService;
    private WorkspaceImportSourceService importSourceService;
    private WorkspaceController controller;
    private WorkspaceImportSourceController importSourceController;

    @BeforeEach
    void setUp() {
        workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceNestedReposService nestedReposService = Mockito.mock(WorkspaceNestedReposService.class);
        WorkspaceBackendPolicy disabledPolicy = new WorkspaceBackendPolicy("");
        disabledPolicy.validate();
        importSourceService = Mockito.mock(WorkspaceImportSourceService.class);
        controller = new WorkspaceController(workspaceService, disabledPolicy, nestedReposService,
                Mockito.mock(RequesterAuthority.class), importSourceService);
        importSourceController = new WorkspaceImportSourceController(importSourceService);
        TenantContext.setUserId("user-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void absentStorageModeIsRejectedWith400BecauseThereIsNoDefaultAnyMore() {
        // PLAN-0618 decision #8: the docker backend is frozen and direct_attach needs an explicit
        // hostPath, so "absent" is a client error instead of an implicit managed_import default.
        ResponseEntity<?> response = controller.create(null, null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("INVALID_REQUEST", ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService, never()).createWorkspaceWithRuntimeEnv(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void importSourceDirectoryCreationReturns201WithTheCreatedPath() {
        when(importSourceService.createDirectory("user-1", "C:\\work", "audit-case"))
                .thenReturn("C:\\work\\audit-case");

        ResponseEntity<?> response = importSourceController.createImportSourceDirectory(
                Map.of("parentPath", "C:\\work", "name", "audit-case"));

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertEquals("C:\\work\\audit-case", ((Map<?, ?>) response.getBody()).get("path"));
    }

    @Test
    void importSourceDirectoryCreationRequiresAuthentication() {
        TenantContext.clear();

        ResponseEntity<?> response = importSourceController.createImportSourceDirectory(
                Map.of("parentPath", "C:\\work", "name", "audit-case"));

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        verify(importSourceService, never()).createDirectory(any(), any(), any());
    }

    @Test
    void explicitManagedImportIsRefusedWith409() {
        WorkspaceController.CreateWorkspaceRequest request = new WorkspaceController.CreateWorkspaceRequest(
                "Imported", null, null, null, "managed_import", null, null, "docker",
                null, null, null);

        ResponseEntity<?> response = controller.create(request, "key-1");

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("BACKEND_DISABLED", ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService, never()).createWorkspaceWithRuntimeEnv(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void directAttachCreationStillReachesTheService() {
        WorkspaceController.CreateWorkspaceRequest request = new WorkspaceController.CreateWorkspaceRequest(
                "Host workspace", null, null, null, "direct_attach", "H:/tmp/ws", null,
                "windows-mxc", null, null, null);
        when(workspaceService.createWorkspaceWithRuntimeEnv(eq("Host workspace"), any(), eq("user-1"),
                any(), any(), eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-mxc"),
                any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "PROBE_REJECTED", "probe rejected"));

        ResponseEntity<?> response = controller.create(request, null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("PROBE_REJECTED", ((Map<?, ?>) response.getBody()).get("code"));
    }

    @Test
    void enabledPolicyLetsDockerCreationReachTheService() {
        WorkspaceBackendPolicy enabled = new WorkspaceBackendPolicy("enabled");
        enabled.validate();
        WorkspaceNestedReposService nestedReposService = Mockito.mock(WorkspaceNestedReposService.class);
        WorkspaceController relaxed = new WorkspaceController(workspaceService, enabled, nestedReposService,
                Mockito.mock(RequesterAuthority.class), Mockito.mock(WorkspaceImportSourceService.class));
        when(workspaceService.createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                any(), any(), any(), any(), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "SEEN_BY_SERVICE", "reached"));

        ResponseEntity<?> response = relaxed.create(
                new WorkspaceController.CreateWorkspaceRequest("Docker", null, null, null,
                        "managed_import", null, null, "docker", null, null, null),
                null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("SEEN_BY_SERVICE", ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService).createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("managed_import"), any(), any(), eq("docker"), any(), any());
    }

    @Test
    void missingAuthenticationStillWinsOverTheBackendGate() {
        TenantContext.clear();

        ResponseEntity<?> response = controller.create(null, null);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        verify(workspaceService, never()).createWorkspaceWithRuntimeEnv(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }
}
