package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PresetMaterializationEpochTest extends AbstractH2Test {
    @Autowired private UserRepository userRepository;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private AuthzContext authzContext;
    @Autowired private PlatformTransactionManager transactionManager;
    @Test
    void capabilityCacheIsInvalidatedImmediatelyAndAgainAfterCompletion() {
        User user = user();
        GrantPresetBinding binding = bindingRepository.save(new GrantPresetBinding(
                roleId(SystemGrantPresetCatalog.SUPER_ADMIN), "user", user.getId(),
                AccessScope.INSTANCE, null, user.getId()));
        materializer.materializeSubject("user", user.getId(), user.getId(), null);
        assertTrue(authzContext.isInstanceSuper(user.getId()), "warm the cache with the real state");
        new TransactionTemplate(transactionManager).execute(status -> {
            bindingRepository.delete(binding);
            materializer.materializeSubject("user", user.getId(), user.getId(), null);
            assertFalse(authzContext.isInstanceSuper(user.getId()),
                    "same-transaction readers must not see the pre-change snapshot");
            return null;
        });
        assertFalse(authzContext.isInstanceSuper(user.getId()),
                "after the commit the state stays consistent (afterCompletion cleared again)");
        assertTrue(grantRepository.findScopedGrants("user", user.getId(),
                GrantSources.EVALUATION_SOURCES, null).isEmpty());
    }
    @Test
    void rolePermissionEditBumpsTheEpochOfAffectedUserSubjects() {
        User user = user();
        UUID roleId = UUID.randomUUID();
        accessRoleRepository.save(new GrantPreset(roleId, "EPOCH_TEST_" + roleId, "Epoch test",
                "test-only role", false));
        GrantPresetAtom read = permissionRepository.save(new GrantPresetAtom(roleId,
                ToolFaceRegistry.ACTION_READ, PermissionAtomCatalog.WILDCARD));
        bindingRepository.save(new GrantPresetBinding(roleId, "user", user.getId(),
                AccessScope.WORKSPACE, UUID.randomUUID(), user.getId()));
        materializer.materializeSubject("user", user.getId(), user.getId(), null);
        int epoch = tokenVersion(user.getId());
        assertEquals(1, grantRepository.findBySubjectTypeAndSubjectIdAndSource("user", user.getId(),
                GrantSources.ASSIGNED).size());
        permissionRepository.delete(read);
        materializer.materializePreset(roleId, null, null);
        assertTrue(grantRepository.findBySubjectTypeAndSubjectIdAndSource("user", user.getId(),
                GrantSources.ASSIGNED).isEmpty(), "the revoked atom is no longer materialized");
        assertEquals(epoch + 1, tokenVersion(user.getId()),
                "a change produced by a role edit bumps users.token_version (I4 / V17)");
        int afterBump = tokenVersion(user.getId());
        materializer.materializePreset(roleId, null, null);
        assertEquals(afterBump, tokenVersion(user.getId()),
                "an unchanged materialization leaves the epoch alone");
    }
    private User user() {
        return userRepository.save(new User("epoch-" + UUID.randomUUID() + "@test.local", "hash", "Epoch"));
    }
    private int tokenVersion(UUID userId) {
        return userRepository.findById(userId).orElseThrow().getTokenVersion();
    }
    private UUID roleId(String name) {
        List<GrantPreset> roles = List.of(accessRoleRepository.findByName(name).orElseThrow());
        return roles.get(0).getId();
    }
}
