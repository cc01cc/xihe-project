package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import tools.jackson.databind.ObjectMapper;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPrincipalVisibilityContractTest extends AbstractIntegrationTest {
    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private GrantDefaultService grantDefaultService;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private com.cc01cc.p.xihe.cp.auth.repository.UserRepository userRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository principalRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository bindingRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository accessRoleRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository roleBindingRepository;
    @Autowired
    private PresetGrantMaterializer roleMaterializer;
    @Autowired
    private AuthzContext authzContext;
    private final List<UUID> seededRoleBindingIds = new ArrayList<>();
    private final List<UUID> users = new ArrayList<>();
    private final List<UUID> workspaces = new ArrayList<>();
    private final List<UUID> principals = new ArrayList<>();
    @AfterEach
    void cleanFixtures() {
        for (UUID principalId : principals) {
            bindingRepository.deleteAll(bindingRepository.findByIdPrincipalId(principalId));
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
    void personalListOnlyReturnsTheCallersOwnPrincipals() {
        User alice = newUser("list-alice");
        User bob = newUser("list-bob");
        grantDefaultService.ensureUserDefault(alice);
        grantDefaultService.ensureUserDefault(bob);
        UUID aliceOwned = createCreatorRow(alice, "AlicePrivate");
        UUID bobOwned = createCreatorRow(bob, "BobPrivate");
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/agent-principals", globalToken(alice), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> principals = (List<Map<String, Object>>) response.getBody().get("principals");
        assertNotNull(principals);
        List<String> ids = principals.stream().map(item -> String.valueOf(item.get("principalId"))).toList();
        assertTrue(ids.contains(aliceOwned.toString()), ids.toString());
        assertFalse(ids.contains(bobOwned.toString()), "another user's owned principal leaked: " + ids);
        assertTrue(principals.stream().noneMatch(item -> "BobPrivate".equals(item.get("name"))));
        assertTrue(principals.stream().noneMatch(item -> item.containsKey("scope")),
                "D-174: the tier field left the wire");
    }
    @Test
    void workspaceAgentsMergeThreeSourcesWithSourceAndSnapshot() {
        User owner = newUser("merge-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Merge ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID workspaceScoped = createWorkspaceAuthorized(owner, workspace, "WorkspaceScoped");
        UUID ownedRow = createCreatorRow(owner, "OwnerPersonal");
        UUID ownerless = createOrdinaryAgent(owner);
        bindViaApi(owner, workspace.getId(), workspaceScoped);
        bindViaApi(owner, workspace.getId(), ownedRow);
        bindViaApi(owner, workspace.getId(), ownerless);
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/workspaces/" + workspace.getId() + "/agents",
                workspaceToken(owner, workspace.getId(), WorkspaceRole.OWNER), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> agents = (List<Map<String, Object>>) response.getBody().get("agents");
        assertNotNull(agents, "the response must be the frozen {agents:[...]} envelope");
        assertEquals(3, agents.size(), agents.toString());
        assertTrue(agents.stream().allMatch(item -> item.containsKey("permissionsSnapshot")),
                agents.toString());
        assertTrue(agents.stream().noneMatch(item -> item.containsKey("permissions")));
        assertTrue(agents.stream().noneMatch(item -> item.containsKey("source")),
                "D-174: the tier source badge left the wire");
        assertTrue(agents.stream().noneMatch(item -> item.containsKey("scope")));
    }
    @Test
    void workspaceAgentListProjectsDefaultModelIntentAndKeepsMissingAsNull() {
        User owner = newUser("model-projection-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "Model projection ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID withModel = createCreatorRow(owner, "ModelBound");
        AgentPrincipal boundPrincipal = principalRepository.findById(withModel).orElseThrow();
        boundPrincipal.setDefaultModelProvider("deepseek");
        boundPrincipal.setDefaultModelName("deepseek-flash");
        principalRepository.saveAndFlush(boundPrincipal);
        UUID withoutModel = createCreatorRow(owner, "ModelMissing");
        bindViaApi(owner, workspace.getId(), withModel);
        bindViaApi(owner, workspace.getId(), withoutModel);
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        Map<String, Object> boundRow = agents.stream()
                .filter(item -> withModel.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("model-bound principal not listed: " + agents));
        assertEquals("deepseek", boundRow.get("defaultModelProvider"), agents.toString());
        assertEquals("deepseek-flash", boundRow.get("defaultModelName"), agents.toString());
        Map<String, Object> missingRow = agents.stream()
                .filter(item -> withoutModel.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("model-missing principal not listed: " + agents));
        assertTrue(missingRow.containsKey("defaultModelProvider"),
                "the key must be present so the wizard can distinguish null from an old server");
        assertTrue(missingRow.containsKey("defaultModelName"));
        assertNull(missingRow.get("defaultModelProvider"));
        assertNull(missingRow.get("defaultModelName"));
    }
    @Test
    void disableAnswersNoContentAndWritesAudit() {
        User owner = newUser("disable-owner");
        grantDefaultService.ensureUserDefault(owner);
        UUID owned = createCreatorRow(owner, "DisableMe");
        ResponseEntity<Map> response = exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + owned + "/disable", globalToken(owner), null);
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(principalRepository.findById(owned).orElseThrow().getDisabledAt());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_principal_disabled' "
                        + "AND CAST(resource_id AS VARCHAR) = ?", Integer.class, owned.toString()));
    }
    @Test
    void aDisabledPrincipalIsReportedInTheListAndAnActiveOneIsNot() {
        User owner = newUser("d27-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("D27 ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID disabled = createCreatorRow(owner, "D27Disabled");
        UUID active = createCreatorRow(owner, "D27Active");
        bindViaApi(owner, workspace.getId(), disabled);
        bindViaApi(owner, workspace.getId(), active);
        assertEquals(HttpStatus.NO_CONTENT, exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + disabled + "/disable", globalToken(owner), null).getStatusCode());
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        assertTrue(disabledOf(agents, disabled), "D27: the disabled flag must reach the list projection");
        assertFalse(disabledOf(agents, active));
        assertTrue(boundOf(agents, disabled), "an entry only exists because it is bound; flags stay honest");
    }
    @Test
    void disableRequiresCreatorOrManagementAuthority() {
        User owner = newUser("disable-authority-owner");
        User stranger = newUser("disable-authority-stranger");
        grantDefaultService.ensureUserDefault(owner);
        grantDefaultService.ensureUserDefault(stranger);
        UUID owned = createCreatorRow(owner, "OwnerOnly");
        ResponseEntity<Map> denied = exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + owned + "/disable", globalToken(stranger), null);
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertNull(principalRepository.findById(owned).orElseThrow().getDisabledAt(),
                "a denied disable must not touch the row");
        User wsAdmin = newUser("disable-authority-wsadmin");
        grantDefaultService.ensureUserDefault(wsAdmin);
        Workspace shared = workspaceFixture.createOwnedWorkspace(
                "disable-authority shared ws", owner.getId().toString());
        workspaceFixture.bindWorkspaceRole(shared.getId(), wsAdmin.getId(), WorkspaceRole.MEMBER);
        UUID ordinary = createOrdinaryAgent(owner);
        assertFalse(ordinary.toString().isEmpty());
        ResponseEntity<Map> wsAdminDenied = exchange(HttpMethod.POST,
                "/api/v1/agent-principals/" + ordinary + "/disable", globalToken(wsAdmin), null,
                shared.getId());
        assertEquals(HttpStatus.FORBIDDEN, wsAdminDenied.getStatusCode(),
                String.valueOf(wsAdminDenied.getBody()));
        assertEquals("AGENT_LIFECYCLE_FORBIDDEN", wsAdminDenied.getBody().get("code"));
        assertNull(principalRepository.findById(ordinary).orElseThrow().getDisabledAt());
    }
    @Test
    void disabledPrincipalBlocksTheNextSubmissionOfAnExistingSession() {
        User owner = newUser("v15-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("V15 ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID owned = createCreatorRow(owner, "V15Agent");
        bindViaApi(owner, workspace.getId(), owned);
        assertNotNull(agentPrincipalService.resolveSessionCap(
                owned.toString(), workspace.getId().toString()));
        exchange(HttpMethod.POST, "/api/v1/agent-principals/" + owned + "/disable",
                globalToken(owner), null);
        var failure = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> agentPrincipalService.resolveSessionCap(
                        owned.toString(), workspace.getId().toString()));
        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("AGENT_PRINCIPAL_DISABLED", failure.getCode());
    }
    @Test
    void anUnboundCreatorRowIsNotInTheWorkspaceListButIsInThePersonalView() {
        User owner = newUser("unbound-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Unbound ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID owned = createCreatorRow(owner, "UnboundPersonal");
        List<Map<String, Object>> unbound = listAgents(owner, workspace);
        assertFalse(listed(unbound, owned),
                "an unbound row has no workspace reach: " + unbound);
        assertTrue(personalIds(personalList(owner)).contains(owned.toString()),
                "the creator still sees the member in the personal view");
        bindViaApi(owner, workspace.getId(), owned);
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        assertTrue(boundOf(agents, owned), "D26: a bound row reports bound=true");
        assertTrue(agents.stream().allMatch(item -> item.containsKey("permissionsSnapshot")), agents.toString());
    }
    @Test
    void anUnboundOrdinaryAgentIsNotListedAndABoundOneIs() {
        User owner = newUser("unbound-instance-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Unbound inst ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID ownerless = createOrdinaryAgent(owner);
        assertFalse(listed(listAgents(owner, workspace), ownerless),
                "an owner-less principal that holds no reach here must not be listed "
                        + "(role/binding is the reach; the tier rule is gone)");
        bindViaWorkspaceRole(owner, workspace.getId(), ownerless);
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        assertTrue(listed(agents, ownerless), "a role binding is reach: " + agents);
        assertFalse(boundOf(agents, ownerless),
                "`bound` means an explicit cap binding exists; a role-only reach stays false");
    }
    @Test
    void anotherUsersPersonalPrincipalIsNotListed() {
        User alice = newUser("o5-alice");
        User bob = newUser("o5-bob");
        grantDefaultService.ensureUserDefault(alice);
        grantDefaultService.ensureUserDefault(bob);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("O5 ws", alice.getId().toString());
        workspaces.add(workspace.getId());
        UUID bobOwned = createCreatorRow(bob, "BobPrivate");
        List<Map<String, Object>> agents = listAgents(alice, workspace);
        assertTrue(agents.stream().noneMatch(item -> bobOwned.toString()
                        .equals(String.valueOf(item.get("principalId")))),
                "O5: another account's owned principal must never leak into the list: " + agents);
    }
    @Test
    void aBoundPersonalPrincipalKeepsThePersonalSourceAndAppearsOnce() {
        User owner = newUser("both-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Both ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID owned = createCreatorRow(owner, "BoundPersonal");
        bindViaApi(owner, workspace.getId(), owned);
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        long rows = agents.stream().filter(item -> owned.toString()
                .equals(String.valueOf(item.get("principalId")))).count();
        assertEquals(1, rows, "deduplicated by principal id: " + agents);
        assertTrue(boundOf(agents, owned), "D26: a bound row reports bound=true");
        assertTrue(agents.stream().noneMatch(item -> item.containsKey("source")),
                "D-174: no tier source badge");
    }
    @Test
    void creatorSeesTheirUserLevelPrincipalInThePersonalList() {
        User alice = newUser("m2-alice");
        User bob = newUser("m2-bob");
        grantDefaultService.ensureUserDefault(alice);
        grantDefaultService.ensureUserDefault(bob);
        ResponseEntity<Map> created = exchange(HttpMethod.POST,
                "/api/v1/agent-principals", globalToken(alice), Map.of("name", "AliceUserLevel"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID principalId = UUID.fromString((String) created.getBody().get("principalId"));
        principals.add(principalId);
        assertEquals("USER",
                principalRepository.findById(principalId).orElseThrow().getOrigin(),
                "the user-level door creates an ordinary organization member");
        List<Map<String, Object>> aliceList = personalList(alice);
        assertTrue(personalIds(aliceList).contains(principalId.toString()),
                "G13=(a): the creator sees their user-level principal: " + aliceList);
        List<Map<String, Object>> bobList = personalList(bob);
        assertFalse(personalIds(bobList).contains(principalId.toString()),
                "another user's created principal must not leak: " + bobList);
    }
    @Test
    void workspaceListKeepsReachOnlySemanticsWhileBoundArmsStayIntact() {
        User owner = newUser("m2-ws-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("M2 ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID boundRow = createWorkspaceAuthorized(owner, workspace, "MBoundRow");
        bindViaApi(owner, workspace.getId(), boundRow);
        UUID userLevel = createUserLevelPrincipal(owner, "MUserLevel");
        List<Map<String, Object>> agents = listAgents(owner, workspace);
        assertTrue(listed(agents, boundRow) && boundOf(agents, boundRow), agents.toString());
        assertFalse(listed(agents, userLevel),
                "an unbound user-level row stays out of the reach-gated workspace list: " + agents);
    }
    @Test
    void theListIsOrderedByName() {
        User owner = newUser("order-owner");
        grantDefaultService.ensureUserDefault(owner);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Order ws", owner.getId().toString());
        workspaces.add(workspace.getId());
        UUID workspaceScoped = createWorkspaceAuthorized(owner, workspace, "ZWorkspace");
        bindViaApi(owner, workspace.getId(), workspaceScoped);
        bindViaApi(owner, workspace.getId(), createCreatorRow(owner, "APersonal"));
        UUID ownerless = createOrdinaryAgent(owner);
        bindViaWorkspaceRole(owner, workspace.getId(), ownerless);
        List<String> names = listAgents(owner, workspace).stream()
                .map(item -> String.valueOf(item.get("name"))).toList();
        assertEquals(names.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList(), names,
                "D-174: stable name order (the source key is gone)");
    }
    @Test
    void theSingleReadAnswersExactlyTheListRowItBelongsTo() {
        User alice = newUser("single-alice");
        grantDefaultService.ensureUserDefault(alice);
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                globalToken(alice), Map.of("name", "SingleReadAgent"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID principalId = UUID.fromString((String) created.getBody().get("principalId"));
        principals.add(principalId);
        ResponseEntity<Map> read = single(alice, principalId);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertNotNull(read.getBody());
        Map<String, Object> listRow = personalList(alice).stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the principal is missing from its own list"));
        assertEquals(listRow, read.getBody(), "task-195: the single read is the list projection");
        java.util.Set<String> expectedKeys = java.util.Set.of("principalId", "name", "templateId",
                "templateName", "createdAt", "origin", "defaultModelProvider", "defaultModelName",
                "allowedModels", "disabledAt", "hooks", "contextPolicy", "systemPrompt",
                "acceptsDelegation", "dataPartition", "contentVisibilityPolicy");
        assertEquals(expectedKeys, new java.util.LinkedHashSet<>(read.getBody().keySet()),
                "the list/single projection field set: " + read.getBody());
        assertTrue(read.getBody().containsKey("systemPrompt"),
                "task-974/R35: the persona key is on the wire: " + read.getBody());
        assertTrue(read.getBody().get("systemPrompt") instanceof String persona && !persona.isBlank(),
                "the built-in default template persona is not empty on the read face: " + read.getBody());
    }
    @Test
    void aRowThisCallerMayNotReadAnswersTheSame404AsAnUnknownId() {
        User alice = newUser("single-404-alice");
        User bob = newUser("single-404-bob");
        grantDefaultService.ensureUserDefault(alice);
        grantDefaultService.ensureUserDefault(bob);
        UUID bobOwned = createUserLevelPrincipal(bob, "BobSingleRead");
        ResponseEntity<Map> foreign = single(alice, bobOwned);
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode(), String.valueOf(foreign.getBody()));
        ResponseEntity<Map> unknown = single(alice, UUID.randomUUID());
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode(), String.valueOf(unknown.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", foreign.getBody().get("code"));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", unknown.getBody().get("code"));
        for (String key : List.of("type", "title", "status", "code", "detail")) {
            assertEquals(unknown.getBody().get(key), foreign.getBody().get(key),
                    "the unreadable row must be indistinguishable from an unknown id, key=" + key);
        }
    }
    @Test
    void aFormerInstanceDoorRowIsAnOrdinaryOrganizationMember() {
        User alice = newUser("single-instance-alice");
        grantDefaultService.ensureUserDefault(alice);
        AgentPrincipal ordinary = TestAgentPrincipals.newUserAgentPrincipal(alice.getId());
        ordinary.setName("PlatformAgentSingle");
        ordinary.setTemplateSnapshot(objectMapper.createObjectNode());
        ordinary.setCreatedByUserId(alice.getId().toString());
        ordinary.setAgentOwnerUserId(alice.getId());
        UUID principalId = principalRepository.saveAndFlush(ordinary).getId();
        principals.add(principalId);
        ResponseEntity<Map> read = single(alice, principalId);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals("USER", read.getBody().get("origin"),
                "a former instance-door row is an ordinary organization member");
    }
    @Test
    void theManagementAtomReadsSomebodyElsesRowJustLikeTheListShowsIt() {
        User admin = newUser("single-n1-admin");
        User bob = newUser("single-n1-bob");
        User carol = newUser("single-n1-carol");
        grantDefaultService.ensureUserDefault(admin);
        grantDefaultService.ensureUserDefault(bob);
        grantDefaultService.ensureUserDefault(carol);
        makeInstanceAdmin(admin);
        UUID bobOwned = createUserLevelPrincipal(bob, "BobN1Visible");
        assertEquals(HttpStatus.NOT_FOUND, single(carol, bobOwned).getStatusCode());
        ResponseEntity<Map> read = single(admin, bobOwned);
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        assertEquals(bobOwned.toString(), String.valueOf(read.getBody().get("principalId")));
        assertTrue(personalIds(personalList(admin)).contains(bobOwned.toString()),
                "N1 widens the list and the single read together");
    }
    @Test
    void aMalformedPrincipalIdIsA400NotA500() {
        User alice = newUser("single-bad-uuid");
        grantDefaultService.ensureUserDefault(alice);
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/agent-principals/not-a-uuid", globalToken(alice), null);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("INVALID_REQUEST", response.getBody().get("code"));
    }
    @Test
    void anAnonymousSingleReadIs401ForBothARealAndAnUnknownId() {
        User alice = newUser("single-anon");
        grantDefaultService.ensureUserDefault(alice);
        UUID real = createCreatorRow(alice, "AnonProbe");
        for (String id : List.of(real.toString(), UUID.randomUUID().toString())) {
            ResponseEntity<Map> response = restClient.exchange(
                    url("/api/v1/agent-principals/" + id), HttpMethod.GET,
                    new HttpEntity<>(null, new HttpHeaders()), Map.class);
            assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode(), String.valueOf(response.getBody()));
            assertEquals("AUTHORIZATION_REQUIRED", response.getBody().get("code"));
        }
    }
    private ResponseEntity<Map> single(User caller, UUID principalId) {
        return exchange(HttpMethod.GET, "/api/v1/agent-principals/" + principalId,
                globalToken(caller), null);
    }
    private List<Map<String, Object>> listAgents(User caller, Workspace workspace) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/workspaces/" + workspace.getId() + "/agents",
                workspaceToken(caller, workspace.getId(), WorkspaceRole.OWNER), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> agents = (List<Map<String, Object>>) response.getBody().get("agents");
        assertNotNull(agents, "the response must be the frozen {agents:[...]} envelope");
        return agents;
    }
    private void makeInstanceAdmin(User user) {
        var adminRole = accessRoleRepository.findByName("ADMIN")
                .orElseThrow(() -> new IllegalStateException("ADMIN role missing (V87)"));
        var binding = roleBindingRepository.save(new com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding(
                adminRole.getId(), "user", user.getId(), AccessScope.INSTANCE, null, user.getId()));
        seededRoleBindingIds.add(binding.getId());
        roleMaterializer.materializeSubject(AuthzContext.SUBJECT_USER, user.getId(), user.getId(), null);
        authzContext.invalidate(user.getId());
    }
    private User newUser(String label) {
        User user = userRepository.saveAndFlush(new User(
                "plan0622-" + label + "-" + UUID.randomUUID() + "@test.com", "hash", label));
        users.add(user.getId());
        return user;
    }
    private boolean listed(List<Map<String, Object>> agents, UUID principalId) {
        return agents.stream().anyMatch(item -> principalId.toString()
                .equals(String.valueOf(item.get("principalId"))));
    }
    private boolean disabledOf(List<Map<String, Object>> agents, UUID principalId) {
        return agents.stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .map(item -> Boolean.TRUE.equals(item.get("disabled")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("principal not listed: " + principalId));
    }
    private boolean boundOf(List<Map<String, Object>> agents, UUID principalId) {
        return agents.stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .map(item -> Boolean.TRUE.equals(item.get("bound")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("principal not listed: " + principalId));
    }
    private UUID createPersonal(User user, String name) {
        return createCreatorRow(user, name);
    }
    private UUID createCreatorRow(User creator, String name) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(creator.getId());
        principal.setName(name);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principal.setCreatedByUserId(creator.getId().toString());
        principal.setAgentOwnerUserId(creator.getId());
        UUID principalId = principalRepository.saveAndFlush(principal).getId();
        principals.add(principalId);
        return principalId;
    }
    private UUID createWorkspaceAuthorized(User actor, Workspace workspace, String name) {
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                workspaceToken(actor, workspace.getId(), WorkspaceRole.OWNER), Map.of("name", name));
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        UUID principalId = UUID.fromString((String) response.getBody().get("principalId"));
        principals.add(principalId);
        return principalId;
    }
    private UUID createOrdinaryAgent(User creator) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(creator.getId());
        principal.setName("OrdinarySharedAgent");
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principal.setCreatedByUserId(creator.getId().toString());
        principal.setAgentOwnerUserId(creator.getId());
        UUID principalId = principalRepository.saveAndFlush(principal).getId();
        principals.add(principalId);
        return principalId;
    }
    private UUID createUserLevelPrincipal(User creator, String name) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(creator.getId());
        principal.setName(name);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principal.setCreatedByUserId(creator.getId().toString());
        principal.setAgentOwnerUserId(creator.getId());
        UUID principalId = principalRepository.saveAndFlush(principal).getId();
        principals.add(principalId);
        return principalId;
    }
    private List<Map<String, Object>> personalList(User caller) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/agent-principals", globalToken(caller), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("principals");
        assertNotNull(rows, "the response must be the frozen {principals:[...]} envelope");
        return rows;
    }
    private List<String> personalIds(List<Map<String, Object>> rows) {
        return rows.stream().map(item -> String.valueOf(item.get("principalId"))).toList();
    }
    private void bindViaApi(User actor, UUID workspaceId, UUID principalId) {
        ResponseEntity<Map> response = exchange(HttpMethod.PUT,
                "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                workspaceToken(actor, workspaceId, WorkspaceRole.OWNER),
                Map.of("permissions", List.of()));
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
    }
    private void bindViaWorkspaceRole(User actor, UUID workspaceId, UUID principalId) {
        var role = accessRoleRepository.findByName(SystemGrantPresetCatalog.WS_VIEWER)
                .orElseThrow(() -> new IllegalStateException("WS_VIEWER role missing (V87)"));
        var binding = roleBindingRepository.save(new com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding(
                role.getId(), "agent_principal", principalId, AccessScope.WORKSPACE, workspaceId,
                actor.getId()));
        seededRoleBindingIds.add(binding.getId());
    }
    private String globalToken(User user) {
        return TestDataFactory.createGlobalToken(user.getId().toString(), user.getEmail(), "USER", 0);
    }
    private String workspaceToken(User user, UUID workspaceId, WorkspaceRole role) {
        return TestDataFactory.createWorkspaceToken(user.getId().toString(), user.getEmail(),
                role.name(), workspaceId.toString(), 0);
    }
    private ResponseEntity<Map> exchange(HttpMethod method, String path, String token, Object body) {
        return exchange(method, path, token, body, null);
    }
    private ResponseEntity<Map> exchange(HttpMethod method, String path, String token, Object body,
                                         UUID workspaceContext) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (workspaceContext != null) {
            headers.set("X-Workspace-Id", workspaceContext.toString());
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
