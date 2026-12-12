package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentExecBaselineTest extends AbstractReusableIntegrationTest {
    private static final List<String> BASE_ATOMS = List.of("read", "write", "delete");
    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private AgentPrincipalRepository principalRepository;
    @Autowired
    private WorkspaceAgentRepository bindingRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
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
        for (UUID principalId : principals) {
            bindingRepository.deleteAll(bindingRepository.findByIdPrincipalId(principalId));
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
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
    void baselineSnapshotCarriesExecWhenThePrincipalHoldsItAtInstanceScope() throws Exception {
        Fixture fixture = fixture("exec-baseline-reach", true);
        WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                fixture.owner().getId().toString(), fixture.workspace().getId(),
                fixture.principal().getId(), null);
        assertEquals(WorkspaceAgent.CAP_SOURCE_BASELINE, binding.getCapSource());
        Set<String> atoms = snapshotAtoms(binding);
        assertTrue(atoms.contains("action:exec"),
                "WS_RUNNER reach must be copied into the baseline snapshot: " + atoms);
        assertTrue(effectiveAtoms(fixture).contains("action:exec"),
                "the effective cap must keep exec when both levels hold it");
    }
    @Test
    void baselineSnapshotOmitsExecWhenOnlyTheBindingActorHoldsIt() throws Exception {
        Fixture fixture = fixture("exec-baseline-owner-only", false);
        assertTrue(ownerWorkspaceAtoms(fixture).contains("action:exec"),
                "fixture precondition: the workspace owner holds exec (task-938 R2 reading)");
        WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                fixture.owner().getId().toString(), fixture.workspace().getId(),
                fixture.principal().getId(), null);
        Set<String> atoms = snapshotAtoms(binding);
        assertFalse(atoms.contains("action:exec"),
                "the baseline must not copy the actor's exec into an agent that lacks the reach: " + atoms);
        assertFalse(effectiveAtoms(fixture).contains("action:exec"),
                "execute_command must still be denied: the snapshot alone cannot grant exec");
    }
    @Test
    void explicitExecCapIsRefusedWithoutInstanceReach() throws Exception {
        Fixture fixture = fixture("exec-explicit-denied", false);
        CpApiException failure = assertThrows(CpApiException.class,
                () -> agentPrincipalService.setWorkspaceCap(
                        fixture.owner().getId().toString(), fixture.workspace().getId(),
                        fixture.principal().getId(),
                        objectMapper.readTree("[{\"actionClass\":\"exec\",\"resource\":\"*\"}]")));
        assertEquals(HttpStatus.FORBIDDEN, failure.getStatus());
        assertEquals("AGENT_PERMISSION_SCOPE_EXCEEDED", failure.getCode());
        assertTrue(failure.getMessage().contains("action:exec"),
                "the refusal must name the missing atom: " + failure.getMessage());
    }
    @Test
    void explicitExecCapIsAcceptedWithInstanceReach() throws Exception {
        Fixture fixture = fixture("exec-explicit-accepted", true);
        WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                fixture.owner().getId().toString(), fixture.workspace().getId(),
                fixture.principal().getId(),
                objectMapper.readTree("[{\"actionClass\":\"exec\",\"resource\":\"*\"}]"));
        assertEquals(WorkspaceAgent.CAP_SOURCE_EXPLICIT, binding.getCapSource());
        assertTrue(snapshotAtoms(binding).contains("action:exec"));
        assertTrue(effectiveAtoms(fixture).contains("action:exec"));
    }
    private record Fixture(User owner, Workspace workspace, AgentPrincipal principal) {}
    private Fixture fixture(String label, boolean instanceExecReach) {
        User owner = userRepository.saveAndFlush(new User(
                "task987-" + label + "-" + UUID.randomUUID() + "@test.com", "hash", label));
        users.add(owner.getId());
        Workspace workspace = workspaceFixture.createOwnedWorkspace("task987 " + label,
                owner.getId().toString());
        workspaces.add(workspace.getId());
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner.getId());
        principal.setName("ExecAgent-" + label);
        principal.setCreatedByUserId(owner.getId().toString());
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        AgentPrincipal saved = principalRepository.saveAndFlush(principal);
        principals.add(saved.getId());
        List<String> actions = new ArrayList<>(BASE_ATOMS);
        if (instanceExecReach) {
            actions.add("exec");
            actions.add("USE_WORKSPACE_RUNTIME");
        }
        for (String actionClass : actions) {
            AuthorizationGrant grant = new AuthorizationGrant();
            grant.setGranterType("user");
            grant.setGranterId(owner.getId());
            grant.setSubjectType("agent_principal");
            grant.setSubjectId(saved.getId());
            grant.setSource("assigned");
            grant.setReadState("read");
            try {
                grant.setPermissions(objectMapper.readTree(
                        "[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"*\"}]"));
            } catch (Exception e) {
                throw new IllegalStateException("fixture grant JSON", e);
            }
            grantRepository.saveAndFlush(grant);
        }
        return new Fixture(owner, workspace, saved);
    }
    private Set<String> snapshotAtoms(WorkspaceAgent binding) throws Exception {
        return atomNames(binding.getPermissionsSnapshot());
    }
    private Set<String> effectiveAtoms(Fixture fixture) throws Exception {
        return atomNames(agentPrincipalService.resolveCapFor(
                fixture.principal().getId(), fixture.workspace().getId()));
    }
    private Set<String> ownerWorkspaceAtoms(Fixture fixture) {
        return new LinkedHashSet<>(jdbcTemplate.queryForList(
                "SELECT jsonb_array_elements(g.permissions)->>'actionClass' FROM grants g "
                        + "WHERE g.subject_type = 'user' AND g.subject_id = ?::uuid "
                        + "AND (g.scope_type = 'instance' OR (g.scope_type = 'workspace' AND g.scope_id = ?::uuid))",
                String.class, fixture.owner().getId().toString(), fixture.workspace().getId().toString()));
    }
    private Set<String> atomNames(JsonNode permissions) {
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode row : permissions) {
            String actionClass = row.path("actionClass").asText("");
            if (!actionClass.isBlank()) {
                names.add(actionClass.startsWith("action:") ? actionClass : "action:" + actionClass);
            }
        }
        return names;
    }
}
