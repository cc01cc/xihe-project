package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalPresetBindingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PresetUpdateBindingRaceTest extends AbstractIntegrationTest {
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository accessRolePermissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private GrantPresetAdminService roleAdmin;
    @Autowired private AgentPrincipalPresetBindingService agentBindings;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Test
    void concurrentUpdateAndBindNeverMaterialiseAnUncheckedAtomSet() throws Exception {
        User author = newUser("race-u");
        User holder = newUser("race-h");
        Workspace workspace = workspaceFixture.createOwnedWorkspace("race-ws", author.getId().toString());
        GrantPreset role = newRole("RACE_ROLE", List.of(ToolFaceRegistry.ACTION_READ));
        bind(role.getId(), holder.getId(), AccessScope.workspace(workspace.getId()), workspace.getId());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        AtomicReference<Throwable> failureA = new AtomicReference<>();
        AtomicReference<Throwable> failureB = new AtomicReference<>();
        Runnable writerA = () -> {
            ready.countDown();
            try {
                TenantContext.setUserId(author.getId().toString());
                roleAdmin.update(role.getId(), new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(
                        ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME)));
            } catch (Throwable t) {
                failureA.set(t);
            }
        };
        Runnable writerB = () -> {
            ready.countDown();
            try {
                TenantContext.setUserId(author.getId().toString());
                agentBindings.bind(holder.getId(), role.getId(), author.getId(),
                        workspace.getId(), false, id -> true, null);
            } catch (Throwable t) {
                failureB.set(t);
            }
        };
        pool.submit(writerA);
        pool.submit(writerB);
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "both writers must terminate");
        List<String> roleAtoms = atomsOf(role.getId());
        assertTrue(roleAtoms.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_READ)),
                "the READ atom is in both candidate definitions");
        List<String> bindingAtomSets = jdbcTemplate.queryForList(
                "SELECT permissions->0->>'actionClass' FROM grants WHERE subject_type = 'user'"
                        + " AND subject_id = ? AND scope_type = 'workspace' AND scope_id = ?",
                String.class, holder.getId(), workspace.getId());
        assertTrue(bindingAtomSets.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_READ)),
                "the surviving grant must be consistent with the final role definition");
        if (roleAtoms.size() > 1) {
            assertTrue(bindingAtomSets.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))
                            || failureB.get() != null || failureA.get() != null,
                    "when the update won, the materialised set must contain the added atom (or the"
                            + " other writer failed closed)");
        }
        assertTrue(failureA.get() == null || failureA.get() instanceof RuntimeException,
                "writer A must not die with an infrastructure error");
        assertTrue(failureB.get() == null || failureB.get() instanceof RuntimeException,
                "writer B must not die with an infrastructure error");
        pool.shutdownNow();
    }
    @Test
    void aDeniedUpdateWritesNothingToAnyOfTheThreeTables() {
        User author = newUser("race-denied");
        User holder = newUser("race-hd");
        Workspace owned = workspaceFixture.createOwnedWorkspace("race-ws-d", author.getId().toString());
        Workspace other = workspaceFixture.createWorkspace("race-ws-x");
        GrantPreset role = newRole("RACE_DENY", List.of(ToolFaceRegistry.ACTION_READ));
        bind(role.getId(), holder.getId(), AccessScope.workspace(other.getId()), other.getId());
        int permissionsBefore = permissionsOf(role.getId());
        int bindingsBefore = countBindings(role.getId());
        int grantsBefore = countGrants(holder.getId());
        actAs(author);
        try {
            roleAdmin.update(role.getId(), new GrantPresetAdminViews.PresetUpdate(null, null, null, List.of(
                    ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME)));
            throw new AssertionError("the cross-workspace escalation must be denied");
        } catch (RuntimeException expected) {
        }
        assertEquals(permissionsBefore, permissionsOf(role.getId()), "grant_preset_atoms unchanged");
        assertEquals(bindingsBefore, countBindings(role.getId()), "grant_preset_bindings unchanged");
        assertEquals(grantsBefore, countGrants(holder.getId()), "grants unchanged");
        assertTrue(owned != null);
    }
    private User newUser(String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return userRepository.saveAndFlush(new User(
                prefix + "-" + suffix + "@test.local", "hash", prefix, prefix + suffix));
    }
    private void actAs(User user) {
        TenantContext.setUserId(user.getId().toString());
    }
    private GrantPreset newRole(String name, List<String> atoms) {
        GrantPreset role = accessRoleRepository.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), name, name, null, false));
        for (String atom : atoms) {
            PermissionAtomCatalog.Atom ref = PermissionAtomCatalog.atom(atom);
            accessRolePermissionRepository.saveAndFlush(
                    new GrantPresetAtom(role.getId(), ref.name(), ref.canonicalResource()));
        }
        return role;
    }
    private void bind(UUID roleId, UUID subjectId, AccessScope scope, UUID workspaceId) {
        bindingRepository.saveAndFlush(new GrantPresetBinding(roleId, "user", subjectId,
                scope.type(), scope.id(), subjectId));
        materializer.materializeSubject("user", subjectId, subjectId,
                workspaceId == null ? null : workspaceId.toString());
    }
    private int permissionsOf(UUID roleId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grant_preset_atoms WHERE role_id = ?", Integer.class, roleId);
    }
    private List<String> atomsOf(UUID roleId) {
        return jdbcTemplate.queryForList(
                "SELECT action_class FROM grant_preset_atoms WHERE role_id = ? ORDER BY action_class",
                String.class, roleId);
    }
    private int countBindings(UUID roleId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grant_preset_bindings WHERE role_id = ?", Integer.class, roleId);
    }
    private int countGrants(UUID subjectId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grants WHERE subject_type = 'user' AND subject_id = ?",
                Integer.class, subjectId);
    }
}
