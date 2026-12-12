package com.cc01cc.p.xihe.cp.auth.service;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

class UserAdminIntegrationTest extends AbstractIntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired
    private WorkspaceFixture workspaceFixture;
    private static final String PASSWORD = "User-admin-pass-1";
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService workspaceService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.AuthzContext authzContext;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.JwtTokenProvider jwtTokenProvider;
    private TestRestClient api;
    private final Map<String, String> emailAlias = new java.util.HashMap<>();
    private String actualEmail(String requested) {
        return emailAlias.computeIfAbsent(requested, key ->
                key.replace("@", "-" + UUID.randomUUID().toString().substring(0, 8) + "@"));
    }
    @BeforeEach
    void resetInstanceState() {
        jdbc.update("DELETE FROM config WHERE layer = 'instance' AND domain = 'multiuser-policy'");
        api = new TestRestClient(new org.springframework.http.client.JdkClientHttpRequestFactory());
        api.setFailOnServerErrorsOnly();
        emailAlias.clear();
        jdbc.update("DELETE FROM grant_preset_bindings WHERE scope_type = 'instance'");
        authzContext.invalidateAll();
        jdbc.update("UPDATE users SET status = 'ACTIVE', deleted_at = NULL,"
                + " token_version = 0, session_version = 0");
        jdbc.update("UPDATE instance_owner SET owner_user_id = NULL, assigned_at = NULL, assigned_by = NULL");
    }
    @AfterEach
    void clearMultiuserPolicy() {
        jdbc.update("DELETE FROM config WHERE layer = 'instance' AND domain = 'multiuser-policy'");
    }
    @Test
    void disableKillsBothChannelsAndBlocksLogin() throws Exception {
        String adminToken = adminWithOwner();
        String userId = userIdOf(register("victim-disable@test.com"));
        Tokens victim = login("victim-disable@test.com");
        assertEquals(0, tokenVersion(userId));
        assertEquals(0, sessionVersion(userId));
        ResponseEntity<String> response = patchStatus(adminToken, userId, "DISABLED");
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        assertEquals(1, tokenVersion(userId), "access epoch +1");
        assertEquals(1, sessionVersion(userId), "refresh epoch +1");
        ResponseEntity<String> staleAccess = get(victim.accessToken(), "/api/v1/auth/me");
        assertEquals(HttpStatus.UNAUTHORIZED, staleAccess.getStatusCode(),
                "old access token must be rejected: " + staleAccess.getBody());
        assertTrue(staleAccess.getBody().contains("AUTHORIZATION_REQUIRED"),
                "the rejection comes from the 0580 tv three-state path, not a new code");
        ResponseEntity<String> staleRefresh = post(Map.of("refreshToken", victim.refreshToken()),
                "/api/v1/auth/refresh", null);
        assertEquals(HttpStatus.UNAUTHORIZED, staleRefresh.getStatusCode(),
                "old refresh token must be rejected: " + staleRefresh.getBody());
        ResponseEntity<String> blockedLogin = api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("victim-disable@test.com"), "password", PASSWORD), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, blockedLogin.getStatusCode(),
                "a disabled account cannot log in");
        assertFalse(blockedLogin.getBody().contains("DISABLED"),
                "the refusal must not leak the account state: " + blockedLogin.getBody());
    }
    @Test
    void passwordResetRotatesAndRevokesBothChannels() throws Exception {
        String adminToken = adminWithOwner();
        String userId = userIdOf(register("reset-victim@test.com"));
        Tokens victim = login("reset-victim@test.com");
        ResponseEntity<String> reset = post(null, "/api/v1/users/" + userId + "/password-reset", adminToken);
        assertEquals(HttpStatus.OK, reset.getStatusCode(), reset.getBody());
        String temporaryPassword = objectMapper.readTree(reset.getBody()).path("temporaryPassword").asText();
        assertFalse(temporaryPassword.isBlank(), "the one-time password must be returned once");
        assertEquals(1, tokenVersion(userId));
        assertEquals(1, sessionVersion(userId));
        assertEquals(HttpStatus.UNAUTHORIZED, get(victim.accessToken(), "/api/v1/auth/me").getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, post(Map.of("refreshToken", victim.refreshToken()),
                "/api/v1/auth/refresh", null).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("reset-victim@test.com"), "password", PASSWORD), String.class)
                .getStatusCode());
        assertEquals(HttpStatus.OK, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("reset-victim@test.com"), "password", temporaryPassword), String.class)
                .getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action ="
                        + " 'user_password_reset' AND details LIKE ?", Integer.class,
                "%" + temporaryPassword + "%"),
                "audit rows must not contain the temporary password");
    }
    @Test
    void softDeleteRevokesBothChannelsAndHidesTheRow() throws Exception {
        String adminToken = adminWithOwner();
        String userId = userIdOf(register("soft-deleted@test.com"));
        Tokens victim = login("soft-deleted@test.com");
        assertEquals(HttpStatus.NO_CONTENT,
                delete("/api/v1/users/" + userId, adminToken).getStatusCode());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, deleted_at, token_version, session_version FROM users WHERE id = CAST(? AS UUID)",
                userId);
        assertEquals("DISABLED", row.get("status"));
        assertNotNull(row.get("deleted_at"));
        assertEquals(1, ((Number) row.get("token_version")).intValue());
        assertEquals(1, ((Number) row.get("session_version")).intValue());
        assertEquals(HttpStatus.UNAUTHORIZED, get(victim.accessToken(), "/api/v1/auth/me").getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, post(Map.of("refreshToken", victim.refreshToken()),
                "/api/v1/auth/refresh", null).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("soft-deleted@test.com"), "password", PASSWORD), String.class)
                .getStatusCode());
        assertFalse(listBody(adminToken, "").path("items").toString().contains(userId),
                "the default list must not return soft-deleted rows");
        JsonNode withDeleted = listBody(adminToken, "?includeDeleted=true");
        boolean found = false;
        for (JsonNode item : withDeleted.path("items")) {
            if (userId.equals(item.path("id").asText())) {
                assertFalse(item.path("deletedAt").isNull());
                found = true;
            }
        }
        assertTrue(found, "includeDeleted=true must return the soft-deleted row");
    }
    @Test
    void softDeletedAccountCannotBeModified() throws Exception {
        String adminToken = adminWithOwner();
        String userId = userIdOf(register("deleted-guard@test.com"));
        assertEquals(HttpStatus.NO_CONTENT,
                delete("/api/v1/users/" + userId, adminToken).getStatusCode());
        ResponseEntity<String> reEnable = patchStatus(adminToken, userId, "ACTIVE");
        assertEquals(HttpStatus.CONFLICT, reEnable.getStatusCode(), reEnable.getBody());
        assertTrue(reEnable.getBody().contains("USER_DELETED"), reEnable.getBody());
        assertFalse(reEnable.getBody().contains("\"status\":500"), "must never be a 500");
        ResponseEntity<String> reset = post(null, "/api/v1/users/" + userId + "/password-reset", adminToken);
        assertEquals(HttpStatus.CONFLICT, reset.getStatusCode(), reset.getBody());
        assertTrue(reset.getBody().contains("USER_DELETED"), reset.getBody());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, deleted_at FROM users WHERE id = CAST(? AS UUID)", userId);
        assertEquals("DISABLED", row.get("status"));
        assertNotNull(row.get("deleted_at"));
        assertEquals(HttpStatus.NO_CONTENT,
                delete("/api/v1/users/" + userId, adminToken).getStatusCode());
        assertEquals(1, tokenVersion(userId));
    }
    @Test
    void removingAnAlreadyDisabledAdminIsNotBlockedAsLastAdmin() throws Exception {
        String adminToken = adminWithOwner();
        String disabledAdminId = userIdOf(register("dormant-admin@test.com"));
        grantInstanceRole(disabledAdminId, "ADMIN");
        assertEquals(2, usableAdminCount(), "the owner plus the freshly promoted administrator");
        assertEquals(HttpStatus.OK, patchStatus(adminToken, disabledAdminId, "DISABLED").getStatusCode());
        assertEquals(1, usableAdminCount(), "only the owner is usable now");
        ResponseEntity<String> deleted = delete("/api/v1/users/" + disabledAdminId, adminToken);
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode(), deleted.getBody());
        assertNotNull(jdbc.queryForObject(
                "SELECT deleted_at FROM users WHERE id = CAST(? AS UUID)", Object.class, disabledAdminId));
    }
    @Test
    void enableDoesNotReviveOldCredentials() throws Exception {
        String adminToken = adminWithOwner();
        String userId = userIdOf(register("re-enable@test.com"));
        Tokens victim = login("re-enable@test.com");
        assertEquals(HttpStatus.OK, patchStatus(adminToken, userId, "DISABLED").getStatusCode());
        assertEquals(HttpStatus.OK, patchStatus(adminToken, userId, "ACTIVE").getStatusCode());
        assertEquals(1, tokenVersion(userId), "re-enabling must not bump the epoch");
        assertEquals(1, sessionVersion(userId));
        assertEquals(HttpStatus.UNAUTHORIZED, get(victim.accessToken(), "/api/v1/auth/me").getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, post(Map.of("refreshToken", victim.refreshToken()),
                "/api/v1/auth/refresh", null).getStatusCode());
        assertEquals(HttpStatus.OK, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("re-enable@test.com"), "password", PASSWORD), String.class)
                .getStatusCode(), "the account works again through a fresh login");
    }
    @Test
    void failedLoginsDoNotRevokeTokens() throws Exception {
        adminWithOwner();
        String userId = userIdOf(register("lockout-victim@test.com"));
        Tokens victim = login("lockout-victim@test.com");
        for (int attempt = 0; attempt < 3; attempt++) {
            assertEquals(HttpStatus.UNAUTHORIZED, api.postForEntity(url("/api/v1/auth/login"),
                    Map.of("identifier", actualEmail("lockout-victim@test.com"), "password", "wrong-password"),
                    String.class).getStatusCode());
        }
        assertEquals(0, tokenVersion(userId), "lockout must not bump the access epoch");
        assertEquals(0, sessionVersion(userId), "lockout must not bump the refresh epoch");
        assertEquals(HttpStatus.OK, get(victim.accessToken(), "/api/v1/auth/me").getStatusCode());
    }
    @Test
    void listMatchesSqlAndRespectsFilters() throws Exception {
        String adminToken = adminWithOwner();
        String first = userIdOf(register("list-a@test.com"));
        register("list-b@test.com");
        String promoted = userIdOf(register("list-admin@test.com"));
        grantInstanceRole(promoted, "ADMIN");
        JsonNode all = listBody(adminToken, "?size=100");
        long expectedTotal = jdbc.queryForObject(
                "SELECT COUNT(*) FROM users WHERE deleted_at IS NULL", Long.class);
        assertEquals(expectedTotal, all.path("total").asLong(), "total must equal the SQL count");
        assertEquals(0, all.path("page").asInt());
        assertEquals(100, all.path("size").asInt());
        JsonNode filtered = listBody(adminToken, "?q=" + actualEmail("list-a@test.com").split("@")[0]);
        assertTrue(filtered.path("total").asLong() >= 1);
        assertEquals(first, filtered.path("items").get(0).path("id").asText());
        assertEquals(promoted, all.path("items").get(0).path("id").asText());
        assertFalse(all.toString().contains("password"), "no password material in the view");
        assertFalse(all.toString().contains("Version"), "epoch columns are internal");
        assertEquals(HttpStatus.NOT_FOUND,
                get(adminToken, "/api/v1/users/" + UUID.randomUUID()).getStatusCode());
        String plainUser = register("plain-list@test.com");
        assertEquals(HttpStatus.FORBIDDEN, get(plainUser, "/api/v1/users").getStatusCode(),
                "the management surface is ADMIN-only");
    }
    @Test
    void adminCreatesUserWithOneTimePassword() throws Exception {
        String adminToken = adminWithOwner();
        ResponseEntity<String> created = post(Map.of("email", actualEmail("provisioned@test.com"), "role", "USER"),
                "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        JsonNode body = objectMapper.readTree(created.getBody());
        String temporaryPassword = body.path("temporaryPassword").asText();
        String newUserId = body.path("user").path("id").asText();
        assertFalse(temporaryPassword.isBlank());
        assertEquals(HttpStatus.OK, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("provisioned@test.com"), "password", temporaryPassword), String.class)
                .getStatusCode(), "the provisioned account can log in with the generated password");
        ResponseEntity<String> duplicateEmail = post(
                Map.of("email", actualEmail("provisioned@test.com")), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CONFLICT, duplicateEmail.getStatusCode());
        assertTrue(duplicateEmail.getBody().contains("EMAIL_TAKEN"));
        ResponseEntity<String> firstWithUsername = post(
                Map.of("email", actualEmail("dup-owner@test.com"), "username", "dupuser"), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CREATED, firstWithUsername.getStatusCode(), firstWithUsername.getBody());
        ResponseEntity<String> duplicateUsername = post(
                Map.of("email", actualEmail("another@test.com"), "username", "dupuser"), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CONFLICT, duplicateUsername.getStatusCode());
        assertTrue(duplicateUsername.getBody().contains("USERNAME_TAKEN"));
        ResponseEntity<String> uppercaseUsername = post(
                Map.of("email", actualEmail("another-upper@test.com"), "username", "BadName"), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CREATED, uppercaseUsername.getStatusCode(), uppercaseUsername.getBody());
        ResponseEntity<String> invalidUsername = post(
                Map.of("email", actualEmail("another2@test.com"), "username", "Bad Name"), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.BAD_REQUEST, invalidUsername.getStatusCode());
        assertTrue(invalidUsername.getBody().contains("USERNAME_INVALID"));
        ResponseEntity<String> withPassword = post(Map.of("email", actualEmail("explicit-pw@test.com"),
                "password", "explicit-pass-1"), "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CREATED, withPassword.getStatusCode());
        assertFalse(withPassword.getBody().contains("temporaryPassword"),
                "no temporary password is returned when the caller supplies one");
        assertEquals(HttpStatus.OK, api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail("explicit-pw@test.com"), "password", "explicit-pass-1"), String.class)
                .getStatusCode());
        assertNotNull(newUserId);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action = 'user_created'"
                + " AND resource_id = ?", Integer.class, newUserId));
    }
    @Test
    void userCreateDoorHonoursUnlimitedAndHardCap() throws Exception {
        String adminToken = adminWithOwner();
        int baseline = jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE deleted_at IS NULL AND status = 'ACTIVE'",
                Integer.class);
        setMultiuserPolicy("maxUsers", "0");
        ResponseEntity<String> unlimited = post(
                Map.of("email", actualEmail("quota-unlimited@test.com")),
                "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CREATED, unlimited.getStatusCode(), unlimited.getBody());
        int afterUnlimited = jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE deleted_at IS NULL AND status = 'ACTIVE'",
                Integer.class);
        setMultiuserPolicy("maxUsers", Integer.toString(afterUnlimited));
        ResponseEntity<String> refused = post(
                Map.of("email", actualEmail("quota-refused@test.com")),
                "/api/v1/users", adminToken);
        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode());
        assertTrue(refused.getBody().contains("PRINCIPAL_QUOTA_EXCEEDED"), refused.getBody());
        assertEquals(afterUnlimited, jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE deleted_at IS NULL AND status = 'ACTIVE'",
                Integer.class), "a refused create must not insert a row");
        setMultiuserPolicy("maxUsers", "0");
        assertTrue(baseline > 0);
    }
    private void setMultiuserPolicy(String key, String value) {
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy' AND config_key = ?", key);
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy', ?, ?, 'test', now(), now())",
                UUID.randomUUID(), key, value);
    }
    @Test
    void guardsBlockSelfOwnerAndLastAdmin() throws Exception {
        String ownerToken = adminWithOwner();
        String ownerId = userIdOf(ownerToken);
        String secondAdminToken = loginToken(promoteNewAdmin("guard-admin@test.com"));
        String secondAdminId = userIdOf(secondAdminToken);
        int denialsBefore = auditCount("user_admin_action_denied");
        ResponseEntity<String> self = patchStatus(ownerToken, ownerId, "DISABLED");
        assertEquals(HttpStatus.CONFLICT, self.getStatusCode());
        assertTrue(self.getBody().contains("SELF_OPERATION_FORBIDDEN"), self.getBody());
        ResponseEntity<String> ownerGuard = patchStatus(secondAdminToken, ownerId, "DISABLED");
        assertEquals(HttpStatus.CONFLICT, ownerGuard.getStatusCode());
        assertTrue(ownerGuard.getBody().contains("INSTANCE_OWNER_PROTECTED"), ownerGuard.getBody());
        assertEquals(2, usableAdminCount(), "owner + second administrator are both usable");
        ResponseEntity<String> disablePeer = patchStatus(ownerToken, secondAdminId, "DISABLED");
        assertEquals(HttpStatus.OK, disablePeer.getStatusCode(), disablePeer.getBody());
        assertEquals(1, usableAdminCount(), "the caller remains the only usable administrator");
        assertTrue(auditCount("user_admin_action_denied") >= denialsBefore + 2,
                "every refusal writes a durable audit row");
    }
    @Test
    void concurrentDemoteAndDisableKeepOneUsableAdmin() throws Exception {
        String ownerToken = adminWithOwner();
        String ownerId = userIdOf(ownerToken);
        String otherToken = loginToken(promoteNewAdmin("race-admin@test.com"));
        String otherId = userIdOf(otherToken);
        assertEquals(2, usableAdminCount(), "owner + race administrator");
        String demoting = ownerToken;
        String disabling = otherToken;
        String demoteTarget = otherId;
        String disableTarget = ownerId;
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Callable<ResponseEntity<String>>> tasks = new ArrayList<>();
            tasks.add(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                demoteInstanceRole(demoteTarget, "USER");
                return ResponseEntity.ok().build();
            });
            tasks.add(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return patchStatus(disabling, disableTarget, "DISABLED");
            });
            List<Future<ResponseEntity<String>>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<ResponseEntity<String>> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS).getStatusCode().value());
            }
        } finally {
            pool.shutdownNow();
        }
        assertFalse(statuses.contains(503), "lock wait exceeded cp.lock-timeout-ms: " + statuses);
        assertFalse(statuses.contains(500), "no guard may surface as a 500: " + statuses);
        assertTrue(statuses.contains(409), "disabling the owner must be refused: " + statuses);
        assertTrue(usableAdminCount() >= 1,
                "the instance must keep at least one usable ADMIN, statuses=" + statuses
                        + " owner=" + ownerId);
    }
    @Test
    void instanceAdminAndWorkspaceOwnerDoNotCrossPlanes() throws Exception {
        String instanceAdminToken = adminWithOwner();
        String workspaceOwnerToken = register("ws-owner@test.com");
        String workspaceOwnerId = userIdOf(workspaceOwnerToken);
        String workspaceId = workspaceFixture
                .createOwnedWorkspace("User admin plane workspace", workspaceOwnerId)
                .getId().toString();
        String memberId = userIdOf(register("ws-member@test.com"));
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " scope_id, granted_at) SELECT gen_random_uuid(), r.id, 'user', CAST(? AS UUID),"
                + " 'workspace', CAST(? AS UUID), NOW() FROM grant_presets r WHERE r.name = 'WS_VIEWER'",
                memberId, workspaceId);
        assertEquals(HttpStatus.OK,
                get(workspaceOwnerToken, "/api/v1/workspaces/" + workspaceId + "/members").getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, statusOfRetiredRoleSurface(workspaceOwnerToken),
                "PLAN-0610 W3-2b: the instance role surface is retired");
        assertEquals(HttpStatus.FORBIDDEN, patchStatus(workspaceOwnerToken, workspaceOwnerId, "DISABLED")
                .getStatusCode(), "a workspace OWNER must not reach the instance status surface");
        ResponseEntity<String> ownerAttempt = api.exchange(url("/api/v1/instance/owner"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("targetUserId", workspaceOwnerId, "password", PASSWORD),
                        authHeaders(workspaceOwnerToken)), String.class);
        assertEquals(HttpStatus.FORBIDDEN, ownerAttempt.getStatusCode());
        assertTrue(ownerAttempt.getBody().contains("FORBIDDEN"), ownerAttempt.getBody());
        assertEquals(HttpStatus.OK,
                get(instanceAdminToken, "/api/v1/workspaces/" + workspaceId + "/members").getStatusCode());
        ResponseEntity<String> adminPatchMember = api.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/members/" + memberId), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("role", "EDITOR"), authHeaders(instanceAdminToken)), String.class);
        assertEquals(HttpStatus.FORBIDDEN, adminPatchMember.getStatusCode(),
                "an instance ADMIN must not change workspace member roles");
        ResponseEntity<String> adminRemove = delete(
                "/api/v1/workspaces/" + workspaceId + "/members/" + memberId, instanceAdminToken);
        assertTrue(adminRemove.getStatusCode().is2xxSuccessful(),
                "emergency removal must stay available to the instance ADMIN: " + adminRemove.getBody());
        assertEquals(HttpStatus.OK, get(instanceAdminToken, "/api/v1/instance/owner").getStatusCode());
    }
    private record Tokens(String accessToken, String refreshToken) {}
    private String adminWithOwner() throws Exception {
        String token = register("instance-owner-admin@test.com");
        String userId = userIdOf(token);
        grantInstanceRole(userId, "ADMIN");
        jdbc.update("UPDATE instance_owner SET owner_user_id = CAST(? AS UUID), assigned_at = NOW()"
                + " WHERE id = 1", userId);
        return loginToken("instance-owner-admin@test.com");
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer roleGrantMaterializer;
    private void grantInstanceRole(String userId, String roleName) {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " granted_at) SELECT CAST(? AS UUID), r.id, 'user', CAST(? AS UUID), 'instance',"
                + " NOW() FROM grant_presets r WHERE r.name = ?",
                UUID.randomUUID().toString(), userId, roleName);
        roleGrantMaterializer.materializeSubject("user", UUID.fromString(userId), null, null);
        authzContext.invalidate(UUID.fromString(userId));
    }
    private void demoteInstanceRole(String userId, String roleName) {
        grantInstanceRole(userId, roleName);
    }
    private String promoteNewAdmin(String email) throws Exception {
        register(email);
        String userId = jdbc.queryForObject("SELECT CAST(id AS VARCHAR) FROM users WHERE email = ?",
                String.class, actualEmail(email));
        grantInstanceRole(userId, "ADMIN");
        return email;
    }
    private String register(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/register"),
                Map.of("email", actualEmail(email), "password", PASSWORD, "name", "UserAdmin"), String.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }
    private String loginToken(String email) throws Exception {
        return login(email).accessToken();
    }
    private Tokens login(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", actualEmail(email), "password", PASSWORD), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        JsonNode body = objectMapper.readTree(response.getBody());
        return new Tokens(body.path("accessToken").asText(), body.path("refreshToken").asText());
    }
    private String userIdOf(String accessToken) {
        return jwtTokenProvider.getUserIdFromToken(accessToken);
    }
    private String workspaceOf(String userId) {
        return jdbc.queryForObject("SELECT scope_id FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = ? AND scope_type = 'workspace' LIMIT 1",
                String.class, UUID.fromString(userId));
    }
    private int tokenVersion(String userId) {
        return jdbc.queryForObject("SELECT token_version FROM users WHERE id = CAST(? AS UUID)",
                Integer.class, userId);
    }
    private int sessionVersion(String userId) {
        return jdbc.queryForObject("SELECT session_version FROM users WHERE id = CAST(? AS UUID)",
                Integer.class, userId);
    }
    private int usableAdminCount() {
        return jdbc.queryForObject("SELECT COUNT(DISTINCT b.subject_id) FROM grant_preset_bindings b"
                + " JOIN users u ON u.id = b.subject_id JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'user' AND b.scope_type = 'instance'"
                + " AND r.name IN ('ADMIN', 'SUPER_ADMIN')"
                + " AND u.status = 'ACTIVE' AND u.deleted_at IS NULL", Integer.class);
    }
    private int auditCount(String action) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action = ?", Integer.class, action);
    }
    private HttpHeaders authHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return headers;
    }
    private JsonNode listBody(String token, String queryString) throws Exception {
        ResponseEntity<String> response = get(token, "/api/v1/users" + queryString);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody());
    }
    private ResponseEntity<String> get(String token, String path) {
        return api.exchange(url(path), HttpMethod.GET, new HttpEntity<>(authHeaders(token)), String.class);
    }
    private ResponseEntity<String> post(Object body, String path, String token) {
        HttpHeaders headers = token == null ? new HttpHeaders() : authHeaders(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return api.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
    private ResponseEntity<String> patchStatus(String token, String targetUserId, String status) {
        return api.exchange(url("/api/v1/users/" + targetUserId + "/status"), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("status", status), authHeaders(token)), String.class);
    }
    private org.springframework.http.HttpStatusCode statusOfRetiredRoleSurface(String token) {
        return api.exchange(url("/api/v1/users/" + UUID.randomUUID() + "/role"), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("role", "ADMIN"), authHeaders(token)), String.class).getStatusCode();
    }
    private ResponseEntity<String> delete(String path, String token) {
        return api.exchange(url(path), HttpMethod.DELETE, new HttpEntity<>(authHeaders(token)), String.class);
    }
}
