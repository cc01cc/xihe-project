package com.cc01cc.p.xihe.cp.workingroot;

import com.cc01cc.p.xihe.cp.chat.RunConfigFreeze;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.crossmodule.AbstractWireMockPgTest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkingRootService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2088: CP working-root foundation on real PostgreSQL.
 *
 * <p>These tests exercise the product services, not a mocked resolver: Workspace creation writes
 * independent root rows and an explicit default; Session writes validate the override; Run
 * admission freezes one root and one permission snapshot; continuation copies the snapshot; root
 * deletion is a 409 until default/Session/active-Run references are gone.</p>
 */
class WorkingRootFoundationIntegrationTest extends AbstractWireMockPgTest {

    @DynamicPropertySource
    static void runtimeUrl(DynamicPropertyRegistry registry) {
        registry.add("cp.mcp.runtime-url", () -> "http://localhost:" + wireMock.port());
    }

    @Autowired
    private WorkspaceService workspaceService;
    @Autowired
    private SessionService sessionService;
    @Autowired
    private RunConfigFreeze runConfigFreeze;
    @Autowired
    private WorkingRootService workingRootService;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private WorkspaceRootRepository workspaceRootRepository;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private ChatRunRepository chatRunRepository;

    @BeforeEach
    void stubRuntime() {
        wireMock.stubFor(post(urlEqualTo(
                "/internal/v1/runtime/capabilities/direct-attach/probe"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"contractVersion\":\"v1\",\"backendKind\":\"windows-host\","
                                + "\"backendRevision\":\"builtin\",\"maturity\":\"stable\","
                                + "\"executionMode\":\"windows-host\",\"available\":true}")));
        wireMock.stubFor(post(urlEqualTo("/internal/v1/runtime/workspaces"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"accepted\":true}")));
    }

    @Test
    void singleRootCreationUsesIndependentIdentityAndBecomesDefault() {
        Fixture fixture = createWorkspace("single", List.of(tempDir("single-a")), null);

        Workspace workspace = fixture.workspace();
        assertEquals(1, fixture.roots().size());
        WorkspaceRoot root = fixture.roots().get(0);
        assertNotEquals(workspace.getId(), root.getId(),
                "the first root must not reuse the workspace id");
        assertEquals(root.getId(), workspace.getDefaultWorkingRootId());
        assertEquals(PathKey.lexical(root.getHostPath()), workspace.getHostPath());
    }

    @Test
    void multiRootCreationRequiresAndHonoursExplicitDefaultPath() {
        String a = tempDir("multi-a");
        String b = tempDir("multi-b");
        Fixture fixture = createWorkspace("multi", List.of(a, b), b);

        WorkspaceRoot expected = fixture.roots().stream()
                .filter(root -> PathKey.sameLexical(root.getHostPath(), b))
                .findFirst()
                .orElseThrow();
        assertEquals(expected.getId(), fixture.workspace().getDefaultWorkingRootId());
        assertEquals(PathKey.lexical(expected.getHostPath()),
                fixture.workspace().getHostPath());
    }

    @Test
    void multiRootCreationWithoutDefaultFailsClosed() {
        String userId = newUser();
        CpApiException failure = assertThrows(CpApiException.class,
                () -> workspaceService.createWorkspaceWithRuntimeEnv(
                        "multi-missing", null, userId, null, null, "direct_attach", null,
                        roots(tempDir("missing-a"), tempDir("missing-b")), null,
                        "windows-host", null, null));
        assertEquals("DEFAULT_WORKING_ROOT_REQUIRED", failure.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
    }

    @Test
    void missingOrSoftDeletedDefaultRootNeverFallsBackToAnotherRoot() {
        String userId = newUser();
        Workspace workspace = new Workspace("missing-default-" + UUID.randomUUID());
        workspace.setStorageMode("direct_attach");
        workspace.setHostPath(tempDir("missing-default-host"));
        workspace.setExecutionMode("windows-host");
        workspace = workspaceRepository.saveAndFlush(workspace);
        Session session = newSession(userId, workspace.getId().toString(), null);

        CpApiException missing = assertThrows(CpApiException.class,
                () -> workingRootService.resolveForRun(session));
        assertEquals("WORKING_ROOT_REQUIRED", missing.getCode());

        WorkspaceRoot staleDefault = new WorkspaceRoot(UUID.randomUUID(), workspace.getId(), 0,
                tempDir("stale-default"), "system:test");
        staleDefault.setDeletedAt(Instant.now());
        workspaceRootRepository.saveAndFlush(staleDefault);
        workspace.setDefaultWorkingRootId(staleDefault.getId());
        workspaceRepository.saveAndFlush(workspace);

        CpApiException deleted = assertThrows(CpApiException.class,
                () -> workingRootService.resolveForRun(session));
        assertEquals("WORKING_ROOT_INVALID", deleted.getCode());
    }

    @Test
    void defaultRebindAndSessionInheritanceFollowTheAdmissionTimeRule() {
        String a = tempDir("bind-a");
        String b = tempDir("bind-b");
        Fixture fixture = createWorkspace("bind", List.of(a, b), a);
        WorkspaceRoot rootA = rootAt(fixture, a);
        WorkspaceRoot rootB = rootAt(fixture, b);
        Session inherited = newSession(fixture, null);
        Session overridden = newSession(fixture, rootA.getId());

        WorkingRootService.Resolved before = workingRootService.resolveForRun(inherited);
        assertEquals(rootA.getId(), before.rootId());
        assertEquals(WorkingRootService.SOURCE_WORKSPACE_DEFAULT, before.source());

        workspaceService.updateWorkspace(fixture.workspace().getId().toString(),
                fixture.userId(), null, null, null, rootB.getId().toString());

        WorkingRootService.Resolved afterDefault =
                workingRootService.resolveForRun(inherited);
        assertEquals(rootB.getId(), afterDefault.rootId());
        WorkingRootService.Resolved afterOverride =
                workingRootService.resolveForRun(overridden);
        assertEquals(rootA.getId(), afterOverride.rootId());
        assertEquals(WorkingRootService.SOURCE_SESSION_OVERRIDE, afterOverride.source());
    }

    @Test
    void sessionOverrideWriteValidatesWorkspaceActiveStateAndDirectory() {
        Fixture first = createWorkspace("override-owner", List.of(tempDir("override-a")), null);
        Fixture second = createWorkspace("override-other", List.of(tempDir("override-b")), null);
        Session session = newSession(first, null);

        CpApiException foreign = assertThrows(CpApiException.class,
                () -> sessionService.updateBinding(session.getId().toString(), first.userId(),
                        first.workspace().getId().toString(), null, null, null, null, null,
                        null, false, false, second.roots().get(0).getId().toString(), false));
        assertEquals("WORKING_ROOT_INVALID", foreign.getCode());

        WorkspaceRoot valid = first.roots().get(0);
        Session updated = sessionService.updateBinding(session.getId().toString(), first.userId(),
                first.workspace().getId().toString(), null, null, null, null, null,
                null, false, false, valid.getId().toString(), false);
        assertEquals(valid.getId(), updated.getWorkingRootId());

        Session cleared = sessionService.updateBinding(session.getId().toString(), first.userId(),
                first.workspace().getId().toString(), null, null, null, null, null,
                null, false, false, null, true);
        assertNull(cleared.getWorkingRootId());

        WorkspaceRoot softDeleted = first.roots().get(0);
        softDeleted.setDeletedAt(Instant.now());
        workspaceRootRepository.saveAndFlush(softDeleted);
        CpApiException deleted = assertThrows(CpApiException.class,
                () -> sessionService.updateBinding(session.getId().toString(), first.userId(),
                        first.workspace().getId().toString(), null, null, null, null, null,
                        null, false, false, softDeleted.getId().toString(), false));
        assertEquals("WORKING_ROOT_INVALID", deleted.getCode());
    }

    @Test
    void runAdmissionFreezesDefaultOrOverrideAndRejectsUnpermittedRoot() {
        Fixture fixture = createWorkspace("freeze", List.of(tempDir("freeze-a")), null);
        WorkspaceRoot root = fixture.roots().get(0);
        Session session = newSession(fixture, null);

        ChatRun run = newRun(session, fixture, "freeze-default");
        runConfigFreeze.freeze(run, session, "provider", "model", null, null, true, null);
        assertEquals(root.getId(), run.getWorkingRoot().getRootId());
        assertEquals(WorkingRootService.SOURCE_WORKSPACE_DEFAULT,
                run.getWorkingRoot().getSource());
        assertNotNull(run.getWorkingRoot().getResolvedAt());
        assertTrue(run.getPermissionSnapshot().path("roots").toString()
                .contains(root.getId().toString()));

        session.setIsolationMode(Session.ISOLATION_SCOPED);
        sessionRepository.saveAndFlush(session);
        ChatRun scoped = newRun(session, fixture, "freeze-scoped");
        CpApiException refused = assertThrows(CpApiException.class,
                () -> runConfigFreeze.freeze(scoped, session, "provider", "model",
                        null, null, true, null));
        assertEquals("WORKING_ROOT_NOT_PERMITTED", refused.getCode());
    }

    @Test
    void workspacelessRunFailsClosedWithWorkingRootRequired() {
        String userId = newUser();
        Session session = newSession(userId, null);
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                userId, null, "workspaceless", "hash", "p", "m", "none", "accepted");
        CpApiException failure = assertThrows(CpApiException.class,
                () -> runConfigFreeze.freeze(run, session, "p", "m", null, null, true, null));
        assertEquals("WORKING_ROOT_REQUIRED", failure.getCode());
    }

    @Test
    void continuationCopiesTheParentSnapshotAndRejectsMissingOrUnavailableRoot() {
        Fixture fixture = createWorkspace("continuation", List.of(tempDir("cont-a")), null);
        Session session = newSession(fixture, null);
        ChatRun parent = newRun(session, fixture, "cont-parent");
        runConfigFreeze.freeze(parent, session, "p", "m", null, null, true, null);

        ChatRun child = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                fixture.userId(), fixture.workspace().getId().toString(), "cont-child", "hash",
                "p", "m", "none", "accepted");
        RunConfigFreeze.inherit(child, parent);
        assertEquals(parent.getWorkingRoot().getRootId(), child.getWorkingRoot().getRootId());
        assertEquals(parent.getWorkingRoot().getHostPath(),
                child.getWorkingRoot().getHostPath());
        assertEquals(WorkingRootService.SOURCE_CONTINUATION,
                child.getWorkingRoot().getSource());
        assertNotNull(child.getWorkingRoot().getResolvedAt());

        ChatRun noSnapshot = new ChatRun();
        CpApiException missing = assertThrows(CpApiException.class,
                () -> RunConfigFreeze.inherit(new ChatRun(), noSnapshot));
        assertEquals("WORKING_ROOT_SNAPSHOT_MISSING", missing.getCode());

        ChatRun broken = copySnapshot(parent);
        broken.getWorkingRoot().setHostPath(Path.of(
                tempDir("deleted-parent"), "missing").toString());
        CpApiException unavailable = assertThrows(CpApiException.class,
                () -> RunConfigFreeze.inherit(new ChatRun(), broken));
        assertEquals("WORKING_ROOT_UNAVAILABLE", unavailable.getCode());
    }

    @Test
    void rootDeletionRefusesDefaultSessionAndActiveRunThenAllowsIt() {
        String a = tempDir("delete-a");
        String b = tempDir("delete-b");
        Fixture fixture = createWorkspace("delete", List.of(a, b), a);
        WorkspaceRoot rootA = rootAt(fixture, a);
        WorkspaceRoot rootB = rootAt(fixture, b);
        String workspaceId = fixture.workspace().getId().toString();

        CpApiException defaultInUse = assertThrows(CpApiException.class,
                () -> workspaceService.deleteRoot(workspaceId, rootA.getId().toString(),
                        fixture.userId()));
        assertEquals("DEFAULT_WORKING_ROOT_IN_USE", defaultInUse.getCode());

        Session session = newSession(fixture, rootB.getId());
        sessionRepository.saveAndFlush(session);
        CpApiException sessionInUse = assertThrows(CpApiException.class,
                () -> workspaceService.deleteRoot(workspaceId, rootB.getId().toString(),
                        fixture.userId()));
        assertEquals("SESSION_WORKING_ROOT_IN_USE", sessionInUse.getCode());

        session.setWorkingRootId(null);
        sessionRepository.saveAndFlush(session);
        ChatRun active = newRun(session, fixture, "delete-active");
        active.getWorkingRoot().setRootId(rootB.getId());
        active.getWorkingRoot().setHostPath(rootB.getHostPath());
        active.getWorkingRoot().setSource(WorkingRootService.SOURCE_WORKSPACE_DEFAULT);
        active.getWorkingRoot().setResolvedAt(Instant.now());
        chatRunRepository().saveAndFlush(active);
        CpApiException runInUse = assertThrows(CpApiException.class,
                () -> workspaceService.deleteRoot(workspaceId, rootB.getId().toString(),
                        fixture.userId()));
        assertEquals("ROOT_IN_USE", runInUse.getCode());

        active.setStatus("cancelled");
        chatRunRepository().saveAndFlush(active);
        workspaceService.deleteRoot(workspaceId, rootB.getId().toString(), fixture.userId());
        assertNotNull(workspaceRootRepository.findById(rootB.getId()).orElseThrow().getDeletedAt());
    }

    @Test
    void legacyWorkspaceIdRootIsNotProtectedByPrimarySemantics() {
        Fixture fixture = createWorkspace("legacy-id", List.of(tempDir("legacy-a")), null);
        String workspaceId = fixture.workspace().getId().toString();
        WorkspaceRoot legacy = new WorkspaceRoot(fixture.workspace().getId(),
                fixture.workspace().getId(), 1, tempDir("legacy-b"), "system:test");
        legacy.setAccess(WorkspaceRoot.ACCESS_WRITE);
        workspaceRootRepository.saveAndFlush(legacy);

        workspaceService.deleteRoot(workspaceId, workspaceId, fixture.userId());
        assertNotNull(workspaceRootRepository.findById(fixture.workspace().getId())
                .orElseThrow().getDeletedAt());
    }

    // ---------------------------------------------------------------- helpers

    private Fixture createWorkspace(String name, List<String> paths, String defaultRootPath) {
        String userId = newUser();
        Workspace workspace = workspaceService.createWorkspaceWithRuntimeEnv(
                name, null, userId, null, null, "direct_attach", null,
                roots(paths.toArray(String[]::new)), defaultRootPath, "windows-host", null, null);
        List<WorkspaceRoot> roots = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(workspace.getId());
        return new Fixture(workspace, userId, roots);
    }

    private Session newSession(Fixture fixture, UUID workingRootId) {
        return newSession(fixture.userId(), fixture.workspace().getId().toString(),
                workingRootId);
    }

    private Session newSession(String userId, UUID workingRootId) {
        return newSession(userId, null, workingRootId);
    }

    private Session newSession(String userId, String workspaceId, UUID workingRootId) {
        Session session = new Session(workspaceId, userId, "wr-" + UUID.randomUUID());
        session.setId(UUID.randomUUID());
        session.setWorkingRootId(workingRootId);
        session.setConfigSnapshot(objectMapper.createObjectNode());
        return sessionRepository.saveAndFlush(session);
    }

    private ChatRun newRun(Session session, Fixture fixture, String idempotencyKey) {
        return new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                fixture.userId(), fixture.workspace().getId().toString(), idempotencyKey,
                "hash", "p", "m", "none", "accepted");
    }

    private ChatRun copySnapshot(ChatRun source) {
        ChatRun copy = new ChatRun();
        copy.getWorkingRoot().setRootId(source.getWorkingRoot().getRootId());
        copy.getWorkingRoot().setHostPath(source.getWorkingRoot().getHostPath());
        copy.getWorkingRoot().setSource(source.getWorkingRoot().getSource());
        copy.getWorkingRoot().setResolvedAt(source.getWorkingRoot().getResolvedAt());
        return copy;
    }

    private com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository chatRunRepository() {
        return chatRunRepository;
    }

    private String newUser() {
        User user = userRepository.save(new User(
                "wr-" + UUID.randomUUID() + "@test.local", "x", "WR"));
        return user.getId().toString();
    }

    private static List<Map<String, String>> roots(String... paths) {
        List<Map<String, String>> roots = new ArrayList<>();
        for (String path : paths) {
            roots.add(Map.of("path", path));
        }
        return roots;
    }

    private static WorkspaceRoot rootAt(Fixture fixture, String path) {
        return fixture.roots().stream()
                .filter(root -> PathKey.sameLexical(root.getHostPath(), path))
                .findFirst()
                .orElseThrow();
    }

    private static String tempDir(String prefix) {
        try {
            return Files.createTempDirectory("task2088-" + prefix)
                    .toAbsolutePath().toString();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("cannot create test directory", failure);
        }
    }

    private record Fixture(Workspace workspace, String userId, List<WorkspaceRoot> roots) {
    }
}
