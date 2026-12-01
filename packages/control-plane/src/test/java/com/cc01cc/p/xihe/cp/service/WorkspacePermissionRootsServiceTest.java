package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** task-1723: CP-side root declaration, access axis and `.git` handling. */
class WorkspacePermissionRootsServiceTest {

    @Test
    void declaredRootsCarryAccessAndGitOnlyWhenPresent() throws Exception {
        Path workspacePath = Files.createTempDirectory("task1723-ws");
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a001");
        Workspace workspace = new Workspace("root-test");
        workspace.setId(workspaceId);
        workspace.setHostPath(workspacePath.toString());
        workspace.setAccess(Workspace.ACCESS_READ);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));

        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, new ObjectMapper());

        List<WorkspacePermissionRootsService.Root> withoutGit = service.declaredRoots(
                workspaceId.toString());
        assertEquals(1, withoutGit.size());
        assertEquals("read", withoutGit.get(0).access());

        Files.createDirectory(workspacePath.resolve(".git"));
        List<WorkspacePermissionRootsService.Root> withGit = service.declaredRoots(
                workspaceId.toString());
        assertEquals(2, withGit.size());
        assertEquals(workspaceId + ":git", withGit.get(1).rootId());
        assertEquals("write", withGit.get(1).access());
    }

    @Test
    void scopedNeverPromotesReadAndDoesNotInventWriteWithoutSubjectWriteAtom() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a002");
        Workspace workspace = new Workspace("scoped-test");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/scoped");
        workspace.setAccess(Workspace.ACCESS_READ);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, new ObjectMapper());

        Session session = new Session(workspaceId.toString(),
                UUID.randomUUID().toString(), "scoped");
        session.setId(UUID.randomUUID());
        session.setIsolationMode(Session.ISOLATION_SCOPED);
        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), session.getIsolationMode());

        assertFalse(frozen.downgradedToRead());
        assertTrue(frozen.roots().stream().allMatch(root -> "read".equals(root.access())));
        assertEquals("scoped", frozen.isolation());
    }

    @Test
    void workspaceModeKeepsDeclaredRootsAtTheirOwnAccess() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a003");
        Workspace workspace = new Workspace("workspace-test");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/workspace");
        workspace.setAccess(Workspace.ACCESS_WRITE);

        WorkspaceRoot additional = new WorkspaceRoot(UUID.randomUUID(), workspaceId, 1,
                "H:/zeotmp/task-1723/read-only", "system:test");
        additional.setAccess(WorkspaceRoot.ACCESS_READ);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of(additional));
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));

        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, new ObjectMapper());

        Session session = new Session(workspaceId.toString(),
                UUID.randomUUID().toString(), "workspace");
        session.setId(UUID.randomUUID());
        session.setIsolationMode(Session.ISOLATION_WORKSPACE);

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), session.getIsolationMode());
        assertEquals("workspace", frozen.isolation());
        assertEquals(2, frozen.roots().size());
        assertEquals("write", frozen.roots().get(0).access());
        assertEquals("read", frozen.roots().get(1).access());
        assertFalse(frozen.downgradedToRead());
    }
}
