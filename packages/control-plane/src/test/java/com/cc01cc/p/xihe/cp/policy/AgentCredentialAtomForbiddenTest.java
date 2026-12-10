package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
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
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1659: the agent credential boundary after the blanket ban is narrowed.
 *
 * <p>{@code credential_use} is now bindable to an agent principal, but only as an exact
 * {@code credential:<uuid>} atom; {@code credential_reveal} and {@code credential_manage} stay
 * forbidden. The cap intersection must keep an exact atom it is allowed to carry, and
 * {@link CredentialUseCap} must fail closed on a wildcard even when the ceiling carries one.</p>
 *
 * <p>Mutation control: the old D-1585 invariant reddened when {@code credential_use} was removed
 * from {@code PermissionAtomCatalog.AGENT_FORBIDDEN_ATOMS}; that is exactly the task-1659 change.
 * This test now pins the replacement contract in both directions.</p>
 */
class AgentCredentialAtomForbiddenTest extends AbstractReusableIntegrationTest {

    private static final List<String> FORBIDDEN_CREDENTIAL_ATOMS = List.of(
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE).stream()
            // task-835: the catalog's forbidden set is canonical (`action:…`); compare canonical.
            .map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
            .toList();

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
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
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
    void credentialUseIsBindableButRevealAndManageStayForbidden() {
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        assertTrue(!forbidden.contains(AtomNames.action(ToolFaceRegistry.ACTION_CREDENTIAL_USE)),
                "task-1659 removes credential_use from the blanket agent ban");
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(
                        List.of(ToolFaceRegistry.ACTION_CREDENTIAL_USE)),
                "a role carrying credential_use is bindable; the exact-resource rule is separate");

        for (String atom : FORBIDDEN_CREDENTIAL_ATOMS) {
            assertTrue(forbidden.contains(atom),
                    "the agent-forbidden set must list " + atom);
            assertFalse(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(atom)),
                    "a role carrying " + atom + " must not be bindable to an agent principal");
            assertEquals(atom, PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(List.of(atom)),
                    "the refusal must name " + atom);
        }
    }

    @Test
    void exactCredentialUseAtomSurvivesTheCapIntersectionAndAuthorizesUse() throws Exception {
        User owner = newUser("exact-use");
        Workspace workspace = workspace("Exact use", owner);
        AgentPrincipal principal = principal(owner, "ExactUseAgent");
        String credentialId = UUID.randomUUID().toString();
        String credentialResource = ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + credentialId;
        grant(principal, owner, ToolFaceRegistry.ACTION_CREDENTIAL_USE, credentialResource);
        String snapshot = "[{\"actionClass\":\"credential_use\",\"resource\":\""
                + credentialResource + "\"},{\"actionClass\":\"read\",\"resource\":\"*\"}]";
        bind(principal, workspace, snapshot);

        JsonNode cap = agentPrincipalService.resolveCapFor(principal.getId(), workspace.getId());
        assertEquals(Set.of("action:credential_use@" + credentialResource, "action:read@*"),
                atomSet(cap),
                "the exact credential_use atom is kept when the principal grant covers it");
        assertTrue(CredentialUseCap.grants(cap, credentialId),
                "an exact agent cap authorizes that one credential");
    }

    @Test
    void wildcardCredentialUseAtomFailsClosedEvenWhenTheCeilingCarriesIt() throws Exception {
        User owner = newUser("wildcard-use");
        Workspace workspace = workspace("Wildcard use", owner);
        AgentPrincipal principal = principal(owner, "WildcardUseAgent");
        grant(principal, owner, ToolFaceRegistry.ACTION_CREDENTIAL_USE,
                ToolFaceRegistry.CREDENTIAL_RESOURCE_WILDCARD);
        String snapshot = "[{\"actionClass\":\"credential_use\",\"resource\":\""
                + ToolFaceRegistry.CREDENTIAL_RESOURCE_WILDCARD
                + "\"},{\"actionClass\":\"read\",\"resource\":\"*\"}]";
        bind(principal, workspace, snapshot);

        JsonNode cap = agentPrincipalService.resolveCapFor(principal.getId(), workspace.getId());
        assertTrue(atomSet(cap).contains(
                        "action:credential_use@" + ToolFaceRegistry.CREDENTIAL_RESOURCE_WILDCARD),
                "the fixture must keep the wildcard in the cap, otherwise this test proves nothing");
        assertFalse(CredentialUseCap.grants(cap, UUID.randomUUID().toString()),
                "a wildcard cap must never authorize an agent use");
    }

    private static Set<String> atomSet(JsonNode cap) {
        Set<String> atoms = new LinkedHashSet<>();
        for (JsonNode atom : cap) {
            String resource = atom.hasNonNull("resource") ? atom.get("resource").asText() : "*";
            atoms.add(atom.path("actionClass").asText() + "@" + resource);
        }
        return atoms;
    }

    private User newUser(String label) {
        User user = userRepository.saveAndFlush(new User(
                "d1585-" + label + "-" + UUID.randomUUID() + "@test.com", "hash", label));
        users.add(user.getId());
        return user;
    }

    private Workspace workspace(String name, User owner) {
        Workspace workspace = workspaceFixture.createOwnedWorkspace(name, owner.getId().toString());
        workspaces.add(workspace.getId());
        return workspace;
    }

    /** Grants read/write/exec/network as the principal's ceiling: the cap is snapshot ∩ grants. */
    private AgentPrincipal principal(User creator, String name) throws Exception {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(creator.getId());
        principal.setName(name);
        principal.setCreatedByUserId(creator.getId().toString());
        var templateSnapshot = objectMapper.createObjectNode();
        templateSnapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(templateSnapshot);
        AgentPrincipal saved = principalRepository.saveAndFlush(principal);
        principals.add(saved.getId());
        for (String actionClass : List.of("read", "write", "exec", "network")) {
            AuthorizationGrant grant = new AuthorizationGrant();
            grant.setGranterType("user");
            grant.setGranterId(creator.getId());
            grant.setSubjectType("agent_principal");
            grant.setSubjectId(saved.getId());
            grant.setSource("assigned");
            grant.setReadState("read");
            grant.setPermissions(objectMapper.readTree(
                    "[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"*\"}]"));
            grantRepository.saveAndFlush(grant);
        }
        return saved;
    }

    private void grant(AgentPrincipal principal, User creator, String actionClass, String resource)
            throws Exception {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(creator.getId());
        grant.setSubjectType("agent_principal");
        grant.setSubjectId(principal.getId());
        grant.setSource("assigned");
        grant.setReadState("read");
        grant.setPermissions(objectMapper.readTree(
                "[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"" + resource + "\"}]"));
        grantRepository.saveAndFlush(grant);
    }

    private WorkspaceAgent bind(AgentPrincipal principal, Workspace workspace, String snapshot)
            throws Exception {
        return bindingRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.readTree(snapshot)));
    }
}
