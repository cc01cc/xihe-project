package com.cc01cc.p.xihe.cp.importjob;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.importjob.entity.WorkspaceImport;
import com.cc01cc.p.xihe.cp.importjob.repository.WorkspaceImportRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceImportClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.workspace.WorkspaceImportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceImportAccessTest {
    private static final String WORKSPACE_ID = "11111111-1111-1111-1111-111111111111";
    private static final String USER_ID = "33333333-3333-3333-3333-333333333333";

    @Test
    void writeAccessChecksMembershipBeforeBackendPolicy() {
        WorkspaceService workspaces = mock(WorkspaceService.class);
        WorkspaceBackendPolicy backend = mock(WorkspaceBackendPolicy.class);
        Workspace workspace = mock(Workspace.class);
        when(workspaces.requireAccessibleWorkspace(WORKSPACE_ID, USER_ID)).thenReturn(workspace);

        new WorkspaceImportAccess(workspaces, backend).requireWritable(WORKSPACE_ID, USER_ID);

        var order = inOrder(workspaces, backend);
        order.verify(workspaces).requireAccessibleWorkspace(WORKSPACE_ID, USER_ID);
        order.verify(backend).requireOperationAllowed(workspace);
    }

    @Test
    void rejectedWorkspaceCannotReplayImportOrStartRuntime() {
        WorkspaceImportAccess access = mock(WorkspaceImportAccess.class);
        WorkspaceImportRepository repository = mock(WorkspaceImportRepository.class);
        RuntimeWorkspaceImportClient runtime = mock(RuntimeWorkspaceImportClient.class);
        doThrow(new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "forbidden"))
                .when(access).requireWritable(WORKSPACE_ID, USER_ID);
        WorkspaceImportService service = new WorkspaceImportService(repository, access, runtime);

        assertThrows(CpApiException.class,
                () -> service.create(WORKSPACE_ID, USER_ID, "source", "[]", "key"));
        verify(repository, never()).findByOwnerIdAndIdempotencyKey(USER_ID, "key");
        verify(runtime, never()).start(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void authorizedReplayReturnsExistingWithoutStartingRuntime() {
        WorkspaceImportAccess access = mock(WorkspaceImportAccess.class);
        WorkspaceImportRepository repository = mock(WorkspaceImportRepository.class);
        RuntimeWorkspaceImportClient runtime = mock(RuntimeWorkspaceImportClient.class);
        WorkspaceImport existing = new WorkspaceImport(UUID.fromString(WORKSPACE_ID), USER_ID, "source", "[]", "key");
        when(repository.findByOwnerIdAndIdempotencyKey(USER_ID, "key")).thenReturn(Optional.of(existing));
        WorkspaceImportService service = new WorkspaceImportService(repository, access, runtime);

        assertSame(existing, service.create(WORKSPACE_ID, USER_ID, "source", "[]", "key"));
        verify(access).requireWritable(WORKSPACE_ID, USER_ID);
        verify(runtime, never()).start(org.mockito.ArgumentMatchers.any());
    }
}
