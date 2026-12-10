package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BL-313 / D-182: the materializer's malformed-row repair path must survive its own flush order.
 *
 * <p>task-933: a malformed `source='assigned'` row with a NULL origin (multiple atoms in one
 * permissions array — produced by legacy fixture SQL or manual damage, never by the product)
 * violates {@code uq_grants_role_atom}'s
 * one-atom-per-row invariant. {@code reconcile} correctly puts such a row into {@code toDelete} and
 * rewrites the desired atoms, but before the flush fix Hibernate executed the INSERT before the
 * DELETE, so a rewritten atom colliding with the malformed row answered 23505 and the subject's
 * materialization stayed broken (measured on the e2e runner DB, requestId {@code 8891fb74-…}).
 * The malformed row here carries {@code network} (desired) + {@code SPAWN_AGENT} (extra) — exactly
 * the runner-DB shape — so the repair rewrites {@code network} onto its own key.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PresetGrantMalformedReconcileTest extends AbstractReusableIntegrationTest {

    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;

    private final java.util.List<UUID> cleanupSubjects = new java.util.ArrayList<>();
    private final java.util.List<UUID> cleanupRoles = new java.util.ArrayList<>();
    private final java.util.List<UUID> cleanupUsers = new java.util.ArrayList<>();

    @AfterEach
    void cleanup() {
        for (UUID subjectId : cleanupSubjects) {
            jdbcTemplate.update("DELETE FROM grants WHERE subject_type='agent_principal'"
                    + " AND subject_id=CAST(? AS UUID)", subjectId.toString());
            bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", subjectId));
        }
        cleanupSubjects.clear();
        for (UUID roleId : cleanupRoles) {
            bindingRepository.deleteAll(bindingRepository.findByRoleId(roleId));
            permissionRepository.deleteAll(permissionRepository.findByIdRoleId(roleId));
            accessRoleRepository.deleteById(roleId);
        }
        cleanupRoles.clear();
        for (UUID userId : cleanupUsers) {
            userRepository.deleteById(userId);
        }
        cleanupUsers.clear();
    }

    @Test
    void malformedMultiAtomRowIsRepairedWithoutViolatingTheUniqueKey() {
        UUID subjectId = UUID.randomUUID();
        cleanupSubjects.add(subjectId);
        User granter = userRepository.saveAndFlush(new User(
                "malformed-" + UUID.randomUUID() + "@test.local", "hash", "malformed granter"));
        cleanupUsers.add(granter.getId());

        // Desired: a proper single-atom role the subject is bound to (the rewrite target).
        GrantPreset role = accessRoleRepository.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), "TMR_" + shortId().substring(0, 6).toUpperCase(),
                "Malformed fixture",
                "test-only", false));
        cleanupRoles.add(role.getId());
        permissionRepository.saveAndFlush(new GrantPresetAtom(role.getId(), "network", "*"));
        bindingRepository.saveAndFlush(new GrantPresetBinding(role.getId(), "agent_principal",
                subjectId, AccessScope.INSTANCE, null, granter.getId()));

        // The damage: one malformed multi-atom row — exactly the runner-DB shape
        // ([network, SPAWN_AGENT@*], source='assigned', NULL origin, instance scope).
        // task-933: an assigned row is what the materializer owns now; a NULL origin pins it to
        // the unattributed group, which survives a group rewrite ONLY while it parses as one
        // atom — this one is malformed (two atoms) and the malformed-branch of reconcile
        // deletes it exactly as before.
        ArrayNode multiAtom = objectMapper.createArrayNode();
        multiAtom.addObject().put("actionClass", "network");
        multiAtom.addObject().put("actionClass", "SPAWN_AGENT").put("resource", "*");
        AuthorizationGrant damaged = new AuthorizationGrant();
        damaged.setId(UUID.randomUUID());
        damaged.setSubjectType("agent_principal");
        damaged.setSubjectId(subjectId);
        damaged.setGranterType("user");
        damaged.setGranterId(granter.getId());
        damaged.setPermissions(multiAtom);
        damaged.setSource(PresetGrantMaterializer.SOURCE_ASSIGNED);
        damaged.setScopeType(AccessScope.INSTANCE);
        grantRepository.saveAndFlush(damaged);

        assertEquals(1, countMultiAtom(subjectId), "fixture: exactly one malformed row");

        // The repair must succeed — pre-fix this answered DataIntegrityViolationException 23505
        // because Hibernate flushed the INSERT (rewritten network) before the DELETE (malformed row).
        PresetGrantMaterializer.Result result = materializer.materializeSubject("agent_principal",
                subjectId, granter.getId(), null);
        assertTrue(result.deleted() >= 1 && result.created() >= 1,
                "the malformed row is deleted and the desired atom rewritten: " + result);

        assertEquals(0, countMultiAtom(subjectId), "the malformed row is gone after the repair");
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                        + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                        + " AND source='assigned' AND permissions @> "
                        + "'[{\"actionClass\":\"action:network\"}]'::jsonb", Integer.class,
                subjectId.toString()),
                "the desired atom is materialized exactly once (no duplicate key)");
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                        + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                        + " AND permissions @> '[{\"actionClass\":\"action:SPAWN_AGENT\"}]'::jsonb",
                Integer.class, subjectId.toString()),
                "the extra atom of the malformed row is dropped, not preserved");
    }

    private int countMultiAtom(UUID subjectId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM grants"
                + " WHERE subject_type='agent_principal' AND subject_id=CAST(? AS UUID)"
                + " AND jsonb_array_length(permissions) > 1", Integer.class, subjectId.toString());
    }

    private String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
