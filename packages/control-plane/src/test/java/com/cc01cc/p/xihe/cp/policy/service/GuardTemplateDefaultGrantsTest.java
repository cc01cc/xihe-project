package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1924 materializes a guard template's {@code default_grants} into the one evaluation store.
 * task-2075 consumes those {@code source='template'} rows only for a {@code SYSTEM_PRESET} guard
 * whose own hooks document explicitly enables a guard advisor. The task-946 narrow branch remains
 * unchanged for ordinary Agents, and an explicitly disabled guard is excluded from both the narrow
 * branch and the no-role fallback.
 *
 * <p>A template with an empty declaration writes no row at all. The positive case also pins the
 * durable materialization audit to the template id and exact atoms, while evaluation provenance
 * names the consumed row as {@code template}.</p>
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

    @Test
    void anEnabledSystemGuardConsumesTemplateDefaultGrantsAlongsideRoleRows() throws Exception {
        User owner = owner();
        AgentPrincipal principal = guard(owner, "enabledGuard",
                "{\"advisors\":[{\"kind\":\"decision-guard\","
                        + "\"on\":[\"user.question.asked\"],\"enabled\":true}]}");

        AgentPrincipalService.AtomEvaluation evaluation = evaluate(principal);
        AuthorizationGrant templateRow = templateRow(principal);

        assertTrue(hasAtom(evaluation, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                "an enabled SYSTEM_PRESET guard must consume its template default_grants");
        assertTrue(evaluation.grantIds().contains(templateRow.getId()),
                "the consumed template row must be in the evaluation provenance");
        assertEquals(GrantSources.TEMPLATE,
                evaluation.grantSources().get(templateRow.getId().toString()),
                "the provenance label must name the template source");
        assertEquals(principal.getTemplateId(), templateRow.getTemplateName(),
                "the grant row carries the template id that produced it");

        JsonNode audit = materializationAudit(principal);
        assertEquals(principal.getTemplateId(), audit.path("templateId").asText());
        assertEquals(GrantSources.TEMPLATE, audit.path("source").asText());
        assertTrue(audit.path("atoms").toString()
                        .contains(ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                "the durable audit records the materialized atoms: " + audit);
    }

    @Test
    void aDisabledSystemGuardDoesNotConsumeTemplateDefaultGrants() throws Exception {
        User owner = owner();
        AgentPrincipal principal = guard(owner, "disabledGuard",
                "{\"advisors\":[{\"kind\":\"decision-guard\","
                        + "\"on\":[\"user.question.asked\"],\"enabled\":false}]}");
        AuthorizationGrant templateRow = templateRow(principal);

        AgentPrincipalService.AtomEvaluation evaluation = evaluate(principal);

        assertFalse(hasAtom(evaluation, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                "enabled=false must not authorize the template declaration");
        assertFalse(evaluation.grantIds().contains(templateRow.getId()),
                "a disabled guard's template row must stay out of provenance");
    }

    @Test
    void aDisabledSystemGuardWithoutRoleRowsStillDoesNotConsumeTemplateGrants() throws Exception {
        User owner = owner();
        AgentPrincipal principal = guard(owner, "disabledNoRolesGuard",
                "{\"advisors\":[{\"kind\":\"decision-guard\","
                        + "\"on\":[\"user.question.asked\"],\"enabled\":false}]}");
        AuthorizationGrant templateRow = templateRow(principal);
        removeNarrowRows(principal);

        AgentPrincipalService.AtomEvaluation evaluation = evaluate(principal);

        assertFalse(hasAtom(evaluation, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                "the no-role fallback must not bypass enabled=false");
        assertFalse(evaluation.grantIds().contains(templateRow.getId()),
                "the remaining template row is still outside a disabled guard's evaluation");
    }

    @Test
    void anOrdinaryAgentDoesNotConsumeTemplateDefaultGrantsThroughEnabledHooks() throws Exception {
        User owner = owner();
        UUID templateId = UUID.randomUUID();
        AgentPrincipal principal = principals.createPrincipal(owner.getId().toString(),
                "ordinaryEnabledHooks", templateId.toString(),
                snapshot(templateId, defaultGrants()), null, null, null,
                mapper.readTree("{\"advisors\":[{\"kind\":\"decision-guard\","
                        + "\"on\":[\"user.question.asked\"],\"enabled\":true}]}"),
                null, null, null, "MANAGE_WORKSPACE_AGENTS");
        created.add(principal.getId());
        AuthorizationGrant templateRow = templateRow(principal);

        AgentPrincipalService.AtomEvaluation evaluation = evaluate(principal);

        assertFalse(hasAtom(evaluation, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK),
                "enabled hooks alone must not turn an ordinary Agent's template row into a grant");
        assertFalse(evaluation.grantIds().contains(templateRow.getId()),
                "the ordinary Agent keeps the narrow role-row evaluation");
    }

    private AgentPrincipal guard(User owner, String name, String hooksJson) throws Exception {
        UUID templateId = UUID.randomUUID();
        AgentPrincipal principal = principals.createPrincipal(owner.getId().toString(), name,
                templateId.toString(), snapshot(templateId, defaultGrants()), null, null, null,
                mapper.readTree(hooksJson), AgentPrincipal.ORIGIN_SYSTEM_PRESET,
                templateId.toString(), null, "MANAGE_WORKSPACE_AGENTS");
        created.add(principal.getId());
        return principal;
    }

    private AgentPrincipalService.AtomEvaluation evaluate(AgentPrincipal principal) {
        AgentPrincipalService target = AopTestUtils.getTargetObject(principals);
        return target.cap.principalEffectiveAtomsWithProvenance(
                principal.getId(), UUID.randomUUID());
    }

    private AuthorizationGrant templateRow(AgentPrincipal principal) {
        List<AuthorizationGrant> rows = grants.findBySubjectTypeAndSubjectIdAndSource(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                GrantSources.TEMPLATE);
        assertEquals(1, rows.size(), "fixture: one template row");
        return rows.get(0);
    }

    private void removeNarrowRows(AgentPrincipal principal) {
        List<AuthorizationGrant> narrowRows = grants.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId())
                .stream()
                .filter(row -> java.util.Set.of(GrantSources.ASSIGNED,
                        GrantSources.CREDENTIAL_BINDING).contains(row.getSource()))
                .toList();
        grants.deleteAll(narrowRows);
        grants.flush();
        assertTrue(narrowRows.size() > 0, "fixture: role rows existed before removal");
    }

    private JsonNode materializationAudit(AgentPrincipal principal) throws Exception {
        String details = jdbc.queryForObject("""
                SELECT details FROM audit_logs
                WHERE action = 'agent_template_default_grants_materialized'
                  AND resource_type = 'agent_principal'
                  AND CAST(resource_id AS VARCHAR) = ?
                """, String.class, principal.getId().toString());
        return mapper.readTree(details);
    }

    private static boolean hasAtom(AgentPrincipalService.AtomEvaluation evaluation, String actionClass) {
        return evaluation.atoms().stream()
                .anyMatch(atom -> actionClass.equals(atom.actionClass())
                        || ("action:" + actionClass).equals(atom.actionClass()));
    }

    private static String defaultGrants() {
        return "[{\"actionClass\":\"" + ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK + "\"}]";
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
