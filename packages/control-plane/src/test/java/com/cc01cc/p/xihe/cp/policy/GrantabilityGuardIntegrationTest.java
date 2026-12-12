package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GrantabilityGuardIntegrationTest extends AbstractReusableIntegrationTest {
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository accessRolePermissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private GrantabilityGuard guard;
    @Autowired private RequesterAuthority requesterAuthority;
    @Autowired private JdbcTemplate jdbcTemplate;
    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }
    @Test
    void roleDefinitionJudgementIsAnyScopeAndNamesTheExceedingAtom() {
        User owner = newUser("guard-def");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("guard-def-a", owner.getId().toString());
        actAs(owner);
        guard.assertGrantable(Set.of("read", "write"), null);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of("read", "network"), null));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
        assertTrue(denied.getMessage().contains("network"), denied.getMessage());
        assertTrue(jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs WHERE action ="
                        + " 'role_grant_guard_allowed' AND user_id = ?", Integer.class, owner.getId()) >= 1,
                "allowed guard decisions are audited");
        assertTrue(jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs WHERE action ="
                        + " 'role_grant_guard_denied' AND user_id = ?", Integer.class, owner.getId()) >= 1,
                "denied guard decisions are audited in an independent transaction");
        assertTrue(workspaceA != null);
    }
    @Test
    void crossWorkspaceBindingIsRejectedAtTheTargetScope() {
        User owner = newUser("guard-cross");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("guard-cross-a", owner.getId().toString());
        Workspace workspaceB = workspaceFixture.createWorkspace("guard-cross-b");
        actAs(owner);
        guard.assertGrantable(Set.of("read", "write"), AccessScope.workspace(workspaceA.getId()));
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of("read", "write"),
                        AccessScope.workspace(workspaceB.getId())));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
        assertTrue(denied.getMessage().contains("write"), "the missing atom is named: " + denied.getMessage());
    }
    @Test
    void instanceHolderMayBindInAnyWorkspace() {
        User holder = newUser("guard-instance");
        Workspace workspaceB = workspaceFixture.createWorkspace("guard-instance-b");
        bindInstanceRole(holder.getId(), SystemGrantPresetCatalog.USER);
        actAs(holder);
        guard.assertGrantable(Set.of("read", "write"),
                AccessScope.workspace(workspaceB.getId()));
    }
    @Test
    void workspaceHolderMayNotBindAtInstanceScope() {
        User owner = newUser("guard-ws-only");
        workspaceFixture.createOwnedWorkspace("guard-ws-only-a", owner.getId().toString());
        actAs(owner);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of("write"), AccessScope.instance()));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
        assertTrue(denied.getMessage().contains("write"), denied.getMessage());
    }
    @Test
    void concreteResourceGrantCannotAuthorizeWildcardRoleResource() {
        User holder = newUser("guard-resource-bound");
        String credentialId = UUID.randomUUID().toString();
        GrantPreset narrow = accessRoleRepository.saveAndFlush(new GrantPreset(UUID.randomUUID(),
                "NARROW_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
                "Narrow credential", null, false));
        accessRolePermissionRepository.saveAndFlush(new GrantPresetAtom(narrow.getId(),
                ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE, "credential:" + credentialId));
        bindingRepository.saveAndFlush(new GrantPresetBinding(narrow.getId(), "user", holder.getId(),
                "instance", null, holder.getId()));
        materializer.materializeSubject("user", holder.getId(), holder.getId(), null);
        actAs(holder);
        CpApiException denied = assertThrows(CpApiException.class, () -> guard.assertGrantableRows(
                Set.of(new GrantIntersectionEvaluator.PermissionAtom(
                        ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
                        ToolFaceRegistry.CREDENTIAL_RESOURCE_WILDCARD)), AccessScope.instance()));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
    }
    @Test
    void subsetDenialIsForbiddenNotConflict() {
        User plain = newUser("guard-plain");
        actAs(plain);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of("read"), AccessScope.instance()));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
    }
    @Test
    void grantAnyAtomBypassesTheSubsetAndAuditsTheSkippedAtoms() {
        User bypassHolder = newUser("guard-bypass");
        createInstanceRole("BYPASS_ONLY", List.of(ToolFaceRegistry.ACTION_GRANT_ANY_ATOM));
        bindInstanceRole(bypassHolder.getId(), "BYPASS_ONLY");
        actAs(bypassHolder);
        assertTrue(requesterAuthority.holdsActionAtom(bypassHolder.getId(),
                ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null), "the holder carries the bypass atom");
        guard.assertGrantable(Set.of("write"), null);
        String detail = jdbcTemplate.queryForObject("SELECT details FROM audit_logs WHERE action ="
                + " 'role_grant_guard_bypassed' AND user_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, bypassHolder.getId());
        assertTrue(detail != null && detail.contains("bypass=true")
                        && detail.contains("skipped=[action:write@*]"),
                "the bypass audit names exactly what was skipped: " + detail);
    }
    @Test
    void adminDelegatesWithinItsSubsetButCannotGrantTheBypassAtom() {
        User admin = newUser("guard-admin");
        bindInstanceRole(admin.getId(), SystemGrantPresetCatalog.ADMIN);
        actAs(admin);
        RequesterAuthority authority = requesterAuthority;
        assertTrue(authority.holdsActionAtom(admin.getId(),
                ToolFaceRegistry.ACTION_MANAGE_ROLES, null), "ADMIN holds MANAGE_ROLES since V125");
        assertFalse(authority.holdsActionAtom(admin.getId(),
                ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null), "ADMIN must not hold the bypass atom");
        guard.assertGrantable(Set.of("read"), null);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of(ToolFaceRegistry.ACTION_GRANT_ANY_ATOM), null));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
        assertTrue(denied.getMessage().contains("GRANT_ANY_ATOM"), denied.getMessage());
    }
    @Test
    void superAdminGoesThroughTheBypassBranchAndItIsAudited() {
        User superAdmin = newUser("guard-super");
        bindInstanceRole(superAdmin.getId(), SystemGrantPresetCatalog.SUPER_ADMIN);
        actAs(superAdmin);
        assertTrue(requesterAuthority.holdsActionAtom(superAdmin.getId(),
                ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null), "SUPER_ADMIN holds the bypass atom");
        guard.assertGrantable(Set.of("read", "write"), null);
        Integer bypassed = jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs"
                + " WHERE action = 'role_grant_guard_bypassed' AND user_id = ?", Integer.class,
                superAdmin.getId());
        assertTrue(bypassed != null && bypassed >= 1, "the SUPER_ADMIN bypass is audited");
    }
    @Test
    void namePathAllowsAHolderOfTheCanonicalCredentialResource() {
        User manager = newUser("guard-cred-ok");
        createInstanceRole("CRED_OK", List.of(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE));
        bindInstanceRole(manager.getId(), "CRED_OK");
        actAs(manager);
        guard.assertGrantable(Set.of(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE), AccessScope.instance());
    }
    @Test
    void namePathDeniesANonHolderOfCredentialAtoms() {
        User outsider = newUser("guard-cred-no");
        actAs(outsider);
        CpApiException denied = assertThrows(CpApiException.class, () -> guard.assertGrantable(
                Set.of(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE), AccessScope.instance()));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                        + " WHERE subject_type = 'user' AND subject_id = ?", Integer.class,
                outsider.getId()),
                "a subset denial grants nothing (zero partial write)");
    }
    private void actAs(User user) {
        TenantContext.setUserId(user.getId().toString());
    }
    private void bindInstanceRole(UUID userId, String roleName) {
        UUID roleId = accessRoleRepository.findByName(roleName).orElseThrow().getId();
        bindingRepository.save(new GrantPresetBinding(roleId, "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }
    private void createInstanceRole(String name, List<String> atoms) {
        GrantPreset role = accessRoleRepository.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), name, name, null, false));
        for (String atom : atoms) {
            accessRolePermissionRepository.saveAndFlush(new GrantPresetAtom(
                    role.getId(), atom, PermissionAtomCatalog.atom(atom).canonicalResource()));
        }
    }
    private User newUser(String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return userRepository.saveAndFlush(new User(
                prefix + "-" + suffix + "@test.local", "hash", prefix, prefix + suffix));
    }
}
