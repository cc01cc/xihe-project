package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceExecutionSpec;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceExecutionSpecService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RuntimeExecutionSpecControllerTest {
    private static final String WORKSPACE_ID = "00000000-0000-0000-0000-0000000000a1";
    @Test
    void synthesizesPrimaryRootFromHostPathWhenRootsColumnIsNull() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService, new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID)).thenReturn(legacySpec(null));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID)).thenReturn(workspace());
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(
                List.of(Map.of("rootId", WORKSPACE_ID, "hostPath", "C:/ws/legacy")),
                response.roots());
        assertEquals("C:/ws/legacy", response.hostPath());
    }
    @Test
    void synthesizesPrimaryRootWhenRootsArrayIsEmpty() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService, new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID)).thenReturn(legacySpec("[]"));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID)).thenReturn(workspace());
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(
                List.of(Map.of("rootId", WORKSPACE_ID, "hostPath", "C:/ws/legacy")),
                response.roots());
    }
    @Test
    void keepsDeclaredRootsVerbatimWhenPopulated() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService, new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID))
                .thenReturn(legacySpec("[{\"rootId\":\"root-b\",\"hostPath\":\"D:/ws/root-b\"}]"));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID)).thenReturn(workspace());
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(
                List.of(Map.of("rootId", "root-b", "hostPath", "D:/ws/root-b")),
                response.roots());
    }
    @Test
    void driveRootWorkspaceIsOutboundAsAnAbsoluteDriveRoot() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService,
                        new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID))
                .thenReturn(legacySpec("[{\"rootId\":\"" + WORKSPACE_ID + "\",\"hostPath\":\"c:\"},"
                        + "{\"rootId\":\"root-b\",\"hostPath\":\"h:/ws/one\"}]"));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID)).thenReturn(workspace("c:"));
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(List.of(
                        Map.of("rootId", WORKSPACE_ID, "hostPath", "c:/"),
                        Map.of("rootId", "root-b", "hostPath", "h:/ws/one")),
                response.roots(),
                "drive root becomes c:/, every other root is passed through byte-for-byte");
    }
    @Test
    void synthesizedPrimaryRootForADriveRootIsAbsolute() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService,
                        new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID)).thenReturn(legacySpec(null));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID)).thenReturn(workspace("c:"));
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(List.of(Map.of("rootId", WORKSPACE_ID, "hostPath", "c:/")), response.roots());
    }
    @Test
    void nonDriveRootWorkspaceKeepsItsRootsUnchanged() {
        WorkspaceExecutionSpecService executionSpecService = mock(WorkspaceExecutionSpecService.class);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        RuntimeExecutionSpecController controller =
                new RuntimeExecutionSpecController(executionSpecService, workspaceService,
                        new ObjectMapper());
        when(executionSpecService.findCurrentExecutionSpec(WORKSPACE_ID)).thenReturn(legacySpec(null));
        when(workspaceService.requireActiveWorkspace(WORKSPACE_ID))
                .thenReturn(workspace("h:/ws/one"));
        RuntimeExecutionSpecController.WorkspaceExecutionSpecResponse response =
                controller.getCurrentSpec(WORKSPACE_ID);
        assertEquals(List.of(Map.of("rootId", WORKSPACE_ID, "hostPath", "h:/ws/one")),
                response.roots());
    }
    private static WorkspaceExecutionSpec legacySpec(String rootsJson) {
        WorkspaceExecutionSpec spec = new WorkspaceExecutionSpec();
        spec.setWorkspaceId(WORKSPACE_ID);
        spec.setGeneration(2);
        spec.setSandboxSpecHash("a".repeat(64));
        spec.setSandboxSpec("{\"profile\":\"strict\"}");
        spec.setStorageBackend("host_directory");
        spec.setStorageRef(WORKSPACE_ID);
        spec.setRoots(rootsJson);
        return spec;
    }
    private static Workspace workspace() {
        return workspace("C:/ws/legacy");
    }
    private static Workspace workspace(String hostPath) {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.fromString(WORKSPACE_ID));
        workspace.setHostPath(hostPath);
        workspace.setStorageMode("direct_attach");
        workspace.setExecutionMode("windows-host");
        return workspace;
    }
}
