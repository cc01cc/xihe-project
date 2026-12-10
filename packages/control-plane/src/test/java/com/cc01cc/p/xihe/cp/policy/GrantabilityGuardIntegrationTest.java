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

/**
 * PLAN-0673 M1 acceptance (V1.1–V1.4, V4.1, T1.5): the grant-side subset guard against real
 * materialized grants. The guard is called from the service layer ({@code GrantPresetAdminService.create/
 * update}, {@code BindingAdminService.replace}); these tests exercise the guard itself with the
 * same repositories/materializer the production write paths use, and pin the two-layer judgement:
 * role <b>definitions</b> are any-scope, <b>bindings</b> are target-scope (instance ⊇ workspace).
 */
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

    // V1.1 — role definition: atoms ⊆ caller held in ANY scope; over-subset ⇒ 403 + atom named.
    @Test
    void roleDefinitionJudgementIsAnyScopeAndNamesTheExceedingAtom() {
        User owner = newUser("guard-def");
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("guard-def-a", owner.getId().toString());
        actAs(owner);

        // WS_OWNER holds read/write/delete/exec (+ workspace N-atoms) somewhere ⇒ definition passes.
        guard.assertGrantable(Set.of("read", "write"), null);

        // `network` is not in WS_OWNER's set anywhere ⇒ rejected with the atom named.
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

    // V1.2 — cross-workspace binding: the same atoms are fine in A, rejected in B (write not held in B).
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

    // V1.3 — instance ⊇ workspace: an instance holder can bind in any workspace.
    @Test
    void instanceHolderMayBindInAnyWorkspace() {
        User holder = newUser("guard-instance");
        Workspace workspaceB = workspaceFixture.createWorkspace("guard-instance-b");
        bindInstanceRole(holder.getId(), SystemGrantPresetCatalog.USER);
        actAs(holder);

        guard.assertGrantable(Set.of("read", "write"),
                AccessScope.workspace(workspaceB.getId()));
    }

    // V1.4 — workspace ⊉ instance: a workspace holder cannot bind at instance scope.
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

    // V4.1 — the subset gate answers 403 (grantor lacks the atom); the target-cap gate stays 409
    // (BL-287, asserted by AgentPrincipalRoleBindingContractTest#bindingAtomsOutsideTheCapIsRefused…).
    @Test
    void subsetDenialIsForbiddenNotConflict() {
        User plain = newUser("guard-plain");
        actAs(plain);
        CpApiException denied = assertThrows(CpApiException.class,
                () -> guard.assertGrantable(Set.of("read"), AccessScope.instance()));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals("PRIVILEGE_ESCALATION", denied.getCode());
    }

    // V2.2/V2.4 (D-166) — the bypass atom skips the subset AND the audit records WHAT was skipped.
    @Test
    void grantAnyAtomBypassesTheSubsetAndAuditsTheSkippedAtoms() {
        User bypassHolder = newUser("guard-bypass");
        createInstanceRole("BYPASS_ONLY", List.of(ToolFaceRegistry.ACTION_GRANT_ANY_ATOM));
        bindInstanceRole(bypassHolder.getId(), "BYPASS_ONLY");
        actAs(bypassHolder);

        assertTrue(requesterAuthority.holdsActionAtom(bypassHolder.getId(),
                ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null), "the holder carries the bypass atom");
        // `write` is NOT held by this caller, yet the bypass lets the definition through.
        guard.assertGrantable(Set.of("write"), null);
        String detail = jdbcTemplate.queryForObject("SELECT details FROM audit_logs WHERE action ="
                + " 'role_grant_guard_bypassed' AND user_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, bypassHolder.getId());
        // PLAN-0673: the audit names the exact ROW (action+resource), not just the action — the
        // whole point of the fix is that `write` and `write@*` are different grants.
        assertTrue(detail != null && detail.contains("bypass=true")
                        && detail.contains("skipped=[action:write@*]"),
                "the bypass audit names exactly what was skipped: " + detail);
    }

    // V2.1/V2.3 + V3.1/V3.2 (D-166/D-168) — ADMIN holds MANAGE_ROLES, not the bypass atom.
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

    // V2.2 — SUPER_ADMIN (V125 default holder) goes through the bypass branch, and even an
    // "all atoms held" request leaves an audit row (skipped=[] is still a bypass decision).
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

    // PLAN-0673 (Lead review): the NAME path must request the catalog's canonical resource —
    // a literal "*" made every credential request wider than the rows materialised from
    // grant_preset_atoms, so a legitimate holder of (credential_use, credential:*) was denied by the
    // "concrete does not cover wildcard" rule. Positive + negative, no bypass atom involved.
    @Test
    void namePathAllowsAHolderOfTheCanonicalCredentialResource() {
        User manager = newUser("guard-cred-ok");
        createInstanceRole("CRED_OK", List.of(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE));
        bindInstanceRole(manager.getId(), "CRED_OK");
        actAs(manager);

        // Must NOT throw: the holder's row is (credential_manage, credential:*), and the request
        // resolves to exactly that row now that the name path uses canonicalResource().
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
