package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.runtime.RuntimeJobClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceJobControllerTest {

    private JobStateService jobStateService;
    private WorkspaceJobStartService workspaceJobStartService;
    private WorkspaceService workspaceService;
    private WorkspaceBackendPolicy backendPolicy;
    private WorkspaceJobController controller;

    @BeforeEach
    void setUp() {
        jobStateService = Mockito.mock(JobStateService.class);
        workspaceJobStartService = Mockito.mock(WorkspaceJobStartService.class);
        workspaceService = Mockito.mock(WorkspaceService.class);
        backendPolicy = Mockito.mock(WorkspaceBackendPolicy.class);
        controller = new WorkspaceJobController(jobStateService, workspaceJobStartService,
                Mockito.mock(WorkspaceJobCancellationService.class), workspaceService,
                backendPolicy, Mockito.mock(RuntimeJobClient.class));
        TenantContext.setUserId("user-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void missingPrincipalAnswersForbiddenInsteadOfUnauthorized() {
        // PLAN-0615 (BL-182): with no principal in the tenant context the guard is an invariant fuse;
        // it must answer 403 FORBIDDEN (the 401 made clients force a logout) and touch nothing else.
        TenantContext.clear();

        ResponseEntity<?> response = controller.list("workspace-1");

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNotNull(response.getBody());
        Mockito.verifyNoInteractions(jobStateService, workspaceService);
    }

    @Test
    void listsJobsAfterWorkspaceAccessCheck() {
        List<Map<String, Object>> jobs = List.of(Map.of(
                "jobId", "f3b6f0c1-0000-4000-8000-000000000001",
                "workspaceId", "workspace-1",
                "scope", "workspace",
                "status", "running"));
        when(jobStateService.listView("workspace-1")).thenReturn(jobs);

        ResponseEntity<?> response = controller.list("workspace-1");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(jobs, response.getBody());
        verify(workspaceService).requireAccessibleWorkspace("workspace-1", "user-1");
        verify(jobStateService).listView("workspace-1");
    }

    @Test
    void returnsProblemDetailsWhenWorkspaceAccessIsDenied() {
        when(workspaceService.requireAccessibleWorkspace("workspace-1", "user-1"))
                .thenThrow(new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));

        ResponseEntity<?> response = controller.list("workspace-1");

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(jobStateService, Mockito.never()).listView("workspace-1");
    }

    @Test
    void startRequiresIdempotencyKey() {
        ResponseEntity<?> response = controller.start("workspace-1", "  ",
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "session", null, null, "ui", null));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        verify(workspaceJobStartService, Mockito.never()).startForWorkspace(any(), any(), any(), any(), any());
    }

    @Test
    void startRefusesDockerWorkspaceWhileBackendFrozen() {
        workspaceWithMode("docker");
        Mockito.doThrow(new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, "BACKEND_DISABLED",
                        "workspace runs on the frozen docker backend"))
                .when(backendPolicy).requireOperationAllowed(any());

        ResponseEntity<?> response = controller.start("workspace-1", "key-1",
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "session", null, null, "ui", null));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("BACKEND_DISABLED", ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceJobStartService, Mockito.never()).startForWorkspace(any(), any(), any(), any(), any());
    }

    @Test
    void startReturnsAcceptedForNewJob() {
        Map<String, Object> job = Map.of("jobId", "f3b6f0c1-0000-4000-8000-000000000002",
                "status", "running");
        workspaceWithMode("docker");
        when(workspaceJobStartService.startForWorkspace(eq("workspace-1"), eq("user-1"), any(), eq("key-1"), any()))
                .thenReturn(new WorkspaceJobStartService.StartOutcome(job, false));

        ResponseEntity<?> response = controller.start("workspace-1", "key-1",
                new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                        "session", null, null, "ui", null));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals(job, response.getBody());
    }

    @Test
    void startReturnsOkForIdempotentReplay() {
        Map<String, Object> job = Map.of("jobId", "f3b6f0c1-0000-4000-8000-000000000003",
                "status", "running");
        workspaceWithMode("docker");
        when(workspaceJobStartService.startForWorkspace(eq("workspace-1"), eq("user-1"), any(), eq("key-1"), any()))
                .thenReturn(new WorkspaceJobStartService.StartOutcome(job, true));

        ResponseEntity<?> response = controller.start("workspace-1", "key-1",
                new WorkspaceJobStartService.StartRequest("echo", List.of("hi"), null, 0L,
                        "session", null, null, "ui", null));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(job, response.getBody());
    }

    @Test
    void startMapsBackendLaunchPendingTo501() {
        workspaceWithMode("docker");
        when(workspaceJobStartService.startForWorkspace(eq("workspace-1"), eq("user-1"), any(), eq("key-1"), any()))
                .thenThrow(new CpApiException(HttpStatus.NOT_IMPLEMENTED, "JOB_BACKEND_LAUNCH_PENDING",
                        "not available"));

        ResponseEntity<?> response = controller.start("workspace-1", "key-1",
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "workspace", null, null, "ui", null));

        assertEquals(HttpStatus.NOT_IMPLEMENTED, response.getStatusCode());
        assertNotNull(response.getBody());
    }

    @Test
    void startPreservesRuntimeProblemRequestId() {
        workspaceWithMode("docker");
        when(workspaceJobStartService.startForWorkspace(eq("workspace-1"), eq("user-1"), any(), eq("key-2"), any()))
                .thenThrow(new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PATH",
                        "cwd rejected", "runtime-request-1"));

        ResponseEntity<?> response = controller.start("workspace-1", "key-2",
                new WorkspaceJobStartService.StartRequest("echo", List.of(), null, 0L,
                        "workspace", null, null, "ui", null));

        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
        assertEquals("runtime-request-1", ((Map<?, ?>) response.getBody()).get("requestId"));
        assertEquals("INVALID_PATH", ((Map<?, ?>) response.getBody()).get("code"));
    }

    /** PLAN-0470 #26: the start entry resolves executionMode itself; seed the access-check return. */
    private void workspaceWithMode(String executionMode) {
        Workspace workspace = new Workspace();
        workspace.setExecutionMode(executionMode);
        when(workspaceService.requireAccessibleWorkspace("workspace-1", "user-1")).thenReturn(workspace);
    }
}
