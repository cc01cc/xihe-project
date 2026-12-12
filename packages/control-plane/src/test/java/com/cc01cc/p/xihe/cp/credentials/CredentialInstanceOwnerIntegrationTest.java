package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.CredentialAdminService;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialInstanceOwnerIntegrationTest extends AbstractReusableIntegrationTest {
    @Autowired private CredentialService credentialService;
    @Autowired private CredentialAdminService credentialAdminService;
    @Autowired private AuthService authService;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AuthzContext authzContext;
    @Autowired private GrantPresetRepository roleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private CredentialRepository credentialRepository;
    private final List<UUID> credentialIds = new ArrayList<>();
    private final List<UUID> bindingIds = new ArrayList<>();
    @AfterEach
    void cleanFixtures() {
        credentialIds.forEach(id -> credentialRepository.findById(id)
                .ifPresent(row -> credentialRepository.deleteById(row.getId())));
        bindingIds.forEach(bindingRepository::deleteById);
        credentialIds.clear();
        bindingIds.clear();
    }
    @Test
    void userListNeverReturnsInstanceRowsAndCannotQueryTheInstanceScope() {
        User admin = registerUser("instance-admin");
        User plain = registerUser("plain-user");
        grantInstanceAdmin(admin.getId());
        UUID instanceCredentialId = seedInstanceCredential(admin.getId());
        UUID userCredentialId = seedUserCredential(plain.getId());
        List<String> listedForUser = credentialAdminService
                .list(plain.getId().toString(), "USER", plain.getId().toString())
                .stream().map(CredentialAdminService.CredentialSummary::id).toList();
        assertEquals(List.of(userCredentialId.toString()), listedForUser,
                "a USER-scoped list must return exactly the caller's own credential");
        assertEquals(1, listedForUser.size(),
                "count assertion as well as id assertion: a leaked instance row would make it 2");
        assertFalse(listedForUser.contains(instanceCredentialId.toString()),
                "the INSTANCE row must never appear in a user's own credential list");
        CpApiException refused = assertThrows(CpApiException.class,
                () -> credentialAdminService.list(plain.getId().toString(), "INSTANCE", null));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus(),
                "a non-admin must not be able to address the INSTANCE scope at all");
    }
    @Test
    void instanceAdminListReturnsTheInstanceRows() {
        User admin = registerUser("instance-admin-list");
        User plain = registerUser("plain-user-list");
        grantInstanceAdmin(admin.getId());
        UUID instanceCredentialId = seedInstanceCredential(admin.getId());
        UUID userCredentialId = seedUserCredential(plain.getId());
        List<String> listedForAdmin = credentialAdminService
                .list(admin.getId().toString(), "INSTANCE", null)
                .stream().map(CredentialAdminService.CredentialSummary::id).toList();
        assertEquals(List.of(instanceCredentialId.toString()), listedForAdmin,
                "the instance admin must see exactly the instance-owned rows");
        assertFalse(listedForAdmin.contains(userCredentialId.toString()),
                "instance scope must not widen into other users' credentials");
    }
    @Test
    void workspaceListDoesNotLeakIntoTheInstanceRows() {
        User admin = registerUser("instance-admin-ws");
        User owner = registerUser("workspace-owner");
        grantInstanceAdmin(admin.getId());
        UUID workspaceId = UUID.fromString(workspaceFixture
                .createOwnedWorkspace("instance-owner-fixture", owner.getId().toString())
                .getId().toString());
        UUID instanceCredentialId = seedInstanceCredential(admin.getId());
        UUID workspaceCredentialId = seedCredential(Credential.OWNER_WORKSPACE,
                workspaceId.toString(), admin.getId(), "workspace-cred");
        List<String> listedForWorkspace = credentialAdminService
                .list(owner.getId().toString(), "WORKSPACE", workspaceId.toString())
                .stream().map(CredentialAdminService.CredentialSummary::id).toList();
        assertEquals(List.of(workspaceCredentialId.toString()), listedForWorkspace,
                "a workspace-scoped list must return exactly that workspace's credentials");
        assertFalse(listedForWorkspace.contains(instanceCredentialId.toString()),
                "the instance row must not be reachable through a workspace scope");
    }
    @Test
    void anInstanceRowCanNeitherCarryAnOwnerIdNorLoseItOnAnotherType() {
        User admin = registerUser("instance-admin-shape");
        grantInstanceAdmin(admin.getId());
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> credentialService.create(new CredentialService.CreateRequest(
                        Credential.OWNER_INSTANCE, admin.getId().toString(), "bad-instance",
                        Credential.KIND_TOKEN, Credential.TIER_LEASE,
                        new CredentialService.SecretPayload("s3cret", null, null)),
                        admin.getId().toString()));
        assertTrue(refused.getMessage().contains("ownerId"),
                "creating an INSTANCE credential with an ownerId must be refused by name, not dropped");
        UUID instanceCredentialId = seedInstanceCredential(admin.getId());
        Credential row = credentialRepository.findById(instanceCredentialId).orElseThrow();
        assertEquals(null, row.getOwnerId(), "the stored INSTANCE row carries no owner id");
        row.setOwnerId(UUID.randomUUID().toString());
        assertThrows(DataIntegrityViolationException.class,
                () -> credentialRepository.saveAndFlush(row),
                "ck_credentials_owner_pairing must reject INSTANCE + owner_id");
    }
    private User registerUser(String prefix) {
        return authService.registerUser(new RegisterRequest(
                prefix + "-" + UUID.randomUUID() + "@test.com", "instance-owner-password",
                "Instance Owner Test"));
    }
    private void grantInstanceAdmin(UUID userId) {
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        GrantPresetBinding binding = new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, userId, AccessScope.INSTANCE, null, userId);
        bindingRepository.saveAndFlush(binding);
        bindingIds.add(binding.getId());
        authzContext.invalidate(userId);
        assertTrue(authzContext.isInstanceAdmin(userId),
                "fixture must really hold instance:admin, otherwise the positive case proves nothing");
    }
    private UUID seedInstanceCredential(UUID actorId) {
        return seedCredential(Credential.OWNER_INSTANCE, null, actorId, "instance-cred");
    }
    private UUID seedUserCredential(UUID ownerId) {
        return seedCredential(Credential.OWNER_USER, ownerId.toString(), ownerId, "user-cred");
    }
    private UUID seedCredential(String ownerType, String ownerId, UUID actorId, String label) {
        Credential created = credentialService.create(new CredentialService.CreateRequest(
                ownerType, ownerId, label, Credential.KIND_TOKEN, Credential.TIER_LEASE,
                new CredentialService.SecretPayload("s3cret", null, null)), actorId.toString());
        credentialIds.add(created.getId());
        return created.getId();
    }
}
