package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin tool-face gate reuses the instance-scope management atom
 * {@code MANAGE_WORKSPACE_POLICY}, evaluated at <b>instance scope</b>.
 *
 * <p>The scope boundary is the whole point of the reuse: the atom is {@code scope_class=both}, so a
 * WS_OWNER's workspace-scoped row must NOT satisfy the instance-scope query — otherwise the
 * workspace permission would leak into the instance tool-face face. This test runs against real
 * materialized grants (the same rows the production evaluation reads), not a mocked authority.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ToolFaceAdminAtomScopeIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private RequesterAuthority requesterAuthority;

    @Test
    void workspaceScopedN9DoesNotAuthorizeTheInstanceFace() {
        User owner = newUser("toolface-scope-owner");
        Workspace workspace = workspaceFixture.createOwnedWorkspace("n9-scope", owner.getId().toString());

        // The fixture materializes the WS_OWNER binding: N9 exists as a workspace-scoped grant.
        assertTrue(requesterAuthority.holdsActionAtom(owner.getId(),
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY, workspace.getId()),
                "WS_OWNER holds N9 inside its workspace");
        assertFalse(requesterAuthority.holdsActionAtom(owner.getId(),
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY, null),
                "instance-scope evaluation must not see the workspace-scoped N9 row (A14 must not leak)");
    }

    @Test
    void adminInstanceN9AuthorizesTheInstanceFaceAndGrantPresetAdministrationAfterV125() {
        User admin = newUser("toolface-scope-admin");
        UUID adminRoleId = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow().getId();
        bindingRepository.save(new GrantPresetBinding(adminRoleId, "user", admin.getId(),
                AccessScope.INSTANCE, null, admin.getId()));
        materializer.materializeSubject("user", admin.getId(), admin.getId(), null);

        assertTrue(requesterAuthority.holdsActionAtom(admin.getId(),
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY, null),
                "ADMIN's instance N9 row authorizes the instance tool-face face (matrix S1)");
        // ADMIN administers roles/bindings, so
        // MANAGE_ROLES is part of its materialized instance set. The delegation bound is enforced
        // by the subset guard, not by absence of the atom — see
        // GrantabilityGuardIntegrationTest for the escalation counter-proofs.
        assertTrue(requesterAuthority.holdsActionAtom(admin.getId(),
                        ToolFaceRegistry.ACTION_MANAGE_ROLES, null),
                "ADMIN holds MANAGE_ROLES since V125 (D-168): role/binding administration is in scope");
        assertFalse(requesterAuthority.holdsActionAtom(admin.getId(),
                        ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null),
                "GRANT_ANY_ATOM stays SUPER_ADMIN-only (D-166): ADMIN must not hold the bypass");
    }

    private User newUser(String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return userRepository.saveAndFlush(new User(
                prefix + "-" + suffix + "@test.local", "hash", prefix, prefix + suffix));
    }
}
