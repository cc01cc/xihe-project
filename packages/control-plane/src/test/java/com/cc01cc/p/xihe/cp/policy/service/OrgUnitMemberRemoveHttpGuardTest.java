package com.cc01cc.p.xihe.cp.policy.service;


import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1853: the org-unit remove HTTP door must not bypass the lifecycle guards.
 *
 * <p>This exercises the real route and security seam rather than calling the service directly:
 * {@code DELETE /api/v1/org-units/{unitId}/members/{memberId}} must answer the same instance-owner
 * and last-admin conflicts as {@code DELETE /api/v1/users/{id}}.</p>
 */
class OrgUnitMemberRemoveHttpGuardTest extends AbstractIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository presets;
    @Autowired private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository bindings;
    @Autowired private com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer materializer;

    private UUID owner;
    private UUID admin;
    private UUID unit;
    private String ownerToken;
    private String adminToken;

    @BeforeEach
    void fixture() {
        jdbc.update("DELETE FROM org_unit_members");
        jdbc.update("DELETE FROM org_units");
        jdbc.update("UPDATE instance_owner SET owner_user_id = NULL,"
                + " assigned_at = NULL, assigned_by = NULL");
        owner = insertUser("org-remove-owner");
        admin = insertUser("org-remove-admin");
        jdbc.update("DELETE FROM grant_preset_bindings"
                + " WHERE scope_type = 'instance' AND subject_type = 'user'"
                + " AND subject_id NOT IN (?, ?)", owner, admin);
        unit = insertUnit();
        jdbc.update("INSERT INTO org_unit_members (org_unit_id, member_kind, member_id)"
                + " VALUES (?, 'human', ?)", unit, admin);
        jdbc.update("INSERT INTO org_unit_members (org_unit_id, member_kind, member_id)"
                + " VALUES (?, 'human', ?)", unit, owner);
        grant(admin, OrgUnitMemberService.MANAGE_MEMBERS_ATOM);
        ownerToken = token(owner);
        adminToken = token(admin);
    }

    @Test
    void orgRemovalCannotDeactivateTheInstanceOwner() {
        jdbc.update("UPDATE instance_owner SET owner_user_id = ?,"
                + " assigned_at = now(), assigned_by = ? WHERE id = 1",
                owner, admin);

        ResponseEntity<String> refused = remove(unit, owner, "human", adminToken);

        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(),
                String.valueOf(refused.getBody()));
        assertTrue(refused.getBody().contains("INSTANCE_OWNER_PROTECTED"),
                "the HTTP door must surface the lifecycle guard code");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL",
                Integer.class, owner), "a refused org removal must not disable the owner");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM org_unit_members WHERE member_id = ?",
                Integer.class, owner), "a refused org removal must not delete the membership");
    }

    @Test
    void orgRemovalCannotRemoveTheLastUsableInstanceAdmin() {
        grant(owner, OrgUnitMemberService.MANAGE_MEMBERS_ATOM);
        grantInstanceRole(admin, SystemGrantPresetCatalog.ADMIN);
        ResponseEntity<String> refused = remove(unit, admin, "human", ownerToken);

        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(),
                String.valueOf(refused.getBody()));
        assertTrue(refused.getBody().contains("LAST_ADMIN"),
                "the org HTTP door must surface the last-admin conflict");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL",
                Integer.class, owner));
    }

    private ResponseEntity<String> remove(UUID unitId, UUID memberId, String kind, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(
                url("/api/v1/org-units/" + unitId + "/members/" + memberId
                        + "?memberKind=" + kind),
                HttpMethod.DELETE,
                new HttpEntity<>(headers),
                String.class);
    }

    private UUID insertUser(String prefix) {
        String id = UUID.randomUUID().toString().replace("-", "");
        User user = new User();
        user.setEmail(prefix + "-" + id + "@org-remove.test");
        user.setUsername(prefix + "-" + id.substring(0, 12));
        user.setPasswordHash("x");
        user.setName(prefix);
        return users.save(user).getId();
    }

    private void grantInstanceRole(UUID userId, String roleName) {
        UUID roleId = presets.findByName(roleName).orElseThrow().getId();
        bindings.saveAndFlush(new com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding(
                roleId, "user", userId,
                com.cc01cc.p.xihe.cp.policy.AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }

    private UUID insertUnit() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO org_units (id, parent_id, name, path, depth, kind)"
                + " VALUES (?, NULL, ?, ?::ltree, 0, 'root')",
                id, "remove-guard-" + id, label(id));
        return id;
    }

    private String token(UUID userId) {
        User user = users.findById(userId).orElseThrow();
        return com.cc01cc.p.xihe.cp.integration.TestDataFactory.createGlobalToken(
                userId.toString(), user.getEmail(), "USER", 0);
    }

    private void grant(UUID subjectId, String atom) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(subjectId);
        grant.setSubjectType("user");
        grant.setSubjectId(subjectId);
        grant.setSource("assigned");
        grant.setReadState("read");
        ArrayNode permissions = objectMapper.createArrayNode();
        permissions.addObject().put("actionClass", atom).put("resource", "*");
        grant.setPermissions(permissions);
        grants.saveAndFlush(grant);
    }

    private static String label(UUID id) {
        return id.toString().replace("-", "");
    }
}
