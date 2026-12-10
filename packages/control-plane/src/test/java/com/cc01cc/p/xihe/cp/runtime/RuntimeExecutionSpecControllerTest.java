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

/**
 * BL-415: the Runtime indexes {@code roots[0]}; sending {@code roots: []} for a legacy
 * spec (V104 added the column without backfilling) panicked there and surfaced as 503.
 */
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

    /** An empty JSON array is the same "never backfilled" shape and must not be forwarded either. */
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

    /**
     * task-1164: the route is the Runtime's declared-root truth, and the stored/lexical form of a
     * drive-root workspace is {@code c:}. The Runtime's path grammar reads that as drive-RELATIVE,
     * so it must leave here as {@code c:/}. Covered at the egress (not at spec write time) so rows
     * persisted before the fix are covered by the same reading.
     */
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

    /** The same shape on the never-backfilled fallback, which synthesises root[0] from hostPath. */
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

    /** Control: a non-drive-root workspace is unaffected by the adapter. */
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
