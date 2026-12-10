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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D-1961 D1 (乙档): creating a {@code windows-host} workspace requires an explicit
 * {@code acknowledgeNoIsolation=true}. Without it the call is refused with 400
 * {@code HOST_ISOLATION_ACK_REQUIRED} before any service call — the acknowledgement is a durable
 * statement, not a permission narrowing (runtime behaviour is unchanged), and it is never implied.
 *
 * <p>Counter-proof for "other modes are untouched": a {@code windows-mxc} or {@code docker} create
 * still reaches the service whether the flag is sent, omitted, or true.</p>
 */
class WorkspaceHostIsolationAckTest {

    private WorkspaceService workspaceService;
    private WorkspaceController controller;

    @BeforeEach
    void setUp() {
        workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceBackendPolicy enabled = new WorkspaceBackendPolicy("enabled");
        enabled.validate();
        controller = new WorkspaceController(workspaceService, enabled,
                Mockito.mock(WorkspaceNestedReposService.class),
                Mockito.mock(RequesterAuthority.class),
                Mockito.mock(WorkspaceImportSourceService.class));
        TenantContext.setUserId("user-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static WorkspaceController.CreateWorkspaceRequest hostRequest(Boolean ack) {
        return new WorkspaceController.CreateWorkspaceRequest(
                "Host workspace", null, null, null, "direct_attach", "H:/tmp/ws",
                List.of(Map.of("path", "H:/tmp/ws")), "windows-host", ack, null, null);
    }

    @Test
    void hostCreationWithoutAckIsRefusedBeforeTheService() {
        ResponseEntity<?> response = controller.create(hostRequest(null), null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(WorkspaceBackendPolicy.HOST_ISOLATION_ACK_REQUIRED,
                ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService, never()).createWorkspaceWithRuntimeEnv(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void hostCreationWithExplicitFalseIsRefusedToo() {
        ResponseEntity<?> response = controller.create(hostRequest(Boolean.FALSE), null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(WorkspaceBackendPolicy.HOST_ISOLATION_ACK_REQUIRED,
                ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService, never()).createWorkspaceWithRuntimeEnv(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void hostCreationWithAckReachesTheService() {
        when(workspaceService.createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-host"), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "SEEN_BY_SERVICE", "reached"));

        ResponseEntity<?> response = controller.create(hostRequest(Boolean.TRUE), null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("SEEN_BY_SERVICE", ((Map<?, ?>) response.getBody()).get("code"));
        verify(workspaceService).createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-host"), any(), any());
    }

    @Test
    void mxcCreationWithoutTheFlagStillReachesTheService() {
        WorkspaceController.CreateWorkspaceRequest request = new WorkspaceController.CreateWorkspaceRequest(
                "Mxc workspace", null, null, null, "direct_attach", "H:/tmp/ws",
                List.of(Map.of("path", "H:/tmp/ws")), "windows-mxc", null, null, null);
        when(workspaceService.createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-mxc"), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "SEEN_BY_SERVICE", "reached"));

        ResponseEntity<?> response = controller.create(request, null);

        assertEquals("SEEN_BY_SERVICE", ((Map<?, ?>) response.getBody()).get("code"));
    }

    @Test
    void theAckIsIgnoredSilentlyForOtherModes() {
        // D-1961 D1: passing the flag outside windows-host is meaningless but never an error.
        WorkspaceController.CreateWorkspaceRequest request = new WorkspaceController.CreateWorkspaceRequest(
                "Mxc workspace", null, null, null, "direct_attach", "H:/tmp/ws",
                List.of(Map.of("path", "H:/tmp/ws")), "windows-mxc", Boolean.TRUE, null, null);
        when(workspaceService.createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-mxc"), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "SEEN_BY_SERVICE", "reached"));

        ResponseEntity<?> response = controller.create(request, null);

        assertEquals("SEEN_BY_SERVICE", ((Map<?, ?>) response.getBody()).get("code"));
    }

    @Test
    void anUnknownExecutionModeIsNotTreatedAsHost() {
        // The gate matches windows-host exactly (trimmed, case-insensitive); a future mode name
        // must not accidentally inherit the ack requirement — and must not bypass the service either.
        WorkspaceController.CreateWorkspaceRequest request = new WorkspaceController.CreateWorkspaceRequest(
                "Future", null, null, null, "direct_attach", "H:/tmp/ws",
                List.of(Map.of("path", "H:/tmp/ws")), "windows-container", null, null, null);
        when(workspaceService.createWorkspaceWithRuntimeEnv(any(), any(), eq("user-1"), any(), any(),
                eq("direct_attach"), eq("H:/tmp/ws"), any(), eq("windows-container"), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.BAD_REQUEST, "SEEN_BY_SERVICE", "reached"));

        ResponseEntity<?> response = controller.create(request, null);

        assertEquals("SEEN_BY_SERVICE", ((Map<?, ?>) response.getBody()).get("code"));
    }
}
