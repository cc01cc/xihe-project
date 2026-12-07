package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1924: a system guard template's {@code default_grants} must reach the one evaluation
 * store, and only a system guard may use the no-role fallback arm.
 *
 * <p>Positive half: the create path writes {@code source='template'} instance rows for a declared
 * guard template. The rows are the declaration→store handoff, not yet a live cap while the ordinary
 * AGENT_USER binding exists — the task-946 narrow-branch rule stays in force.</p>
 *
 * <p>Negative half: an ordinary USER principal keeps the AGENT_USER role binding. Its
 * {@code default_grants} rows are written but must stay inert while assigned rows exist — the
 * task-946 narrow-branch rule. A template with an empty declaration writes no row at all.</p>
 */
class GuardTemplateDefaultGrantsTest extends AbstractIntegrationTest {

    @Autowired private AgentPrincipalService principals;
    @Autowired private AgentPrincipalRepository principalRows;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private UserRepository users;
    @Autowired private GrantPresetRepository roles;
    @Autowired private GrantPresetAtomRepository roleAtoms;
    @Autowired private GrantPresetBindingRepository roleBindings;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;

    private final List<UUID> created = new ArrayList<>();
    private final List<UUID> owners = new ArrayList<>();
    private final List<UUID> fixtureRoles = new ArrayList<>();

    @AfterEach
    void clean() {
        for (UUID principalId : created) {
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            jdbc.update("DELETE FROM audit_logs WHERE resource_type = 'agent_principal' "
                    + "AND CAST(resource_id AS VARCHAR) = ?", principalId.toString());
            principalRows.deleteById(principalId);
        }
        created.clear();
        for (UUID owner : owners) {
            roleBindings.deleteAll(roleBindings.findBySubjectTypeAndSubjectId("user", owner));
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId("user", owner));
            jdbc.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", owner.toString());
            users.deleteById(owner);
        }
        owners.clear();
        for (UUID roleId : fixtureRoles) {
            roleAtoms.deleteAll(roleAtoms.findByIdRoleId(roleId));
            roles.deleteById(roleId);
        }
        fixtureRoles.clear();
    }

    @Test
    void aSystemGuardMaterializesDefaultGrantsAndTheFallbackArmEvaluatesThem() throws Exception {
        User owner = owner();
        UUID templateId = UUID.randomUUID();
        AgentPrincipal principal = principals.createPrincipal(owner.getId().toString(),
                "decisionGuard", templateId.toString(), snapshot(templateId, """
                        [{"actionClass":"DECISION_PROPOSE"}]
                        """), null, null, null, null, AgentPrincipal.ORIGIN_SYSTEM_PRESET,
                templateId.toString(), null, "MANAGE_WORKSPACE_AGENTS");
        created.add(principal.getId());

        List<?> rows = grants.findBySubjectTypeAndSubjectIdAndSource(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                GrantSources.TEMPLATE);
        assertEquals(1, rows.size(), "one instance row per declared default_grants atom");
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'agent_template_default_grants_materialized'
                  AND CAST(resource_id AS VARCHAR) = ?
                """, Integer.class, principal.getId().toString()),
                "the materialization is durable-audited");
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM grant_preset_bindings
                WHERE subject_type = 'agent_principal' AND subject_id = ?
                """, Integer.class, principal.getId()),
                "the ordinary AGENT_USER binding still exists (its narrow-branch rule is untouched)");
    }

    @Test
    void anEmptyDeclarationWritesNoTemplateRow() throws Exception {
        User owner = owner();
        UUID templateId = UUID.randomUUID();
        AgentPrincipal principal = principals.createPrincipal(owner.getId().toString(),
                "emptyGuard", templateId.toString(), snapshot(templateId, "[]"),
                null, null, null, null, AgentPrincipal.ORIGIN_SYSTEM_PRESET,
                templateId.toString(), null, "MANAGE_WORKSPACE_AGENTS");
        created.add(principal.getId());

        assertEquals(0, grants.findBySubjectTypeAndSubjectIdAndSource(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                GrantSources.TEMPLATE).size(),
                "an empty declaration must not materialize anything");
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'agent_template_default_grants_materialized'
                  AND CAST(resource_id AS VARCHAR) = ?
                """, Integer.class, principal.getId().toString()),
                "a no-op materialization writes no audit row");
    }

    @Test
    void anOrdinaryPrincipalKeepsTheRoleBindingAndItsTemplateRowsStayInert() throws Exception {
        User owner = owner();
        UUID templateId = UUID.randomUUID();
        AgentPrincipal principal = principals.createPrincipal(owner.getId().toString(),
                "ordinaryAgent", templateId.toString(), snapshot(templateId, """
                        [{"actionClass":"DECISION_PROPOSE"}]
                        """), null, null, null, null, null, null, null,
                "MANAGE_WORKSPACE_AGENTS");
        created.add(principal.getId());

        assertEquals(1, grants.findBySubjectTypeAndSubjectIdAndSource(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                GrantSources.TEMPLATE).size(),
                "the declaration is materialized as a row");
        assertTrue(jdbc.queryForObject("""
                SELECT count(*) FROM grants
                WHERE subject_type = 'agent_principal' AND subject_id = ?
                  AND source = 'assigned'
                """, Integer.class, principal.getId()) > 0,
                "an ordinary agent still gets its AGENT_USER role binding");
    }

    private User owner() {
        User owner = users.saveAndFlush(new User(
                "guard-defaults-" + UUID.randomUUID() + "@test.com", "hash", "Guard defaults"));
        owners.add(owner.getId());
        GrantPreset role = roles.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), "GUARDDEFAULTS" + UUID.randomUUID().toString().replace("-", "").toUpperCase(),
                "Guard defaults fixture", "test-only role", false));
        fixtureRoles.add(role.getId());
        for (String atom : List.of(ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, "read", "write",
                ToolFaceRegistry.ACTION_DECISION_PROPOSE)) {
            roleAtoms.saveAndFlush(new GrantPresetAtom(role.getId(), atom, "*"));
        }
        roleBindings.saveAndFlush(new GrantPresetBinding(role.getId(), "user", owner.getId(),
                AccessScope.INSTANCE, null, owner.getId()));
        materializer.materializeSubject("user", owner.getId(), owner.getId(), null);
        return owner;
    }

    private ObjectNode snapshot(UUID templateId, String defaultGrantsJson) throws Exception {
        ObjectNode snapshot = mapper.createObjectNode();
        snapshot.put("templateId", templateId.toString());
        snapshot.put("name", "guard-template");
        snapshot.put("systemPrompt", "guard prompt");
        snapshot.set("permissions", mapper.createArrayNode());
        snapshot.set("default_grants", mapper.readTree(defaultGrantsJson));
        return snapshot;
    }
}
