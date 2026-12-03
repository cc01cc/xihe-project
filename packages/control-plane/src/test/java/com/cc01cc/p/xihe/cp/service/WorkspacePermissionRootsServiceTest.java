package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
                workspaceRepository, rootRepository,
                mock(AuthorizationGrantRepository.class), mock(WorkspaceAgentRepository.class),
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(),
                new ObjectMapper());

        List<WorkspacePermissionRootsService.Root> withoutGit = service.declaredRoots(
                workspaceId.toString());
        assertEquals(1, withoutGit.size());
        assertEquals("read", withoutGit.get(0).access());

        Files.createDirectory(workspacePath.resolve(".git"));
        List<WorkspacePermissionRootsService.Root> withGit = service.declaredRoots(
                workspaceId.toString());
        assertEquals(2, withGit.size());
        assertEquals(workspaceId + ":git", withGit.get(1).rootId());
        assertEquals("read", withGit.get(1).access(),
                "the .git root follows the primary root access");
    }

    @Test
    void scopedWithoutWriteAtomDemotesPrimaryAndDropsGit() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a002");
        UUID principalId = UUID.randomUUID();
        Path workspacePath = Files.createTempDirectory("task1723-scoped");
        Workspace workspace = new Workspace("scoped-test");
        workspace.setId(workspaceId);
        workspace.setHostPath(workspacePath.toString());
        workspace.setAccess(Workspace.ACCESS_WRITE);

        Files.createDirectory(workspacePath.resolve(".git"));

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(principalId, "action:read", "fs:" + workspaceId)));
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("action:read", "fs:" + workspaceId))));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(),
                new ObjectMapper());

        Session session = new Session(workspaceId.toString(),
                UUID.randomUUID().toString(), "scoped");
        session.setId(UUID.randomUUID());
        session.setIsolationMode(Session.ISOLATION_SCOPED);
        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), session.getIsolationMode(),
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        session.getId().toString(), "AGENT", principalId));

        assertTrue(frozen.downgraded());
        assertEquals(1, frozen.roots().size());
        assertEquals(workspaceId.toString(), frozen.roots().get(0).rootId());
        assertEquals("read", frozen.roots().get(0).access());
        assertTrue(frozen.roots().stream().noneMatch(root -> root.rootId().endsWith(":git")));
        assertEquals("scoped", frozen.isolation());
    }

    @Test
    void scopedWithoutWriteAtomAlsoDemotesAdditionalRoots() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a009");
        UUID principalId = UUID.randomUUID();
        Path workspacePath = Files.createTempDirectory("task1723-additional");
        Workspace workspace = new Workspace("additional");
        workspace.setId(workspaceId);
        workspace.setHostPath(workspacePath.toString());
        workspace.setAccess(Workspace.ACCESS_WRITE);
        workspace.setExecutionMode("windows-host");

        WorkspaceRoot additional = new WorkspaceRoot(UUID.randomUUID(), workspaceId, 1,
                workspacePath.resolve("read-write-root").toString(), "system:test");
        additional.setAccess(WorkspaceRoot.ACCESS_WRITE);
        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of(additional));
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(principalId, "action:read", "fs:" + workspaceId)));
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("action:read", "fs:" + workspaceId))));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), "AGENT", principalId));

        assertTrue(frozen.downgraded());
        assertEquals(2, frozen.roots().size());
        assertEquals("read", frozen.roots().get(0).access());
        assertEquals("read", frozen.roots().get(1).access(),
                "a read-only subject must not keep a declared-write additional root");
        assertEquals("windows-host", frozen.executionMode());
    }

    @Test
    void gitRootUsesThePrimaryAccessInsteadOfAlwaysWriting() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a010");
        Path workspacePath = Files.createTempDirectory("task1723-git-access");
        Files.createDirectory(workspacePath.resolve(".git"));
        Workspace workspace = new Workspace("git-access");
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
                workspaceRepository, rootRepository, mock(AuthorizationGrantRepository.class),
                mock(WorkspaceAgentRepository.class),
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());

        var roots = service.declaredRoots(workspaceId.toString());

        assertEquals(2, roots.size());
        assertEquals("read", roots.get(1).access());
    }

    @Test
    void scopedWithoutAnyReadOrWriteAtomFailsClosed() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a006");
        UUID principalId = UUID.randomUUID();
        Workspace workspace = new Workspace("closed");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/closed");
        workspace.setAccess(Workspace.ACCESS_WRITE);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(principalId, "action:write", "workspace:" + workspaceId)));
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("action:write", "fs:" + workspaceId))));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), "AGENT", principalId));

        assertTrue(frozen.downgraded());
        assertTrue(frozen.roots().isEmpty(), "a subject with no read file atom is fail-closed");
        assertTrue(frozen.degradedReason().contains("no read file atom"));
    }

    @Test
    void humanReadAtomGrantsReadFromTheRunUserId() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a007");
        UUID humanId = UUID.randomUUID();
        Workspace workspace = new Workspace("human");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/human");
        workspace.setAccess(Workspace.ACCESS_WRITE);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.USER, humanId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(GrantPrincipalPathResolver.USER, humanId, "action:read",
                                "fs:" + workspaceId)));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository,
                mock(WorkspaceAgentRepository.class),
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(humanId.toString(),
                        UUID.randomUUID().toString(), "HUMAN", UUID.randomUUID()));

        assertTrue(frozen.downgraded());
        assertEquals(1, frozen.roots().size());
        assertEquals("read", frozen.roots().get(0).access());
        assertEquals(workspaceId.toString(), frozen.roots().get(0).rootId());
    }

    @Test
    void humanRunWithMismatchedUserIdFailsClosed() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a008");
        UUID humanId = UUID.randomUUID();
        Workspace workspace = new Workspace("mismatch");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/mismatch");
        workspace.setAccess(Workspace.ACCESS_WRITE);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.USER, humanId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(GrantPrincipalPathResolver.USER, humanId, "action:write",
                                "fs:" + workspaceId)));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository,
                mock(WorkspaceAgentRepository.class),
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), "HUMAN", humanId));

        assertTrue(frozen.downgraded());
        assertTrue(frozen.roots().isEmpty(),
                "a HUMAN run whose admitted userId is not the principal must not borrow grants");
    }

    @Test
    void scopedFileAtomFromAnotherWorkspaceDoesNotGrantAccessHere() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a004");
        UUID otherWorkspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a005");
        UUID principalId = UUID.randomUUID();
        Workspace workspace = new Workspace("foreign-atom");
        workspace.setId(workspaceId);
        workspace.setHostPath("H:/zeotmp/task-1723/foreign");
        workspace.setAccess(Workspace.ACCESS_WRITE);

        WorkspaceRootRepository rootRepository = mock(WorkspaceRootRepository.class);
        when(rootRepository.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceId))
                .thenReturn(List.of());
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(java.util.Optional.of(workspace));
        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(principalId, "action:write", "fs:" + otherWorkspaceId)));
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("action:write", "fs:" + otherWorkspaceId))));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(),
                new ObjectMapper());

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), "AGENT", principalId));

        assertTrue(frozen.downgraded(), "a foreign-workspace file atom must not grant this workspace");
        assertTrue(frozen.roots().isEmpty(), "no read atom here means fail closed");
    }

    @Test
    void scopedWithWriteAtomRestoresPrimaryWriteAndDiffersFromWorkspace() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a003");
        UUID principalId = UUID.randomUUID();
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

        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        when(grantRepository.findScopedGrants(
                com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(
                        grant(principalId, "action:read", "fs:" + workspaceId),
                        grant(principalId, "action:write", "fs:" + workspaceId)));
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("action:read", "fs:" + workspaceId,
                                "action:write", "fs:" + workspaceId))));
        WorkspacePermissionRootsService service = new WorkspacePermissionRootsService(
                workspaceRepository, rootRepository, grantRepository, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(),
                new ObjectMapper());

        Session session = new Session(workspaceId.toString(),
                UUID.randomUUID().toString(), "workspace");
        session.setId(UUID.randomUUID());
        WorkspacePermissionRootsService.Subject subject =
                new WorkspacePermissionRootsService.Subject(session.getUserId(),
                        session.getId().toString(), "AGENT", principalId);

        WorkspacePermissionRootsService.FrozenRoots workspaceFrozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_WORKSPACE, subject);
        assertEquals("workspace", workspaceFrozen.isolation());
        assertEquals(2, workspaceFrozen.roots().size());
        assertEquals("write", workspaceFrozen.roots().get(0).access());
        assertEquals("read", workspaceFrozen.roots().get(1).access());
        assertFalse(workspaceFrozen.downgraded());

        WorkspacePermissionRootsService.FrozenRoots scopedFrozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED, subject);
        assertEquals("scoped", scopedFrozen.isolation());
        assertFalse(scopedFrozen.downgraded());
        assertEquals("write", scopedFrozen.roots().get(0).access());
        assertNotEquals(service.snapshot(workspaceFrozen), service.snapshot(scopedFrozen),
                "scoped and workspace snapshots must stay distinguishable");
    }

    private static AuthorizationGrant grant(UUID subject, String actionClass, String resource) {
        return grant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, subject, actionClass, resource);
    }

    private static AuthorizationGrant grant(String subjectType, UUID subject,
                                            String actionClass, String resource) {
        AuthorizationGrant row = new AuthorizationGrant();
        row.setId(UUID.randomUUID());
        row.setSubjectType(subjectType);
        row.setSubjectId(subject);
        row.setSource(com.cc01cc.p.xihe.cp.policy.GrantSources.ASSIGNED);
        row.setPermissions(atoms(actionClass, resource));
        return row;
    }

    private static ArrayNode atoms(String... actionThenResource) {
        ObjectMapper mapper = new ObjectMapper();
        ArrayNode atoms = mapper.createArrayNode();
        for (int i = 0; i + 1 < actionThenResource.length; i += 2) {
            atoms.addObject()
                    .put("actionClass", actionThenResource[i])
                    .put("resource", actionThenResource[i + 1]);
        }
        return atoms;
    }
}
