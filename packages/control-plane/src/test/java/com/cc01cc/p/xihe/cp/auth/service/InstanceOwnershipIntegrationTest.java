package com.cc01cc.p.xihe.cp.auth.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import org.springframework.jdbc.core.JdbcTemplate;

class InstanceOwnershipIntegrationTest extends AbstractIntegrationTest {
    private static final String PASSWORD = "Ownership-pass-1";
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private GrantDefaultService grantDefaultService;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.JwtTokenProvider jwtTokenProvider;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.AuthzContext authzContext;
    private TestRestClient api;
    @BeforeEach
    void resetInstanceState() {
        api = new TestRestClient(new org.springframework.http.client.JdkClientHttpRequestFactory());
        api.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.HttpStatusCode statusCode) {
                return statusCode.is5xxServerError();
            }
        });
        jdbc.update("DELETE FROM grant_preset_bindings WHERE scope_type = 'instance'");
        jdbc.update("UPDATE users SET token_version = 0");
        jdbc.update("UPDATE instance_owner SET owner_user_id = NULL, assigned_at = NULL, assigned_by = NULL");
    }
    @Test
    void baselineBackfillPicksEarliestAdminWithTieBreak() throws Exception {
        String first = register("tie-a@test.com");
        String second = register("tie-b@test.com");
        String firstId = userIdOf(first);
        String secondId = userIdOf(second);
        promote(firstId);
        promote(secondId);
        jdbc.update("UPDATE users SET created_at = TIMESTAMPTZ '2026-01-01 00:00:00+00'"
                + " WHERE id IN (CAST(? AS UUID), CAST(? AS UUID))", firstId, secondId);
        String expected = firstId.compareTo(secondId) < 0 ? firstId : secondId;
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM instance_owner", Integer.class),
                "the baseline seed inserts exactly one singleton row");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history"
                + " WHERE version = '2' AND success = true", Integer.class),
                "the baseline seed must be recorded once as successful");
        assertEquals(0, jdbc.queryForObject("SELECT token_version FROM users WHERE id = CAST(? AS UUID)",
                Integer.class, firstId), "the baseline initializes the epoch of new rows to 0");
        runShippedBackfill();
        assertEquals(UUID.fromString(expected), jdbc.queryForObject(
                        "SELECT owner_user_id FROM instance_owner WHERE id = 1", UUID.class),
                "backfill must be deterministic: ORDER BY created_at, id LIMIT 1");
        jdbc.update("UPDATE instance_owner SET owner_user_id = CAST(? AS UUID) WHERE id = 1", secondId);
        runShippedBackfill();
        assertEquals(UUID.fromString(secondId), jdbc.queryForObject(
                "SELECT owner_user_id FROM instance_owner WHERE id = 1", UUID.class),
                "o.owner_user_id IS NULL guard keeps a transferred pointer intact");
    }
    private void runShippedBackfill() {
        jdbc.update("UPDATE instance_owner o SET owner_user_id = ("
                + " SELECT b.subject_id FROM grant_preset_bindings b"
                + " JOIN grant_presets r ON r.id = b.role_id"
                + " JOIN users u ON u.id = b.subject_id"
                + " WHERE b.scope_type = 'instance' AND b.subject_type = 'user'"
                + "   AND r.name = 'ADMIN' AND u.deleted_at IS NULL"
                + " ORDER BY u.created_at, u.id LIMIT 1),"
                + " assigned_at = NOW(), assigned_by = NULL, updated_at = NOW()"
                + " WHERE o.id = 1 AND o.owner_user_id IS NULL");
    }
    @Test
    void ownerReadHidesAccountIdentifiers() throws Exception {
        String ownerToken = register("owner-read@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        assignOwner(ownerId);
        ownerToken = login("owner-read@test.com");
        ResponseEntity<String> response = get(ownerToken, "/api/v1/instance/owner");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode body = objectMapper.readTree(response.getBody());
        assertEquals(ownerId, body.path("ownerUserId").asText());
        assertTrue(body.path("isCurrentUser").asBoolean());
        assertFalse(body.has("username") || body.has("email") || body.has("name"),
                "owner read must not be an account-enumeration side channel: " + response.getBody());
        String otherToken = register("other-read@test.com");
        JsonNode otherView = objectMapper.readTree(get(otherToken, "/api/v1/instance/owner").getBody());
        assertFalse(otherView.path("isCurrentUser").asBoolean());
    }
    @Test
    void threeEpochStatesAre401AndNever500() throws Exception {
        String ownerToken = register("epoch-states@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        assignOwner(ownerId);
        ownerToken = login("epoch-states@test.com");
        String t1 = jwtTokenProvider.createAccessToken("internal-service", "x@test.com", 0);
        assertEquals(HttpStatus.UNAUTHORIZED, get(t1, "/api/v1/instance/owner").getStatusCode());
        String t2 = jwtTokenProvider.createAccessToken(
                UUID.randomUUID().toString(), "ghost@test.com", 0);
        assertEquals(HttpStatus.UNAUTHORIZED, get(t2, "/api/v1/instance/owner").getStatusCode());
        String t3 = jwtTokenProvider.createAccessToken(ownerId, "epoch-states@test.com", 99);
        ResponseEntity<String> t3Response = get(t3, "/api/v1/instance/owner");
        assertEquals(HttpStatus.UNAUTHORIZED, t3Response.getStatusCode());
        assertFalse(t3Response.getBody().contains("\"status\":500"));
        assertEquals(HttpStatus.OK, get(ownerToken, "/api/v1/instance/owner").getStatusCode());
    }
    @Test
    void transferRequiresOwnerPasswordAndAuditsThePointerMove() throws Exception {
        String ownerToken = register("transfer-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        assignOwner(ownerId);
        ownerToken = login("transfer-owner@test.com");
        String targetToken = register("transfer-target@test.com");
        String targetId = userIdOf(targetToken);
        promote(targetId);
        int auditsBefore = auditCount("instance_owner_transferred");
        ResponseEntity<String> wrongPassword = putOwner(ownerToken, targetId, "definitely-wrong");
        assertEquals(HttpStatus.UNAUTHORIZED, wrongPassword.getStatusCode());
        assertTrue(wrongPassword.getBody().contains("INVALID_CREDENTIALS"));
        assertEquals(ownerId, currentOwnerId(), "a failed re-authentication must not move the pointer");
        assertEquals(auditsBefore, auditCount("instance_owner_transferred"));
        ResponseEntity<String> ok = putOwner(ownerToken, targetId, PASSWORD);
        assertEquals(HttpStatus.OK, ok.getStatusCode(), ok.getBody());
        assertEquals(targetId, currentOwnerId());
        assertEquals(auditsBefore + 1, auditCount("instance_owner_transferred"));
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT user_id, resource_id, details FROM audit_logs WHERE action = 'instance_owner_transferred'"
                        + " ORDER BY created_at DESC LIMIT 1");
        assertEquals(UUID.fromString(ownerId), audit.get("user_id"), "actor is the previous owner");
        assertEquals(targetId, audit.get("resource_id"));
        assertFalse(String.valueOf(audit.get("details")).contains(PASSWORD),
                "audit must never contain the password");
        assertEquals("ADMIN", roleOf(ownerId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM instance_owner", Integer.class));
        String newOwnerToken = login("transfer-target@test.com");
        assertTrue(objectMapper.readTree(get(newOwnerToken, "/api/v1/instance/owner").getBody())
                .path("isCurrentUser").asBoolean());
    }
    @Test
    void transferRejectsNonOwnerCallerAndNonAdminTarget() throws Exception {
        String ownerToken = register("guard-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        assignOwner(ownerId);
        ownerToken = login("guard-owner@test.com");
        String adminToken = register("guard-admin@test.com");
        String plainUserToken = register("guard-user@test.com");
        String plainUserId = userIdOf(plainUserToken);
        promote(userIdOf(adminToken));
        ResponseEntity<String> notOwner = putOwner(adminToken, plainUserId, PASSWORD);
        assertEquals(HttpStatus.FORBIDDEN, notOwner.getStatusCode());
        assertTrue(notOwner.getBody().contains("NOT_INSTANCE_OWNER"), notOwner.getBody());
        promote(userIdOf(adminToken));
        ResponseEntity<String> notAdmin = putOwner(ownerToken, plainUserId, PASSWORD);
        assertEquals(HttpStatus.CONFLICT, notAdmin.getStatusCode());
        assertTrue(notAdmin.getBody().contains("OWNER_TARGET_NOT_ADMIN"));
        ResponseEntity<String> missing = putOwner(ownerToken, UUID.randomUUID().toString(), PASSWORD);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertTrue(missing.getBody().contains("USER_NOT_FOUND"));
    }
    @Test
    void transferRewritesSuperAdminBindingsAtomically() throws Exception {
        String ownerToken = register("t43-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        ownerToken = login("t43-owner@test.com");
        String targetToken = register("t43-target@test.com");
        String targetId = userIdOf(targetToken);
        promote(targetId);
        authzContext.invalidateAll();
        assertEquals(List.of("SUPER_ADMIN"), instanceTierRoles(ownerId));
        assertEquals(List.of("ADMIN"), instanceTierRoles(targetId));
        assertTrue(authzContext.isInstanceSuper(UUID.fromString(ownerId)));
        int ownerEpochBefore = tokenVersion(ownerId);
        int targetEpochBefore = tokenVersion(targetId);
        int ownerAuditsBefore = auditCount("authorization_instance_super_admin_transferred");
        ResponseEntity<String> ok = putOwner(ownerToken, targetId, PASSWORD);
        assertEquals(HttpStatus.OK, ok.getStatusCode(), ok.getBody());
        assertEquals(targetId, currentOwnerId());
        assertEquals(List.of("SUPER_ADMIN"), instanceTierRoles(targetId),
                "the incoming owner holds exactly one instance tier binding (SUPER_ADMIN)");
        assertEquals(List.of("ADMIN"), instanceTierRoles(ownerId),
                "the outgoing owner is downgraded to ADMIN, not left without a tier");
        assertEquals(materializableSeedAtoms(SystemGrantPresetCatalog.SUPER_ADMIN),
                atomRowCount("user", UUID.fromString(targetId)),
                "SUPER_ADMIN materializes every action atom (capability atoms stay out of grants)");
        assertEquals(materializableSeedAtoms(SystemGrantPresetCatalog.ADMIN),
                atomRowCount("user", UUID.fromString(ownerId)),
                "ADMIN materializes the user default set plus the three credential atoms");
        authzContext.invalidateAll();
        assertTrue(authzContext.isInstanceSuper(UUID.fromString(targetId)),
                "the new owner resolves cap:instance:super");
        assertFalse(authzContext.isInstanceSuper(UUID.fromString(ownerId)),
                "the previous owner no longer resolves cap:instance:super");
        assertTrue(authzContext.isInstanceAdmin(UUID.fromString(ownerId)));
        assertEquals(ownerEpochBefore + 1, tokenVersion(ownerId),
                "I4: the outgoing owner's epoch moves in the same transaction");
        assertEquals(targetEpochBefore + 1, tokenVersion(targetId),
                "I4: the incoming owner's epoch moves in the same transaction");
        assertEquals(ownerAuditsBefore + 1,
                auditCount("authorization_instance_super_admin_transferred"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                        + " WHERE r.name = 'SUPER_ADMIN' AND b.scope_type = 'instance'"
                        + " AND b.subject_id = CAST(? AS UUID)", Integer.class, targetId));
        assertTrue(activeSuperAdminBindings() >= 1,
                "I5: the instance still has at least one ACTIVE super administrator");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                        + " WHERE r.name = 'SUPER_ADMIN' AND b.scope_type = 'instance'"
                        + " AND b.subject_id = CAST(? AS UUID)", Integer.class, ownerId),
                "the outgoing owner must not keep a second SUPER_ADMIN binding");
    }
    @Test
    void transferRejectsDisabledTargetWithoutChangingAnything() throws Exception {
        String ownerToken = register("t43-disabled-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        ownerToken = login("t43-disabled-owner@test.com");
        String targetId = userIdOf(register("t43-disabled-target@test.com"));
        promote(targetId);
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = CAST(? AS UUID)", targetId);
        String before = transferState();
        int auditsBefore = auditCount("instance_owner_transferred");
        ResponseEntity<String> denied = putOwner(ownerToken, targetId, PASSWORD);
        assertEquals(HttpStatus.CONFLICT, denied.getStatusCode(), denied.getBody());
        assertTrue(denied.getBody().contains("OWNER_TARGET_UNAVAILABLE"), denied.getBody());
        assertEquals(ownerId, currentOwnerId());
        assertEquals(before, transferState(), "pointer/bindings/atoms/epochs must not change");
        assertEquals(auditsBefore, auditCount("instance_owner_transferred"));
    }
    @Test
    void transferRejectsSoftDeletedTargetWithoutChangingAnything() throws Exception {
        String ownerToken = register("t43-deleted-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        ownerToken = login("t43-deleted-owner@test.com");
        String targetId = userIdOf(register("t43-deleted-target@test.com"));
        promote(targetId);
        jdbc.update("UPDATE users SET deleted_at = NOW(), status = 'DISABLED'"
                + " WHERE id = CAST(? AS UUID)", targetId);
        String before = transferState();
        ResponseEntity<String> denied = putOwner(ownerToken, targetId, PASSWORD);
        assertEquals(HttpStatus.CONFLICT, denied.getStatusCode(), denied.getBody());
        assertTrue(denied.getBody().contains("USER_DELETED"), denied.getBody());
        assertEquals(ownerId, currentOwnerId());
        assertEquals(before, transferState());
    }
    @Test
    void emergencyClaimRequiresReasonAndClaimsAnUnownedInstance() throws Exception {
        String adminToken = register("m15-unowned@test.com");
        String adminId = userIdOf(adminToken);
        promote(adminId);
        adminToken = login("m15-unowned@test.com");
        assertNull(currentOwnerId(), "the fixture starts unowned");
        int emergencyAuditsBefore = auditCount("instance_owner_emergency_transferred");
        ResponseEntity<String> noReason = putOwner(adminToken, adminId, PASSWORD);
        assertEquals(HttpStatus.BAD_REQUEST, noReason.getStatusCode(), noReason.getBody());
        assertTrue(noReason.getBody().contains("INVALID_REQUEST"), noReason.getBody());
        assertNull(currentOwnerId(), "a refused emergency claim must not move the pointer");
        assertEquals(emergencyAuditsBefore, auditCount("instance_owner_emergency_transferred"),
                "a refused emergency claim must not write the emergency audit");
        ResponseEntity<String> ok = putOwner(adminToken, adminId, PASSWORD, "recover unowned instance");
        assertEquals(HttpStatus.OK, ok.getStatusCode(), ok.getBody());
        assertEquals(adminId, currentOwnerId());
        assertEquals("SUPER_ADMIN", roleOf(adminId));
        assertTrue(activeSuperAdminBindings() >= 1, "the emergency claim must leave a usable SUPER_ADMIN");
        assertEquals(emergencyAuditsBefore + 1, auditCount("instance_owner_emergency_transferred"));
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT user_id, resource_id, details FROM audit_logs"
                        + " WHERE action = 'instance_owner_emergency_transferred'"
                        + " ORDER BY created_at DESC LIMIT 1");
        assertEquals(UUID.fromString(adminId), audit.get("user_id"));
        assertEquals(adminId, audit.get("resource_id"));
        String details = String.valueOf(audit.get("details"));
        assertTrue(details.contains("from=<none>"), details);
        assertTrue(details.contains("reason=recover unowned instance"), details);
        assertFalse(details.contains(PASSWORD), "the audit must never contain the password");
    }
    @Test
    void emergencyTransferRepairsAnOwnerDisabledOutsideTheLifecycle() throws Exception {
        String ownerToken = register("m15-broken-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        String adminToken = register("m15-repair-admin@test.com");
        String adminId = userIdOf(adminToken);
        promote(adminId);
        adminToken = login("m15-repair-admin@test.com");
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = CAST(? AS UUID)", ownerId);
        int emergencyAuditsBefore = auditCount("instance_owner_emergency_transferred");
        ResponseEntity<String> ok = putOwner(adminToken, adminId, PASSWORD,
                "owner account disabled by hand");
        assertEquals(HttpStatus.OK, ok.getStatusCode(), ok.getBody());
        assertEquals(adminId, currentOwnerId());
        assertEquals("SUPER_ADMIN", roleOf(adminId));
        assertEquals("ADMIN", roleOf(ownerId), "the broken owner is demoted, not left as a tier hole");
        assertTrue(activeSuperAdminBindings() >= 1, "I5: a usable SUPER_ADMIN must remain");
        assertEquals(emergencyAuditsBefore + 1, auditCount("instance_owner_emergency_transferred"));
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT user_id, resource_id, details FROM audit_logs"
                        + " WHERE action = 'instance_owner_emergency_transferred'"
                        + " ORDER BY created_at DESC LIMIT 1");
        assertEquals(UUID.fromString(adminId), audit.get("user_id"));
        assertEquals(adminId, audit.get("resource_id"));
        String details = String.valueOf(audit.get("details"));
        assertTrue(details.contains("from=" + ownerId), details);
        assertTrue(details.contains("reason=owner account disabled by hand"), details);
        assertFalse(details.contains(PASSWORD), "the audit must never contain the password");
    }
    @Test
    void transferToTheCurrentOwnerStaysAnIdempotentNoOp() throws Exception {
        String ownerToken = register("m15-same-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        ownerToken = login("m15-same-owner@test.com");
        int epochBefore = tokenVersion(ownerId);
        int ownerAuditsBefore = auditCount("instance_owner_transferred");
        int policyAuditsBefore = auditCount("authorization_instance_super_admin_transferred");
        ResponseEntity<String> replay = putOwner(ownerToken, ownerId, PASSWORD);
        assertEquals(HttpStatus.OK, replay.getStatusCode(), replay.getBody());
        assertEquals(ownerId, currentOwnerId());
        assertEquals(List.of("SUPER_ADMIN"), instanceTierRoles(ownerId),
                "the replay must not create a second tier binding or demote the owner");
        assertEquals(epochBefore + 1, tokenVersion(ownerId),
                "the binding rewrite still bumps the owner epoch exactly once");
        assertEquals(ownerAuditsBefore + 1, auditCount("instance_owner_transferred"));
        assertEquals(policyAuditsBefore + 1, auditCount("authorization_instance_super_admin_transferred"));
    }
    @Test
    void transferAndEmergencyRepairLeaveInstanceResourcesByteIdentical() throws Exception {
        String connectionId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO provider_connections (id, owner_type, owner_id, provider_id,"
                        + " connection_key, api_type_id, api_type_version, label, enabled, status,"
                        + " model_discovery, revision, created_at, updated_at)"
                        + " VALUES (CAST(? AS UUID), 'INSTANCE', 'instance', 'deepseek',"
                        + " 'instance-default', 'openai-compatible', 1, 'instance seed', TRUE,"
                        + " 'READY', 'remote-models', 4, NOW(), NOW())",
                connectionId);
        try {
            String ownerToken = register("m15-res-owner@test.com");
            String ownerId = userIdOf(ownerToken);
            promote(ownerId);
            grantInstanceRole(ownerId, "SUPER_ADMIN");
            assignOwner(ownerId);
            ownerToken = login("m15-res-owner@test.com");
            String targetId = userIdOf(register("m15-res-target@test.com"));
            promote(targetId);
            String rescueToken = register("m15-res-rescue@test.com");
            String rescueId = userIdOf(rescueToken);
            promote(rescueId);
            rescueToken = login("m15-res-rescue@test.com");
            String resourcesBefore = instanceConnectionSnapshot();
            int connectionAuditsBefore = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM provider_connection_audit", Integer.class);
            ResponseEntity<String> normal = putOwner(ownerToken, targetId, PASSWORD);
            assertEquals(HttpStatus.OK, normal.getStatusCode(), normal.getBody());
            assertEquals(resourcesBefore, instanceConnectionSnapshot(),
                    "a normal transfer must not touch an INSTANCE provider connection");
            jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = CAST(? AS UUID)", targetId);
            ResponseEntity<String> emergency = putOwner(rescueToken, rescueId, PASSWORD,
                    "recover after owner was disabled");
            assertEquals(HttpStatus.OK, emergency.getStatusCode(), emergency.getBody());
            assertEquals(resourcesBefore, instanceConnectionSnapshot(),
                    "an emergency repair must not touch an INSTANCE provider connection");
            assertEquals(connectionAuditsBefore, jdbc.queryForObject(
                            "SELECT COUNT(*) FROM provider_connection_audit", Integer.class),
                    "no provider-connection audit row may appear");
        } finally {
            jdbc.update("DELETE FROM provider_connections WHERE id = CAST(? AS UUID)", connectionId);
        }
    }
    @Test
    void transferRequiresTheTargetToHoldTheInstanceAdminCapability() throws Exception {
        String ownerToken = register("t43-cap-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        grantInstanceRole(ownerId, "SUPER_ADMIN");
        assignOwner(ownerId);
        ownerToken = login("t43-cap-owner@test.com");
        String targetId = userIdOf(register("t43-cap-target@test.com"));
        String before = transferState();
        ResponseEntity<String> denied = putOwner(ownerToken, targetId, PASSWORD);
        assertEquals(HttpStatus.CONFLICT, denied.getStatusCode(), denied.getBody());
        assertTrue(denied.getBody().contains("OWNER_TARGET_NOT_ADMIN"), denied.getBody());
        assertEquals(ownerId, currentOwnerId());
        assertEquals(before, transferState());
    }
    @Test
    void concurrentOwnerTransfersAllowExactlyOneWinner() throws Exception {
        String ownerToken = register("xfer-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        promote(ownerId);
        assignOwner(ownerId);
        ownerToken = login("xfer-owner@test.com");
        String firstTargetId = userIdOf(register("xfer-target-a@test.com"));
        String secondTargetId = userIdOf(register("xfer-target-b@test.com"));
        promote(firstTargetId);
        promote(secondTargetId);
        int auditsBefore = auditCount("instance_owner_transferred");
        String caller = ownerToken;
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Callable<ResponseEntity<String>>> tasks = new ArrayList<>();
            tasks.add(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return putOwner(caller, firstTargetId, PASSWORD);
            });
            tasks.add(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return putOwner(caller, secondTargetId, PASSWORD);
            });
            List<Future<ResponseEntity<String>>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<ResponseEntity<String>> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS).getStatusCode().value());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, statuses.stream().filter(status -> status == 200).count(),
                "exactly one transfer may succeed, got " + statuses);
        assertEquals(1, statuses.stream().filter(status -> status == 403 || status == 401).count(),
                "the loser must be refused with 403 NOT_INSTANCE_OWNER or 401 (stale epoch), got "
                        + statuses);
        assertFalse(statuses.contains(503), "lock wait exceeded cp.lock-timeout-ms: " + statuses);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM instance_owner", Integer.class));
        String owner = currentOwnerId();
        assertTrue(owner.equals(firstTargetId) || owner.equals(secondTargetId),
                "the owner must be exactly one of the two targets, got " + owner);
        assertEquals(auditsBefore + 1, auditCount("instance_owner_transferred"),
                "only the winning transfer is audited");
    }
    private String register(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/register"),
                Map.of("email", email, "password", PASSWORD, "name", "Ownership"), String.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }
    private String login(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", email, "password", PASSWORD), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }
    private String userIdOf(String token) {
        return jwtTokenProvider.getUserIdFromToken(token);
    }
    private JsonNode tokens(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", email, "password", PASSWORD), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody());
    }
    private String workspaceOfMember(String userId) {
        return jdbc.queryForObject("SELECT scope_id FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = ? AND scope_type = 'workspace' LIMIT 1",
                String.class, UUID.fromString(userId));
    }
    private void promote(String userId) {
        grantInstanceRole(userId, "ADMIN");
    }
    private void grantInstanceRole(String userId, String roleName) {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " granted_at) SELECT CAST(? AS UUID), r.id, 'user', CAST(? AS UUID), 'instance',"
                + " NOW() FROM grant_presets r WHERE r.name = ?",
                UUID.randomUUID().toString(), userId, roleName);
        authzContext.invalidate(UUID.fromString(userId));
    }
    private void assignOwner(String userId) {
        jdbc.update("UPDATE instance_owner SET owner_user_id = CAST(? AS UUID), assigned_at = NOW()"
                + " WHERE id = 1", userId);
    }
    private String currentOwnerId() {
        UUID owner = jdbc.queryForObject("SELECT owner_user_id FROM instance_owner WHERE id = 1", UUID.class);
        return owner == null ? null : owner.toString();
    }
    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT r.name FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'user' AND b.subject_id = CAST(? AS UUID)"
                + " AND b.scope_type = 'instance'", String.class, userId);
    }
    private List<String> instanceTierRoles(String userId) {
        return jdbc.queryForList("SELECT r.name FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                + " WHERE b.subject_type = 'user' AND b.subject_id = CAST(? AS UUID)"
                + " AND b.scope_type = 'instance'"
                + " AND r.name IN ('SUPER_ADMIN', 'ADMIN', 'USER') ORDER BY r.name",
                String.class, userId);
    }
    private int tokenVersion(String userId) {
        return jdbc.queryForObject("SELECT token_version FROM users WHERE id = CAST(? AS UUID)",
                Integer.class, userId);
    }
    private int activeSuperAdminBindings() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM grant_preset_bindings b"
                + " JOIN grant_presets r ON r.id = b.role_id"
                + " JOIN users u ON u.id = b.subject_id"
                + " WHERE r.name = 'SUPER_ADMIN' AND b.scope_type = 'instance'"
                + " AND u.status = 'ACTIVE' AND u.deleted_at IS NULL", Integer.class);
    }
    private String transferState() {
        String pointer = String.valueOf(currentOwnerId());
        String bindings = String.join(";", jdbc.queryForList(
                "SELECT subject_id || ':' || r.name FROM grant_preset_bindings b"
                        + " JOIN grant_presets r ON r.id = b.role_id"
                        + " WHERE b.scope_type = 'instance' AND r.name IN ('SUPER_ADMIN', 'ADMIN', 'USER')"
                        + " ORDER BY subject_id, r.name", String.class));
        String epochs = String.join(";", jdbc.queryForList(
                "SELECT id || ':' || token_version FROM users ORDER BY id", String.class));
        return pointer + "|" + bindings + "|" + epochs;
    }
    private int adminCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'", Integer.class);
    }
    private int auditCount(String action) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action = ?", Integer.class, action);
    }
    private String permissionsOf(String subjectType, UUID subjectId) {
        String source = "agent".equals(subjectType) ? "agent_default" : "assigned";
        List<String> rows = jdbc.queryForList("SELECT permissions::text FROM grants WHERE subject_type = ?"
                + " AND subject_id = ? AND source = ? ORDER BY permissions::text",
                String.class, subjectType, subjectId, source);
        return String.join("", rows);
    }
    private int atomRowCount(String subjectType, UUID subjectId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM grants WHERE subject_type = ?"
                + " AND subject_id = ? AND source = 'assigned' AND scope_type = 'instance'",
                Integer.class, subjectType, subjectId);
    }
    private static long materializableSeedAtoms(String roleName) {
        return SystemGrantPresetCatalog.presetSeeds().stream()
                .filter(seed -> roleName.equals(seed.name()))
                .findFirst()
                .orElseThrow()
                .atoms().stream()
                .filter(atom -> PermissionAtomCatalog.isActionAtom(atom.actionClass()))
                .count();
    }
    private HttpHeaders authHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return headers;
    }
    private ResponseEntity<String> get(String token, String path) {
        return api.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(authHeaders(token)), String.class);
    }
    private ResponseEntity<String> patchRole(String token, String targetUserId, String role) {
        return api.exchange(url("/api/v1/users/" + targetUserId + "/role"), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("role", role), authHeaders(token)), String.class);
    }
    private ResponseEntity<String> putOwner(String token, String targetUserId, String password) {
        return api.exchange(url("/api/v1/instance/owner"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("targetUserId", targetUserId, "password", password),
                        authHeaders(token)), String.class);
    }
    private ResponseEntity<String> putOwner(String token, String targetUserId, String password,
                                            String reason) {
        return api.exchange(url("/api/v1/instance/owner"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("targetUserId", targetUserId, "password", password,
                        "reason", reason), authHeaders(token)), String.class);
    }
    private String instanceConnectionSnapshot() throws Exception {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id::text AS id, owner_type, owner_id, provider_id, connection_key,"
                        + " api_type_id, api_type_version, label, base_url, credential_id::text,"
                        + " enabled, status, model_discovery, manual_models::text, revision,"
                        + " max_inflight, max_queue, window_token_budget, window_seconds,"
                        + " last_verified_at::text, last_error_code, created_at::text, updated_at::text"
                        + " FROM provider_connections WHERE owner_type = 'INSTANCE' ORDER BY id");
        return objectMapper.writeValueAsString(rows);
    }
}
