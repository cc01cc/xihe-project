package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGrantExpander;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGrantSource;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGovernancePolicy;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The <b>behavioural</b> half of the two org-unit gates in {@code AgentPrincipalService}, which an
 * offline test cannot prove.
 *
 * <p>Why this class exists at all: "the same function was proven" does <i>not</i> prove "these two
 * call sites were proven" — the parameter origin, the short-circuit order and the cap/role path
 * differ between them. `RequesterAuthority`'s
 * four read points are covered by a DB-free unit test; these two need the real chain.</p>
 *
 * <p><b>The shapes this class deliberately creates</b> (both branches the two gates live on):</p>
 * <ul>
 *   <li><b>gate 773</b> is reached with <b>no</b> {@code workspace_agents} row — that is the
 *       {@code workspaceAgent() == null} arm, the only one that merges org-unit rows into the
 *       <i>binding</i> side; reachability is supplied by a workspace-scoped role binding instead</li>
 *   <li><b>gate 971</b> is reached with <b>no</b> {@code grants} rows for the principal
 *       ({@code roleRows.isEmpty()}) — that is the fallback arm. The fixture inserts the role
 *       binding <i>without</i> running {@code PresetGrantMaterializer}, so "held a role" and
 *       "has a role row" are separated on purpose: only the latter decides the branch.</li>
 * </ul>
 *
 * <p>Atom choice: {@link OrgUnitGovernancePolicy#ATOM_MANAGE_ORG_UNITS} — the <b>same</b> atom the
 * {@code RequesterAuthority} org-unit test uses, so the two paths cross-check each other instead of
 * each proving a different atom.</p>
 *
 * <p>Negative control discipline: the assertion that must be true is paired with
 * one that must be false — the second case keeps the whole fixture identical and only removes the
 * org-unit rows, so "widened" cannot be explained by the fixture itself.</p>
 */
class AgentPrincipalOrgUnitGateTest extends AbstractIntegrationTest {

    private static final String GOVERNANCE_ATOM = OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS;

    /** What the stub source answers with. Mutable on purpose: the two cases differ only here. */
    private static volatile OrgUnitGrantExpander.Rows stubRows =
            new OrgUnitGrantExpander.Rows(List.of(), List.of(), List.of());

    @TestConfiguration
    static class OrgUnitStubConfiguration {

        /**
         * Replaces the placeholder source for this class only. `@Primary` rather than a bean-name
         * override: the production bean stays defined (this is a fixture swap, not a deletion), and
         * `OrgUnitGrants` gets the stub by type preference.
         */
        @Bean
        @Primary
        OrgUnitGrantSource stubOrgUnitGrantSource() {
            return member -> stubRows;
        }
    }

    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private AgentPrincipalRepository principalRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private GrantPresetBindingRepository roleBindingRepository;
    @Autowired
    private GrantPresetRepository roleRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<UUID> users = new ArrayList<>();
    private final List<UUID> workspaces = new ArrayList<>();
    private final List<UUID> principals = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        stubRows = new OrgUnitGrantExpander.Rows(List.of(), List.of(), List.of());
        for (UUID principalId : principals) {
            roleBindingRepository.deleteAll(
                    roleBindingRepository.findBySubjectTypeAndSubjectId(
                            GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId(
                            GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_principal' "
                    + "AND CAST(resource_id AS VARCHAR) = ?", principalId.toString());
            principalRepository.deleteById(principalId);
        }
        principals.clear();
        for (UUID workspaceId : workspaces) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE CAST(workspace_id AS VARCHAR) = ?",
                    workspaceId.toString());
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
        }
        workspaces.clear();
        for (UUID userId : users) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    userId.toString());
            userRepository.deleteById(userId);
        }
        users.clear();
    }

    // ---------------------------------------------------------------------------------------------
    // 正例：组织单元治理授权到达 cap（同时走过 773 的 null 臂与 971 的无 role 行臂）
    // ---------------------------------------------------------------------------------------------

    @Test
    void anOrgUnitGovernanceGrantReachesTheResolvedCap() throws Exception {
        Fixture fixture = fixture("orgunit-reaches");
        stubRows = orgUnitRows(fixture);

        assertFalse(hasPresetGrants(fixture.principal()),
                "fixture precondition: this case must take the no-role-row fallback (gate 971)");

        JsonNode cap = agentPrincipalService.resolveCapFor(fixture.principal().getId(),
                fixture.workspace().getId());
        assertEquals(1, cap.size(), "the cap must carry exactly the org-unit grant: " + cap);
        assertEquals(GOVERNANCE_ATOM, cap.path(0).path("actionClass").asText(),
                "gate 773/971 must let the org-unit governance atom into the cap: " + cap);
    }

    // ---------------------------------------------------------------------------------------------
    // 阴性对照：同一夹具只撤掉组织单元行 ⇒ cap 必须不含该原子
    // ---------------------------------------------------------------------------------------------

    @Test
    void withoutOrgUnitRowsTheSameCapDoesNotContainTheAtom() throws Exception {
        Fixture fixture = fixture("orgunit-absent");
        // stubRows stays empty: everything else about the fixture is identical.

        JsonNode cap = agentPrincipalService.resolveCapFor(fixture.principal().getId(),
                fixture.workspace().getId());
        assertEquals(0, cap.size(), "with no org-unit rows the cap must stay empty: " + cap);
        for (JsonNode atom : cap) {
            assertFalse(GOVERNANCE_ATOM.equals(atom.path("actionClass").asText()),
                    "a non-existent org-unit grant may not appear out of nowhere: " + cap);
        }
        assertTrue(cap.isEmpty(), "negative control: nothing may be granted") ;
    }

    // ---------------------------------------------------------------------------------------------
    // An org_unit synthetic row contributes atoms but never a grant-row id
    // ---------------------------------------------------------------------------------------------

    /**
     * Org-unit expansion produces <b>in-memory rows</b> whose {@code id} is filled only by
     * {@code @PrePersist}, so {@code OrgUnitGrantExpander.toGrant} deliberately leaves it null. A null
     * in {@code CapEvaluation}'s id list makes the read face throw on {@code UUID::toString} (a 500).
     *
     * <p><b>为什么断言写成三件事而不是只查「不含 null」</b>：只查 null 在「整个丢权」时也会绿。
     * 所以此处同时钉：①两个 id 列表都为空（不是「有 1 条非 null」）；②{@code effectiveCap} 恰好 1 条
     * 且就是治理原子 —— 少了 ②，一件把所有 org-unit 行丢掉的重构会让 ① 绿得莫名其妙。</p>
     */
    @Test
    void anOrgUnitRowContributesItsAtomsButNoGrantRowId() throws Exception {
        Fixture fixture = fixture("provenance-null");
        stubRows = orgUnitRows(fixture);

        AgentPrincipalService.EffectiveCapResult result = agentPrincipalService.resolveCapWithSourceFor(
                fixture.owner().getId().toString(),
                fixture.principal().getId().toString(),
                fixture.workspace().getId().toString());

        // ① an in-memory row's id must never appear in any provenance list: a null breaks the read face.
        assertEquals(List.of(), result.principalGrantIds(),
                "an org-unit row carries no grant-row id: this list held [null] before task-57");
        assertEquals(List.of(), result.bindingGrantIds(),
                "the binding side expands the same rows and must stay id-free as well");
        // ② 阴性对照：原子必须还在，否则「清空了 id 列表」可能只是「什么都没展开」。
        assertEquals(1, result.effectiveCap().size(),
                "the governance atom must still reach the cap: " + result.effectiveCap());
        assertEquals(GOVERNANCE_ATOM, result.effectiveCap().path(0).path("actionClass").asText(),
                "task-57 is a provenance fix, not a grant change: " + result.effectiveCap());
    }

    // ---------------------------------------------------------------------------------------------
    // fixtures
    // ---------------------------------------------------------------------------------------------

    private record Fixture(User owner, Workspace workspace, AgentPrincipal principal, UUID unitId,
                           UUID roleId) {
    }

    /**
     * One principal reachable in one workspace <b>without</b> a {@code workspace_agents} row and
     * <b>without</b> any {@code grants} row — the two shapes this class creates on purpose.
     */
    private Fixture fixture(String label) {
        User owner = userRepository.saveAndFlush(new User(
                "plan0773-" + label + "-" + UUID.randomUUID() + "@test.com", "hash", label));
        users.add(owner.getId());
        Workspace workspace = workspaceFixture.createOwnedWorkspace("OrgUnit " + label,
                owner.getId().toString());
        workspaces.add(workspace.getId());

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner.getId());
        principal.setName("OrgUnitAgent-" + label);
        principal.setCreatedByUserId(owner.getId().toString());
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        AgentPrincipal saved = principalRepository.saveAndFlush(principal);
        principals.add(saved.getId());

        // Reachability only: a workspace-scoped role binding, with NO materialiser run and NO
        // workspace_agents row. "Holds a role" and "has role rows" are separated here on purpose.
        GrantPreset role = roleRepository.findAll().get(0);
        roleBindingRepository.saveAndFlush(new GrantPresetBinding(role.getId(),
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, saved.getId(), "workspace",
                workspace.getId(), owner.getId()));

        return new Fixture(owner, workspace, saved, UUID.randomUUID(), role.getId());
    }

    /** Rows that say: this agent principal is a member of one unit whose role grants the atom. */
    private OrgUnitGrantExpander.Rows orgUnitRows(Fixture fixture) throws Exception {
        var permissions = objectMapper.createArrayNode();
        permissions.addObject().put("actionClass", GOVERNANCE_ATOM).put("resource", "*");
        return new OrgUnitGrantExpander.Rows(
                List.of(new OrgUnitGrantExpander.UnitRow(fixture.unitId(), "orgunit-" + fixture.unitId())),
                List.of(new OrgUnitGrantExpander.MembershipRow(
                        OrgUnitGrantExpander.MEMBER_AGENT_PRINCIPAL, fixture.principal().getId(),
                        fixture.unitId())),
                List.of(new OrgUnitGrantExpander.RoleBindingRow(fixture.unitId(), fixture.roleId(),
                        "OrgGovernance", List.of(GOVERNANCE_ATOM), permissions)));
    }

    private boolean hasPresetGrants(AgentPrincipal principal) {
        return !grantRepository.findBySubjectTypeAndSubjectId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId()).isEmpty();
    }
}
