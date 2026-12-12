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

class AgentPrincipalOrgUnitGateTest extends AbstractIntegrationTest {
    private static final String GOVERNANCE_ATOM = OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS;
    private static volatile OrgUnitGrantExpander.Rows stubRows =
            new OrgUnitGrantExpander.Rows(List.of(), List.of(), List.of());
    @TestConfiguration
    static class OrgUnitStubConfiguration {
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
    @Test
    void withoutOrgUnitRowsTheSameCapDoesNotContainTheAtom() throws Exception {
        Fixture fixture = fixture("orgunit-absent");
        JsonNode cap = agentPrincipalService.resolveCapFor(fixture.principal().getId(),
                fixture.workspace().getId());
        assertEquals(0, cap.size(), "with no org-unit rows the cap must stay empty: " + cap);
        for (JsonNode atom : cap) {
            assertFalse(GOVERNANCE_ATOM.equals(atom.path("actionClass").asText()),
                    "a non-existent org-unit grant may not appear out of nowhere: " + cap);
        }
        assertTrue(cap.isEmpty(), "negative control: nothing may be granted") ;
    }
    @Test
    void anOrgUnitRowContributesItsAtomsButNoGrantRowId() throws Exception {
        Fixture fixture = fixture("provenance-null");
        stubRows = orgUnitRows(fixture);
        AgentPrincipalService.EffectiveCapResult result = agentPrincipalService.resolveCapWithSourceFor(
                fixture.owner().getId().toString(),
                fixture.principal().getId().toString(),
                fixture.workspace().getId().toString());
        assertEquals(List.of(), result.principalGrantIds(),
                "an org-unit row carries no grant-row id: this list held [null] before task-57");
        assertEquals(List.of(), result.bindingGrantIds(),
                "the binding side expands the same rows and must stay id-free as well");
        assertEquals(1, result.effectiveCap().size(),
                "the governance atom must still reach the cap: " + result.effectiveCap());
        assertEquals(GOVERNANCE_ATOM, result.effectiveCap().path(0).path("actionClass").asText(),
                "task-57 is a provenance fix, not a grant change: " + result.effectiveCap());
    }
    private record Fixture(User owner, Workspace workspace, AgentPrincipal principal, UUID unitId,
                           UUID roleId) {
    }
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
        GrantPreset role = roleRepository.findAll().get(0);
        roleBindingRepository.saveAndFlush(new GrantPresetBinding(role.getId(),
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, saved.getId(), "workspace",
                workspace.getId(), owner.getId()));
        return new Fixture(owner, workspace, saved, UUID.randomUUID(), role.getId());
    }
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
