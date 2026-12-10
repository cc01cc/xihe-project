package com.cc01cc.p.xihe.cp.workspace.service;


import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1723/task-2088: CP-side declared roots, access axis and `.git` handling.
 *
 * <p>The Workspace host path is only a projection of the default root. Every test seeds real
 * {@link WorkspaceRoot} rows, whose independent ids are the only stable root identities.</p>
 */
class WorkspacePermissionRootsServiceTest {

    @Test
    void declaredRootsCarryAccessAndGitOnlyWhenPresent() throws Exception {
        Path workspacePath = Files.createTempDirectory("task1723-ws");
        WorkspaceFixture fixture = primaryWorkspace(
                "00000000-0000-0000-0000-00000000a001", "root-test",
                workspacePath.toString(), Workspace.ACCESS_READ);
        WorkspacePermissionRootsService service = service(fixture);

        List<WorkspacePermissionRootsService.Root> withoutGit =
                service.declaredRoots(fixture.workspace().getId().toString());
        assertEquals(1, withoutGit.size());
        assertEquals(fixture.root().getId().toString(), withoutGit.get(0).rootId());
        assertEquals("read", withoutGit.get(0).access());

        Files.createDirectory(workspacePath.resolve(".git"));
        List<WorkspacePermissionRootsService.Root> withGit =
                service.declaredRoots(fixture.workspace().getId().toString());
        assertEquals(2, withGit.size());
        assertEquals(fixture.root().getId() + ":git", withGit.get(1).rootId());
        assertEquals("read", withGit.get(1).access(),
                "the .git root follows its owning root access");
    }

    @Test
    void scopedWithoutWriteAtomDemotesWorkingRootAndDropsGit() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a002");
        UUID principalId = UUID.randomUUID();
        Path workspacePath = Files.createTempDirectory("task1723-scoped");
        Files.createDirectory(workspacePath.resolve(".git"));
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "scoped-test", workspacePath.toString(),
                Workspace.ACCESS_WRITE);
        AuthorizationGrantRepository grants = grantRepository(workspaceId, principalId,
                grant(principalId, "action:read", "fs:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                agentRepository(workspaceId, principalId,
                        atoms("action:read", "fs:" + workspaceId)));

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
        assertEquals(fixture.root().getId().toString(), frozen.roots().get(0).rootId());
        assertEquals("read", frozen.roots().get(0).access());
        assertTrue(frozen.roots().stream().noneMatch(root -> root.rootId().endsWith(":git")));
        assertEquals("scoped", frozen.isolation());
    }

    @Test
    void scopedWithoutWriteAtomAlsoDemotesAdditionalRoots() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a009");
        UUID principalId = UUID.randomUUID();
        Path workspacePath = Files.createTempDirectory("task1723-additional");
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "additional", workspacePath.toString(),
                Workspace.ACCESS_WRITE,
                declaredRoot(workspaceId, 1,
                        workspacePath.resolve("read-write-root").toString(),
                        WorkspaceRoot.ACCESS_WRITE));
        fixture.workspace().setExecutionMode("windows-host");
        AuthorizationGrantRepository grants = grantRepository(workspaceId, principalId,
                grant(principalId, "action:read", "fs:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                agentRepository(workspaceId, principalId,
                        atoms("action:read", "fs:" + workspaceId)));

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
    void gitRootUsesItsOwningRootAccessInsteadOfAlwaysWriting() throws Exception {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a010");
        Path workspacePath = Files.createTempDirectory("task1723-git-access");
        Files.createDirectory(workspacePath.resolve(".git"));
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "git-access", workspacePath.toString(),
                Workspace.ACCESS_READ);

        var roots = service(fixture).declaredRoots(workspaceId.toString());

        assertEquals(2, roots.size());
        assertEquals("read", roots.get(1).access());
    }

    @Test
    void scopedWithoutAnyReadOrWriteAtomFailsClosed() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a006");
        UUID principalId = UUID.randomUUID();
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "closed",
                "H:/zeotmp/task-1723/closed", Workspace.ACCESS_WRITE);
        AuthorizationGrantRepository grants = grantRepository(workspaceId, principalId,
                grant(principalId, "action:write", "workspace:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                agentRepository(workspaceId, principalId,
                        atoms("action:write", "fs:" + workspaceId)));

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
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "human",
                "H:/zeotmp/task-1723/human", Workspace.ACCESS_WRITE);
        AuthorizationGrantRepository grants = grantRepository(
                GrantPrincipalPathResolver.USER, humanId,
                grant(GrantPrincipalPathResolver.USER, humanId, "action:read",
                        "fs:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                mock(WorkspaceAgentRepository.class));

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(humanId.toString(),
                        UUID.randomUUID().toString(), "HUMAN", UUID.randomUUID()));

        assertTrue(frozen.downgraded());
        assertEquals(1, frozen.roots().size());
        assertEquals("read", frozen.roots().get(0).access());
        assertEquals(fixture.root().getId().toString(), frozen.roots().get(0).rootId());
    }

    @Test
    void humanRunWithMismatchedUserIdFailsClosed() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a008");
        UUID humanId = UUID.randomUUID();
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "mismatch",
                "H:/zeotmp/task-1723/mismatch", Workspace.ACCESS_WRITE);
        AuthorizationGrantRepository grants = grantRepository(
                GrantPrincipalPathResolver.USER, humanId,
                grant(GrantPrincipalPathResolver.USER, humanId, "action:write",
                        "fs:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                mock(WorkspaceAgentRepository.class));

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
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "foreign-atom",
                "H:/zeotmp/task-1723/foreign", Workspace.ACCESS_WRITE);
        AuthorizationGrantRepository grants = grantRepository(workspaceId, principalId,
                grant(principalId, "action:write", "fs:" + otherWorkspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                agentRepository(workspaceId, principalId,
                        atoms("action:write", "fs:" + otherWorkspaceId)));

        WorkspacePermissionRootsService.FrozenRoots frozen = service.freeze(
                workspaceId.toString(), Session.ISOLATION_SCOPED,
                new WorkspacePermissionRootsService.Subject(UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), "AGENT", principalId));

        assertTrue(frozen.downgraded(),
                "a foreign-workspace file atom must not grant this workspace");
        assertTrue(frozen.roots().isEmpty(), "no read atom here means fail closed");
    }

    @Test
    void scopedWithWriteAtomKeepsDeclaredAccessAndDiffersFromWorkspace() {
        UUID workspaceId = UUID.fromString("00000000-0000-0000-0000-00000000a003");
        UUID principalId = UUID.randomUUID();
        WorkspaceFixture fixture = primaryWorkspace(
                workspaceId.toString(), "workspace-test",
                "H:/zeotmp/task-1723/workspace", Workspace.ACCESS_WRITE,
                declaredRoot(workspaceId, 1, "H:/zeotmp/task-1723/read-only",
                        WorkspaceRoot.ACCESS_READ));
        AuthorizationGrantRepository grants = grantRepository(workspaceId, principalId,
                grant(principalId, "action:read", "fs:" + workspaceId),
                grant(principalId, "action:write", "fs:" + workspaceId));
        WorkspacePermissionRootsService service = service(fixture, grants,
                agentRepository(workspaceId, principalId,
                        atoms("action:read", "fs:" + workspaceId,
                                "action:write", "fs:" + workspaceId)));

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

    private static WorkspaceFixture primaryWorkspace(
            String workspaceId, String name, String hostPath, String access,
            WorkspaceRoot... additional) {
        UUID workspaceUuid = UUID.fromString(workspaceId);
        Workspace workspace = new Workspace(name);
        workspace.setId(workspaceUuid);
        workspace.setHostPath(hostPath);
        workspace.setAccess(access);
        WorkspaceRoot root = declaredRoot(workspaceUuid, 0, hostPath, access);
        workspace.setDefaultWorkingRootId(root.getId());

        List<WorkspaceRoot> rows = new ArrayList<>();
        rows.add(root);
        rows.addAll(List.of(additional));
        WorkspaceRootRepository roots = mock(WorkspaceRootRepository.class);
        when(roots.findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspaceUuid))
                .thenReturn(rows);
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findByIdAndDeletedAtIsNull(workspaceUuid))
                .thenReturn(java.util.Optional.of(workspace));
        return new WorkspaceFixture(workspace, root, rows, roots, workspaces);
    }

    private static WorkspaceRoot declaredRoot(
            UUID workspaceId, int position, String hostPath, String access) {
        WorkspaceRoot root = new WorkspaceRoot(UUID.randomUUID(), workspaceId, position,
                hostPath, "system:test");
        root.setAccess(access);
        return root;
    }

    private static WorkspacePermissionRootsService service(WorkspaceFixture fixture) {
        return service(fixture, mock(AuthorizationGrantRepository.class),
                mock(WorkspaceAgentRepository.class));
    }

    private static WorkspacePermissionRootsService service(
            WorkspaceFixture fixture, AuthorizationGrantRepository grants,
            WorkspaceAgentRepository agents) {
        return new WorkspacePermissionRootsService(
                fixture.workspaces(), fixture.roots(), grants, agents,
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                new GrantIntersectionEvaluator(), new ObjectMapper());
    }

    private static AuthorizationGrantRepository grantRepository(
            UUID workspaceId, UUID principalId, AuthorizationGrant... grants) {
        return grantRepository(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                workspaceId, principalId, grants);
    }

    private static AuthorizationGrantRepository grantRepository(
            String subjectType, UUID subjectId, AuthorizationGrant... grants) {
        AuthorizationGrantRepository repository = mock(AuthorizationGrantRepository.class);
        when(repository.findScopedGrants(
                org.mockito.ArgumentMatchers.eq(subjectType),
                org.mockito.ArgumentMatchers.eq(subjectId),
                org.mockito.ArgumentMatchers.anyCollection(),
                org.mockito.ArgumentMatchers.any(UUID.class)))
                .thenReturn(List.of(grants));
        return repository;
    }

    private static AuthorizationGrantRepository grantRepository(
            String subjectType, UUID workspaceId, UUID subjectId,
            AuthorizationGrant... grants) {
        AuthorizationGrantRepository repository = mock(AuthorizationGrantRepository.class);
        when(repository.findScopedGrants(
                subjectType, subjectId,
                com.cc01cc.p.xihe.cp.policy.GrantSources.EVALUATION_SOURCES,
                workspaceId)).thenReturn(List.of(grants));
        return repository;
    }

    private static WorkspaceAgentRepository agentRepository(
            UUID workspaceId, UUID principalId, ArrayNode permissions) {
        WorkspaceAgentRepository agents = mock(WorkspaceAgentRepository.class);
        when(agents.findById(new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(
                principalId, workspaceId))).thenReturn(java.util.Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        permissions)));
        return agents;
    }

    private static AuthorizationGrant grant(
            UUID subject, String actionClass, String resource) {
        return grant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, subject, actionClass, resource);
    }

    private static AuthorizationGrant grant(
            String subjectType, UUID subject, String actionClass, String resource) {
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

    private record WorkspaceFixture(
            Workspace workspace, WorkspaceRoot root, List<WorkspaceRoot> rows,
            WorkspaceRootRepository roots, WorkspaceRepository workspaces) {
    }
}
