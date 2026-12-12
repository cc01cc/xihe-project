package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PresetUpdateBindingConcurrencyMatrixTest extends AbstractIntegrationTest {
    private static final String READ = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_READ);
    private static final String UWR = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME);
    private static final String WS_ADMIN = PermissionAtomCatalog.CAP_WORKSPACE_ADMIN;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private GrantPresetAdminService roleAdmin;
    @Autowired private BindingAdminService bindingAdmin;
    @Autowired private AuthzContext authzContext;
    @Autowired private JdbcTemplate jdbcTemplate;
    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }
    @Test
    void userBindingRaceAcrossWorkspacesNeverMaterialisesTheAtomTheAuthorLacksThere() throws Exception {
        User author = newUser("mtw");
        User custodian = newUser("mtwc");
        User holderA = newUser("mtwha");
        User holderB = newUser("mtwhb");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mt-ws-a", author.getId().toString());
        Workspace workspaceB = workspaceFixture.createOwnedWorkspace("mt-ws-b", custodian.getId().toString());
        GrantPreset instanceAuthority = newRole("MTAUTHI", List.of(ToolFaceRegistry.ACTION_MANAGE_ROLES));
        bindRole(instanceAuthority.getId(), author.getId(), AccessScope.instance());
        GrantPreset workspaceAuthority = newRole("MTAUTHW",
                List.of(READ, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS));
        bindRole(workspaceAuthority.getId(), author.getId(), AccessScope.workspace(workspaceB.getId()));
        GrantPreset role = newRole("MTW", List.of(READ));
        bindRole(role.getId(), holderA.getId(), AccessScope.workspace(workspaceA.getId()));
        List<GrantPresetAdminViews.BindingInput> desiredInB = List.of(
                new GrantPresetAdminViews.BindingInput("user", custodian.getId(),
                        workspaceOwnerRoleId()),
                new GrantPresetAdminViews.BindingInput("user", author.getId(), workspaceAuthority.getId()),
                new GrantPresetAdminViews.BindingInput("user", holderB.getId(), role.getId()));
        int permissionsBefore = permissionsOf(role.getId());
        RaceOutcome outcome = race(
                () -> {
                    actAs(author);
                    roleAdmin.update(role.getId(),
                            new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, UWR)));
                },
                () -> {
                    actAs(author);
                    bindingAdmin.replace(AccessScope.WORKSPACE, workspaceB.getId().toString(),
                            desiredInB);
                });
        assertExactlyOneDenied(outcome, "update ∥ user-bind(A→B)");
        boolean updateWon = outcome.updateFailure() == null;
        List<String> roleAtoms = atomsOf(role.getId());
        assertFalse(grantAtoms(holderB.getId(), AccessScope.WORKSPACE, workspaceB.getId()).contains(UWR),
                "the atom the author holds only in A must never be materialized in B");
        if (updateWon) {
            assertTrue(roleAtoms.contains(UWR), "the winning update must have committed: " + roleAtoms);
            assertEquals(permissionsBefore + 1, permissionsOf(role.getId()));
            assertEquals(0L, bindingsOfRoleInScope(role.getId(), AccessScope.WORKSPACE, workspaceB.getId()),
                    "the refused bind writes no role_binding row");
            assertEquals(Set.of(), Set.copyOf(
                            grantAtoms(holderB.getId(), AccessScope.WORKSPACE, workspaceB.getId())),
                    "the refused bind writes no grants row");
            assertFalse(grantAtoms(holderA.getId(), AccessScope.WORKSPACE, workspaceA.getId()).contains(UWR),
                    "R39: the winning update changes the template only, never a holder's rows");
        } else {
            assertEquals(List.of(READ), roleAtoms,
                    "the refused update writes nothing to grant_preset_atoms");
            assertEquals(1L, bindingsOfRoleInScope(role.getId(), AccessScope.WORKSPACE, workspaceB.getId()),
                    "the winning bind wrote exactly one role_binding row");
            assertEquals(Set.of(READ), Set.copyOf(
                    grantAtoms(holderB.getId(), AccessScope.WORKSPACE, workspaceB.getId())));
        }
    }
    @Test
    void instanceScopeRaceNeverMaterialisesTheWorkspaceOnlyAtomAtTheInstance() throws Exception {
        User author = newUser("mti");
        User holderA = newUser("mtiha");
        User holderB = newUser("mtihb");
        User root = newUser("mtiroot");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mt-inst-a", author.getId().toString());
        UUID superAdminRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow().getId();
        bindRole(superAdminRoleId, root.getId(), AccessScope.instance());
        GrantPreset instanceAuthority = newRole("MTAUTHI",
                List.of(READ, ToolFaceRegistry.ACTION_MANAGE_ROLES));
        bindRole(instanceAuthority.getId(), author.getId(), AccessScope.instance());
        GrantPreset role = newRole("MTI", List.of(READ));
        bindRole(role.getId(), holderA.getId(), AccessScope.workspace(workspaceA.getId()));
        List<GrantPresetAdminViews.BindingInput> desiredAtInstance = List.of(
                new GrantPresetAdminViews.BindingInput("user", root.getId(), superAdminRoleId),
                new GrantPresetAdminViews.BindingInput("user", author.getId(), instanceAuthority.getId()),
                new GrantPresetAdminViews.BindingInput("user", holderB.getId(), role.getId()));
        int permissionsBefore = permissionsOf(role.getId());
        RaceOutcome outcome = race(
                () -> {
                    actAs(author);
                    roleAdmin.update(role.getId(),
                            new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, UWR)));
                },
                () -> {
                    actAs(author);
                    bindingAdmin.replace(AccessScope.INSTANCE, null, desiredAtInstance);
                });
        assertExactlyOneDenied(outcome, "update ∥ user-bind(workspace A → instance)");
        boolean updateWon = outcome.updateFailure() == null;
        List<String> roleAtoms = atomsOf(role.getId());
        assertFalse(grantAtoms(holderB.getId(), AccessScope.INSTANCE, null).contains(UWR),
                "an instance-scope grant must never carry a workspace-only hold of the author");
        if (updateWon) {
            assertTrue(roleAtoms.contains(UWR), "the winning update committed: " + roleAtoms);
            assertEquals(permissionsBefore + 1, permissionsOf(role.getId()));
            assertEquals(0L, bindingsOfRoleInScope(role.getId(), AccessScope.INSTANCE, null),
                    "the refused instance bind writes no role_binding row");
            assertEquals(Set.of(), Set.copyOf(grantAtoms(holderB.getId(), AccessScope.INSTANCE, null)));
        } else {
            assertEquals(List.of(READ), roleAtoms,
                    "the refused update writes nothing to grant_preset_atoms");
            assertEquals(1L, bindingsOfRoleInScope(role.getId(), AccessScope.INSTANCE, null),
                    "the winning instance bind wrote exactly one role_binding row");
            assertEquals(Set.of(READ), Set.copyOf(grantAtoms(holderB.getId(), AccessScope.INSTANCE, null)));
        }
    }
    @Test
    void capabilityAtomRaceIsRefusedAndNeverBecomesEffectiveInTheOtherWorkspace() throws Exception {
        User author = newUser("mtc");
        User custodian = newUser("mtcc");
        User holderA = newUser("mtcha");
        User holderB = newUser("mtchb");
        User holderC = newUser("mtchc");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mt-cap-a", author.getId().toString());
        Workspace workspaceB = workspaceFixture.createOwnedWorkspace("mt-cap-b", custodian.getId().toString());
        GrantPreset instanceAuthority = newRole("MTAUTHI", List.of(ToolFaceRegistry.ACTION_MANAGE_ROLES));
        bindRole(instanceAuthority.getId(), author.getId(), AccessScope.instance());
        GrantPreset workspaceAuthority = newRole("MTAUTHW",
                List.of(READ, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS));
        bindRole(workspaceAuthority.getId(), author.getId(), AccessScope.workspace(workspaceB.getId()));
        GrantPreset role = newRole("MTC", List.of(READ));
        bindRole(role.getId(), holderA.getId(), AccessScope.workspace(workspaceA.getId()));
        bindRole(role.getId(), holderB.getId(), AccessScope.workspace(workspaceB.getId()));
        List<GrantPresetAdminViews.BindingInput> desiredInB = List.of(
                new GrantPresetAdminViews.BindingInput("user", custodian.getId(),
                        workspaceOwnerRoleId()),
                new GrantPresetAdminViews.BindingInput("user", author.getId(), workspaceAuthority.getId()),
                new GrantPresetAdminViews.BindingInput("user", holderB.getId(), role.getId()),
                new GrantPresetAdminViews.BindingInput("user", holderC.getId(), role.getId()));
        long permissionsBefore = permissionsOf(role.getId());
        long bindingsBefore = bindingsOfRole(role.getId());
        RaceOutcome outcome = race(
                () -> {
                    actAs(author);
                    roleAdmin.update(role.getId(),
                            new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, WS_ADMIN)));
                },
                () -> {
                    actAs(author);
                    bindingAdmin.replace(AccessScope.WORKSPACE, workspaceB.getId().toString(),
                            desiredInB);
                });
        assertNotNull(outcome.updateFailure(),
                "the capability update must be refused: the author does not hold workspace:admin in B");
        assertPrivilegeEscalation(outcome.updateFailure());
        assertTrue(String.valueOf(outcome.updateFailure().getMessage()).contains(WS_ADMIN),
                "the refusal names the capability atom: " + outcome.updateFailure().getMessage());
        assertNull(outcome.bindFailure(),
                "the concurrent bind only grants read, which the author holds in B: "
                        + outcome.bindFailure());
        assertEquals(permissionsBefore, permissionsOf(role.getId()),
                "the refused capability update writes nothing to grant_preset_atoms");
        assertEquals(List.of(READ), atomsOf(role.getId()));
        assertEquals(bindingsBefore + 1L, bindingsOfRole(role.getId()),
                "the concurrent bind added exactly one row");
        assertEquals(Set.of(READ), Set.copyOf(
                grantAtoms(holderC.getId(), AccessScope.WORKSPACE, workspaceB.getId())));
        authzContext.invalidate(holderB.getId());
        authzContext.invalidate(holderC.getId());
        assertFalse(authzContext.capabilitiesFor(holderB.getId()).holdsCapability(WS_ADMIN,
                workspaceB.getId()), "a B-scoped holder must not inherit a refused capability grant");
        assertFalse(authzContext.capabilitiesFor(holderC.getId()).holdsCapability(WS_ADMIN,
                workspaceB.getId()), "a B-scoped holder must not inherit a refused capability grant");
        workspaceFixture.bindWorkspaceRole(workspaceB.getId(), author.getId(),
                com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole.OWNER);
        authzContext.invalidate(author.getId());
        actAs(author);
        roleAdmin.update(role.getId(),
                new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, WS_ADMIN)));
        assertEquals(List.of(READ, WS_ADMIN), atomsOf(role.getId()),
                "the same edit applies once the author holds the capability in every bound scope");
        authzContext.invalidate(holderB.getId());
        assertTrue(authzContext.capabilitiesFor(holderB.getId()).holdsCapability(WS_ADMIN,
                workspaceB.getId()), "the positive control must be observable through AuthzContext");
    }
    @Test
    void deniedWorkspaceScopeUpdateWritesNothingToTheThreeTables() {
        User author = newUser("mzw");
        User holderA = newUser("mzwha");
        User holderB = newUser("mzwhb");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mz-ws-a", author.getId().toString());
        Workspace workspaceB = workspaceFixture.createOwnedWorkspace("mz-ws-b", newUser("mzwc").getId().toString());
        GrantPreset role = newRole("MZW", List.of(READ));
        bindRole(role.getId(), holderA.getId(), AccessScope.workspace(workspaceA.getId()));
        bindRole(role.getId(), holderB.getId(), AccessScope.workspace(workspaceB.getId()));
        long permissionsBefore = permissionsOf(role.getId());
        long bindingsBefore = bindingsOfRole(role.getId());
        long grantsBefore = totalGrants();
        actAs(author);
        CpApiException denied = assertThrows(CpApiException.class, () -> roleAdmin.update(role.getId(),
                new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, UWR))));
        assertPrivilegeEscalation(denied);
        assertEquals(permissionsBefore, permissionsOf(role.getId()), "grant_preset_atoms untouched");
        assertEquals(bindingsBefore, bindingsOfRole(role.getId()), "grant_preset_bindings untouched");
        assertEquals(grantsBefore, totalGrants(), "grants untouched");
    }
    @Test
    void deniedInstanceScopeUpdateWritesNothingToTheThreeTables() {
        User author = newUser("mzi");
        User holder = newUser("mziha");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mz-inst-a", author.getId().toString());
        GrantPreset role = newRole("MZI", List.of(READ));
        bindRole(role.getId(), holder.getId(), AccessScope.instance());
        long permissionsBefore = permissionsOf(role.getId());
        long bindingsBefore = bindingsOfRole(role.getId());
        long grantsBefore = totalGrants();
        actAs(author);
        CpApiException denied = assertThrows(CpApiException.class, () -> roleAdmin.update(role.getId(),
                new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, UWR))));
        assertPrivilegeEscalation(denied);
        assertEquals(permissionsBefore, permissionsOf(role.getId()), "grant_preset_atoms untouched");
        assertEquals(bindingsBefore, bindingsOfRole(role.getId()), "grant_preset_bindings untouched");
        assertEquals(grantsBefore, totalGrants(), "grants untouched");
        assertTrue(grantAtoms(holder.getId(), AccessScope.INSTANCE, null).size() == 1,
                "the instance holder keeps exactly the pre-update atom set");
        assertTrue(workspaceA != null);
    }
    @Test
    void deniedCapabilityUpdateWritesNothingToTheThreeTables() {
        User author = newUser("mzc");
        User custodian = newUser("mzcc");
        User holderA = newUser("mzcha");
        User holderB = newUser("mzchb");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("mz-cap-a", author.getId().toString());
        Workspace workspaceB = workspaceFixture.createOwnedWorkspace("mz-cap-b", custodian.getId().toString());
        GrantPreset role = newRole("MZC", List.of(READ));
        bindRole(role.getId(), holderA.getId(), AccessScope.workspace(workspaceA.getId()));
        bindRole(role.getId(), holderB.getId(), AccessScope.workspace(workspaceB.getId()));
        long permissionsBefore = permissionsOf(role.getId());
        long bindingsBefore = bindingsOfRole(role.getId());
        long grantsBefore = totalGrants();
        actAs(author);
        CpApiException denied = assertThrows(CpApiException.class, () -> roleAdmin.update(role.getId(),
                new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(READ, WS_ADMIN))));
        assertPrivilegeEscalation(denied);
        assertTrue(denied.getMessage().contains(WS_ADMIN), denied.getMessage());
        assertEquals(permissionsBefore, permissionsOf(role.getId()), "grant_preset_atoms untouched");
        assertEquals(bindingsBefore, bindingsOfRole(role.getId()), "grant_preset_bindings untouched");
        assertEquals(grantsBefore, totalGrants(), "grants untouched");
    }
    private record RaceOutcome(Throwable updateFailure, Throwable bindFailure) {
    }
    private RaceOutcome race(Runnable update, Runnable bind) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> updateFailure = new AtomicReference<>();
        AtomicReference<Throwable> bindFailure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        pool.execute(writer(update, ready, start, updateFailure));
        pool.execute(writer(bind, ready, start, bindFailure));
        try {
            boolean bothReady = ready.await(30, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(bothReady, "both writers must reach the start gate");
            pool.shutdown();
            assertTrue(pool.awaitTermination(120, TimeUnit.SECONDS), "both writers must terminate");
        } finally {
            pool.shutdownNow();
        }
        return new RaceOutcome(updateFailure.get(), bindFailure.get());
    }
    private static Runnable writer(Runnable body, CountDownLatch ready, CountDownLatch start,
                                   AtomicReference<Throwable> failure) {
        return () -> {
            ready.countDown();
            try {
                if (!start.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the race start gate was never opened");
                }
                body.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        };
    }
    private static void assertExactlyOneDenied(RaceOutcome outcome, String label) {
        boolean updateDenied = outcome.updateFailure() != null;
        boolean bindDenied = outcome.bindFailure() != null;
        assertNotEquals(updateDenied, bindDenied, label + ": exactly one writer must be refused, got"
                + " update=" + outcome.updateFailure() + " bind=" + outcome.bindFailure());
        assertPrivilegeEscalation(updateDenied ? outcome.updateFailure() : outcome.bindFailure());
    }
    private static void assertPrivilegeEscalation(Throwable failure) {
        assertNotNull(failure, "expected a 403 PRIVILEGE_ESCALATION refusal");
        assertTrue(failure instanceof CpApiException, "unexpected refusal type: " + failure);
        CpApiException denied = (CpApiException) failure;
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus(), denied.getMessage());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode(), denied.getMessage());
    }
    private User newUser(String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return userRepository.saveAndFlush(new User(
                prefix + "-" + suffix + "@test.local", "hash", prefix, prefix + suffix));
    }
    private void actAs(User user) {
        TenantContext.setUserId(user.getId().toString());
    }
    private GrantPreset newRole(String prefix, List<String> atoms) {
        String name = prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 8).toUpperCase();
        GrantPreset role = accessRoleRepository.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), name, name, null, false));
        for (String atom : atoms) {
            PermissionAtomCatalog.Atom ref = PermissionAtomCatalog.atom(atom);
            permissionRepository.saveAndFlush(
                    new GrantPresetAtom(role.getId(), ref.name(), ref.canonicalResource()));
        }
        return role;
    }
    private UUID workspaceOwnerRoleId() {
        return accessRoleRepository.findByName(SystemGrantPresetCatalog.WS_OWNER).orElseThrow().getId();
    }
    private void bindRole(UUID roleId, UUID subjectId, AccessScope scope) {
        bindingRepository.saveAndFlush(new GrantPresetBinding(roleId, "user", subjectId,
                scope.type(), scope.id(), subjectId));
        materializer.materializeSubject("user", subjectId, subjectId, null);
    }
    private int permissionsOf(UUID roleId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grant_preset_atoms WHERE role_id = ?", Integer.class, roleId);
    }
    private long bindingsOfRole(UUID roleId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grant_preset_bindings WHERE role_id = ?", Long.class, roleId);
    }
    private long bindingsOfRoleInScope(UUID roleId, String scopeType, UUID scopeId) {
        if (scopeId == null) {
            return jdbcTemplate.queryForObject("SELECT count(*) FROM grant_preset_bindings WHERE role_id = ?"
                    + " AND scope_type = ? AND scope_id IS NULL", Long.class, roleId, scopeType);
        }
        return jdbcTemplate.queryForObject("SELECT count(*) FROM grant_preset_bindings WHERE role_id = ?"
                + " AND scope_type = ? AND scope_id = ?", Long.class, roleId, scopeType, scopeId);
    }
    private long totalGrants() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM grants WHERE subject_type = 'user'",
                Long.class);
    }
    private List<String> atomsOf(UUID roleId) {
        return jdbcTemplate.queryForList(
                "SELECT action_class FROM grant_preset_atoms WHERE role_id = ? ORDER BY action_class",
                String.class, roleId);
    }
    private List<String> grantAtoms(UUID subjectId, String scopeType, UUID scopeId) {
        if (scopeId == null) {
            return jdbcTemplate.queryForList("SELECT a->>'actionClass' FROM grants g,"
                            + " jsonb_array_elements(g.permissions) a WHERE g.subject_type = 'user'"
                            + " AND g.subject_id = ? AND g.scope_type = ? AND g.scope_id IS NULL",
                    String.class, subjectId, scopeType);
        }
        return jdbcTemplate.queryForList("SELECT a->>'actionClass' FROM grants g,"
                        + " jsonb_array_elements(g.permissions) a WHERE g.subject_type = 'user'"
                        + " AND g.subject_id = ? AND g.scope_type = ? AND g.scope_id = ?",
                String.class, subjectId, scopeType, scopeId);
    }
}
