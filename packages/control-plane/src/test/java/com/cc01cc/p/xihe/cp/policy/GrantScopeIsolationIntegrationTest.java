package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrantScopeIsolationIntegrationTest extends AbstractIntegrationTest {
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private GrantPresetRepository accessRoleRepository;
    @Autowired
    private GrantPresetBindingRepository bindingRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private PresetGrantMaterializer materializer;
    @Autowired
    private GrantAuthorizationService grantAuthorizationService;
    @Autowired
    private AuthzContext authzContext;
    @Test
    void workspaceBindingInADoesNotAuthorizeB() {
        Fixture fixture = fixture("isolation");
        UUID editorRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.WS_EDITOR)
                .orElseThrow().getId();
        bindingRepository.save(new GrantPresetBinding(editorRoleId, "user", fixture.userId(),
                AccessScope.WORKSPACE, fixture.workspaceA(), fixture.userId()));
        materializer.materializeSubject("user", fixture.userId(), fixture.userId(), null);
        assertTrue(grantAuthorizationService.allowsUserOnly(
                        request("read", "notes/today.md", fixture.userId(), fixture.workspaceA())),
                "WS_EDITOR in workspace A authorizes a read inside A");
        assertFalse(grantAuthorizationService.allowsUserOnly(
                        request("read", "notes/today.md", fixture.userId(), fixture.workspaceB())),
                "the same binding must not authorize workspace B (V11)");
        List<AuthorizationGrant> roleRows = grantRepository
                .findBySubjectTypeAndSubjectIdAndSource("user", fixture.userId(),
                        GrantSources.ASSIGNED);
        assertEquals(PresetAtomExpectations.materializedAtomCount(SystemGrantPresetCatalog.WS_EDITOR),
                roleRows.size(), "WS_EDITOR materializes one row per catalog action atom");
        roleRows.forEach(row -> {
            assertEquals("workspace", row.getScopeType());
            assertEquals(fixture.workspaceA(), row.getScopeId(),
                    "the scope is visible in SQL, not only in the binding table");
        });
        assertTrue(grantRepository.findScopedGrants("user", fixture.userId(),
                        GrantSources.EVALUATION_SOURCES, fixture.workspaceB()).isEmpty(),
                "B sees none of A's materialized rows");
        assertEquals(PresetAtomExpectations.materializedAtomCount(SystemGrantPresetCatalog.WS_EDITOR),
                grantRepository.findScopedGrants("user", fixture.userId(),
                        GrantSources.EVALUATION_SOURCES, fixture.workspaceA()).size());
    }
    @Test
    void instanceScopeRowsParticipateInEveryWorkspaceRequest() {
        Fixture fixture = fixture("instance");
        workspaceFixture.bindWorkspaceRole(fixture.workspaceA().toString(),
                fixture.userId().toString(), WorkspaceRole.VIEWER);
        workspaceFixture.bindWorkspaceRole(fixture.workspaceB().toString(),
                fixture.userId().toString(), WorkspaceRole.VIEWER);
        UUID userRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.USER)
                .orElseThrow().getId();
        bindingRepository.save(new GrantPresetBinding(userRoleId, "user", fixture.userId(),
                AccessScope.INSTANCE, null, fixture.userId()));
        materializer.materializeSubject("user", fixture.userId(), fixture.userId(), null);
        assertTrue(grantAuthorizationService.allowsUserOnly(
                        request("read", "notes/a.md", fixture.userId(), fixture.workspaceA())),
                "instance-scope rows always participate");
        assertTrue(grantAuthorizationService.allowsUserOnly(
                        request("write", "notes/b.md", fixture.userId(), fixture.workspaceB())),
                "and they participate in a second workspace request too");
        assertFalse(grantAuthorizationService.allowsUserOnly(
                        request("credential_use", "credential:" + UUID.randomUUID(),
                                fixture.userId(), fixture.workspaceA())),
                "the instance USER role carries no credential atom");
        assertEquals(seedAtomCount(SystemGrantPresetCatalog.USER), grantRepository.findScopedGrants(
                        "user", fixture.userId(), GrantSources.EVALUATION_SOURCES, fixture.workspaceB()).stream()
                        .filter(row -> AccessScope.INSTANCE.equals(row.getScopeType()))
                        .count(),
                "one row per USER action atom, all instance-scoped");
    }
    private static long seedAtomCount(String roleName) {
        return SystemGrantPresetCatalog.presetSeeds().stream()
                .filter(seed -> roleName.equals(seed.name()))
                .findFirst()
                .orElseThrow()
                .atoms().size();
    }
    @Test
    void superAdminInstanceBindingMaterializesAllActionAtomsButNoCapabilityAtoms() {
        Fixture fixture = fixture("capability");
        UUID superRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow().getId();
        GrantPresetBinding binding = bindingRepository.save(new GrantPresetBinding(superRoleId, "user",
                fixture.userId(), AccessScope.INSTANCE, null, fixture.userId()));
        materializer.materializeSubject("user", fixture.userId(), fixture.userId(), null);
        List<AuthorizationGrant> rows = grantRepository
                .findBySubjectTypeAndSubjectIdAndSource("user", fixture.userId(), GrantSources.ASSIGNED);
        assertEquals(PermissionAtomCatalog.actionAtoms().size()
                        + SystemGrantPresetCatalog.mcpCeilingAtoms().size(), rows.size(),
                "SUPER_ADMIN materializes its full action atom set plus the task-870 mcp:* "
                        + "ceiling (design #27 makes the workspace usage atoms instance-bindable)");
        for (AuthorizationGrant row : rows) {
            String atom = row.getPermissions().get(0).get("actionClass").asText();
            assertFalse(PermissionAtomCatalog.isCapabilityAtom(atom),
                    "capability atom reached grants: " + atom);
            assertTrue(PermissionAtomCatalog.isActionAtom(atom),
                    "every materialized atom must be evaluable: " + atom);
        }
        assertTrue(authzContext.isInstanceSuper(fixture.userId()),
                "the same binding resolves cap:instance:super at authentication time");
        assertTrue(authzContext.isInstanceAdmin(fixture.userId()));
        assertTrue(authzContext.canWorkspaceAdmin(fixture.userId(), fixture.workspaceA()),
                "SUPER_ADMIN owns workspace:admin at instance scope (every workspace)");
        assertTrue(authzContext.canWorkspaceAdmin(fixture.userId(), fixture.workspaceB()));
        bindingRepository.delete(binding);
        materializer.materializeSubject("user", fixture.userId(), fixture.userId(), null);
        assertTrue(grantRepository.findBySubjectTypeAndSubjectIdAndSource("user", fixture.userId(),
                GrantSources.ASSIGNED).isEmpty(), "losing the binding clears the materialized rows");
        assertFalse(authzContext.isInstanceSuper(fixture.userId()),
                "the materializer invalidates the capability cache for user subjects");
    }
    @Test
    void instanceOnlyAtomsCannotBeBoundInAWorkspace() {
        Fixture fixture = fixture("mismatch");
        UUID adminRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow().getId();
        bindingRepository.save(new GrantPresetBinding(adminRoleId, "user", fixture.userId(),
                AccessScope.WORKSPACE, fixture.workspaceA(), fixture.userId()));
        com.cc01cc.p.xihe.cp.config.CpApiException failure = org.junit.jupiter.api.Assertions
                .assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                        () -> materializer.materializeSubject("user", fixture.userId(),
                                fixture.userId(), null));
        assertEquals("ROLE_SCOPE_MISMATCH", failure.getCode(),
                "V14 / decision #27: instance-only atoms (instance:admin) in a workspace binding");
        assertTrue(grantRepository.findBySubjectTypeAndSubjectIdAndSource("user", fixture.userId(),
                GrantSources.ASSIGNED).isEmpty(), "nothing is materialized when validation fails");
    }
    private record Fixture(UUID userId, UUID workspaceA, UUID workspaceB) {
    }
    private Fixture fixture(String tag) {
        User user = userRepository.save(new User("scope-" + tag + "-" + UUID.randomUUID()
                + "@test.local", "hash", "Scope " + tag));
        Workspace workspaceA = workspaceFixture.createWorkspace("scope-" + tag + "-a");
        Workspace workspaceB = workspaceFixture.createWorkspace("scope-" + tag + "-b");
        return new Fixture(user.getId(), workspaceA.getId(), workspaceB.getId());
    }
    private static PolicyRequest request(String actionClass, String resource, UUID userId,
                                         UUID workspaceId) {
        return new PolicyRequest("probe_tool", List.of(actionClass), List.of(resource),
                ToolShape.STRUCTURED, userId.toString(), workspaceId.toString(), null, null, null);
    }
}
