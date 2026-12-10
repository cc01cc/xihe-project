package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1855: the HTTP contract for {@code POST /api/v1/agent-principals/{principalId}/owner}.
 *
 * <p>The route is a real Spring MVC path through the JWT tenant interceptor and the service's
 * authority read. Fixtures are written with SQL because the owner trigger and the principal
 * creation chain are database facts, not request-side choices.</p>
 */
class AgentOwnerTransferHttpTest extends AbstractIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private GrantPresetRepository presets;
    @Autowired private GrantPresetBindingRepository bindings;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private AuthzContext authz;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID principalId;
    private UUID workspaceOwnerId;

    @AfterEach
    void clean() {
        if (principalId != null) {
            jdbc.update("DELETE FROM audit_logs WHERE resource_type = 'agent_principal'"
                    + " AND CAST(resource_id AS VARCHAR) = ?", principalId.toString());
            principals.deleteById(principalId);
        }
        for (UUID id : new UUID[] {ownerId, workspaceOwnerId}) {
            if (id == null) {
                continue;
            }
            bindings.deleteAll(bindings.findBySubjectTypeAndSubjectId("user", id));
            users.deleteById(id);
        }
    }

    @Test
    void ordinaryUserAndWorkspaceOwnerCannotTransferAnAgentOwner() {
        fixture();
        ResponseEntity<Map> ordinary = transfer(token(ownerId), principalId, ownerId);
        assertEquals(HttpStatus.FORBIDDEN, ordinary.getStatusCode(), String.valueOf(ordinary.getBody()));
        assertEquals("AGENT_OWNER_TRANSFER_FORBIDDEN", ordinary.getBody().get("code"));

        ResponseEntity<Map> workspaceOwner = transfer(token(workspaceOwnerId), principalId, workspaceOwnerId);
        assertEquals(HttpStatus.FORBIDDEN, workspaceOwner.getStatusCode(),
                String.valueOf(workspaceOwner.getBody()));
        assertEquals("AGENT_OWNER_TRANSFER_FORBIDDEN", workspaceOwner.getBody().get("code"));
        assertEquals(ownerId, principals.findById(principalId).orElseThrow().getAgentOwnerUserId(),
                "a refused transfer must not change the stored owner");
    }

    @Test
    void anAgentPrincipalIdentityIsNotAUserJwtAndCannotReachTheTransferRoute() {
        fixture();
        ResponseEntity<Map> asAgent = transfer(principalId.toString(), principalId, ownerId);
        assertEquals(HttpStatus.UNAUTHORIZED, asAgent.getStatusCode(),
                "agents have no users row and therefore no public user JWT");
        assertEquals(ownerId, principals.findById(principalId).orElseThrow().getAgentOwnerUserId(),
                "an unauthenticated transfer must not change the stored owner");
    }

    @Test
    void superAdminTransfersToAnActiveHumanAndWritesOneDurableAuditRow() {
        fixture();
        UUID newOwner = saveHuman("new-owner");
        bindSuperAdmin(ownerId);

        ResponseEntity<Map> response = transfer(token(ownerId), principalId, newOwner);
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(newOwner, principals.findById(principalId).orElseThrow().getAgentOwnerUserId(),
                "the transfer persists the new ACTIVE human owner");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_ownership_transferred'"
                        + " AND resource_type = 'agent_principal' AND CAST(resource_id AS VARCHAR) = ?",
                Integer.class, principalId.toString()), "exactly one durable audit row");
        String detail = jdbc.queryForObject(
                "SELECT details::text FROM audit_logs WHERE action = 'agent_ownership_transferred'"
                        + " AND CAST(resource_id AS VARCHAR) = ? ORDER BY created_at DESC LIMIT 1",
                String.class, principalId.toString());
        assertNotNull(detail);
        assertTrue(detail.contains(newOwner.toString()), detail);
        jdbc.update("UPDATE agent_principals SET agent_owner_user_id = ? WHERE id = ?",
                ownerId, principalId);
        users.deleteById(newOwner);
    }

    @Test
    void transferRejectsANonActiveHumanAndASelfOwner() {
        fixture();
        bindSuperAdmin(ownerId);
        UUID disabled = saveHuman("disabled-owner");
        jdbc.update("UPDATE users SET status = 'DISABLED', deleted_at = now() WHERE id = ?", disabled);

        ResponseEntity<Map> disabledTarget = transfer(token(ownerId), principalId, disabled);
        assertEquals(HttpStatus.CONFLICT, disabledTarget.getStatusCode(),
                String.valueOf(disabledTarget.getBody()));
        assertEquals("AGENT_OWNER_INVALID", disabledTarget.getBody().get("code"));

        ResponseEntity<Map> self = transfer(token(ownerId), principalId, principalId);
        assertEquals(HttpStatus.CONFLICT, self.getStatusCode(), String.valueOf(self.getBody()));
        assertEquals("AGENT_OWNER_INVALID", self.getBody().get("code"));
        users.deleteById(disabled);
    }

    @Test
    void malformedBodyIsRejectedBeforeLookupAndUnknownKeysAreRefused() {
        fixture();
        bindSuperAdmin(ownerId);
        ResponseEntity<Map> extraKey = transfer(token(ownerId), principalId,
                Map.of("newOwnerUserId", workspaceOwnerId.toString(), "extra", "x"));
        assertEquals(HttpStatus.BAD_REQUEST, extraKey.getStatusCode(), String.valueOf(extraKey.getBody()));
        assertEquals("INVALID_REQUEST", extraKey.getBody().get("code"));

        UUID unknownPrincipal = UUID.randomUUID();
        ResponseEntity<Map> unknown = transfer(token(ownerId), unknownPrincipal,
                Map.of("newOwnerUserId", ownerId.toString()));
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode(), String.valueOf(unknown.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", unknown.getBody().get("code"));
    }

    private void fixture() {
        ownerId = saveHuman("creator");
        workspaceOwnerId = saveHuman("workspace-owner");
        principalId = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id)"
                        + " VALUES (?, ?, ?, ?)",
                principalId, "owner-fixture-" + principalId, ownerId, ownerId);
        bindWorkspaceOwner();
    }

    private UUID saveHuman(String suffix) {
        User user = users.saveAndFlush(new User(
                suffix + "-" + UUID.randomUUID() + "@test.com", "hash", suffix));
        return user.getId();
    }

    private void bindWorkspaceOwner() {
        UUID roleId = presets.findByName("WS_OWNER").orElseThrow().getId();
        bindings.saveAndFlush(new GrantPresetBinding(roleId, "user", workspaceOwnerId,
                AccessScope.INSTANCE, null, workspaceOwnerId));
        materializer.materializeSubject("user", workspaceOwnerId, workspaceOwnerId, null);
        authz.invalidate(workspaceOwnerId);
    }

    private void bindSuperAdmin(UUID userId) {
        UUID roleId = presets.findByName(SystemGrantPresetCatalog.SUPER_ADMIN).orElseThrow().getId();
        bindings.saveAndFlush(new GrantPresetBinding(roleId, "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
        authz.invalidate(userId);
    }

    private String token(UUID userId) {
        User user = users.findById(userId).orElseThrow();
        return TestDataFactory.createGlobalToken(userId.toString(), user.getEmail(), "USER", 0);
    }

    private ResponseEntity<Map> transfer(String bearer, UUID targetPrincipal, UUID newOwner) {
        return transfer(bearer, targetPrincipal, Map.of("newOwnerUserId", newOwner.toString()));
    }

    private ResponseEntity<Map> transfer(String bearer, UUID targetPrincipal, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url("/api/v1/agent-principals/" + targetPrincipal + "/owner"),
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }
}
