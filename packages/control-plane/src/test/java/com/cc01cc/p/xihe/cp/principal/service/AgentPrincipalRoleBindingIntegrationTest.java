package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPrincipalRoleBindingIntegrationTest extends AbstractReusableIntegrationTest {
    @Autowired
    private AgentPrincipalService agentPrincipalService;
    @Autowired
    private AgentTemplateService agentTemplateService;
    @Autowired
    private GrantPresetRepository roleRepository;
    @Autowired
    private GrantPresetBindingRepository roleBindingRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private PresetGrantMaterializer roleMaterializer;
    @Autowired
    private AuthzContext authzContext;
    private String userId;
    private String token;
    private UUID workspaceId;
    @BeforeEach
    void setUpOwnerWorkspace() {
        String email = "plan0629-roles-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "RoleBindingTest"), AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        token = registered.getBody().getAccessToken();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(user.getId());
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
    }
    @Test
    void bindTakesEffectImmediately() {
        AgentPrincipal principal = createPlainPrincipal("bindEffective");
        assertEquals(0, roleGrants(principal.getId(), GrantSources.ASSIGNED).size(),
                "a fresh principal has no workspace role grants");
        bindToWorkspace(principal.getId());
        List<String> atoms = roleAtomNames(principal.getId());
        assertTrue(atoms.containsAll(List.of("action:read", "action:write", "action:delete")),
                "WS_EDITOR atoms must be materialized right away: " + atoms);
        assertFalse(atoms.contains("action:exec"),
                "DSD-1500 (V179) retired exec from WS_EDITOR: " + atoms);
        assertTrue(roleBindingRepository
                        .findBySubjectTypeAndScopeTypeAndScopeId(
                                GrantPrincipalPathResolver.AGENT_PRINCIPAL, "workspace", workspaceId)
                        .stream().anyMatch(row -> principal.getId().equals(row.getSubjectId())),
                "the workspace role binding is the source of that effect");
    }
    @Test
    void defaultWorkspaceRoleBindsToAgentAndCarriesNoAgentForbiddenAtom() {
        AgentPrincipal principal = createPlainPrincipal("bl349Bindable");
        bindToWorkspace(principal.getId());
        List<String> atoms = roleAtomNames(principal.getId());
        assertTrue(atoms.containsAll(List.of("action:read", "action:write", "action:delete")),
                "the editor binding must take effect: " + atoms);
        assertFalse(atoms.contains("action:exec"),
                "DSD-1500 (V179) retired exec from WS_EDITOR: " + atoms);
        assertFalse(atoms.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF)),
                "BL-349: a workspace role must not hand MEMORY_WRITE_SELF (agent-forbidden) to an agent");
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(atoms),
                "every atom materialized from a workspace role must be agent-bindable");
    }
    @Test
    void httpWorkspaceBindingOfDefaultRoleSucceedsAndCarriesNoSelfAtom() {
        AgentPrincipal principal = createPlainPrincipal("bl349Http");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Workspace-Id", workspaceId.toString());
        Map<String, Object> body = Map.of("permissions",
                List.of(Map.of("actionClass", "read", "resource", "*")));
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/workspaces/" + workspaceId + "/agents/" + principal.getId(),
                org.springframework.http.HttpMethod.PUT, new HttpEntity<>(body, headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(principal.getId().toString(), response.getBody().get("principalId"));
        assertEquals(workspaceId.toString(), response.getBody().get("workspaceId"));
        List<String> atoms = roleAtomNames(principal.getId());
        assertFalse(atoms.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF)),
                "BL-349: binding must not hand the agent the agent-forbidden SELF atom: " + atoms);
    }
    @Test
    void unbindRevokesImmediately() {
        AgentPrincipal principal = createPlainPrincipal("unbind");
        bindToWorkspace(principal.getId());
        assertFalse(roleGrants(principal.getId(), GrantSources.ASSIGNED).isEmpty());
        assertTrue(agentPrincipalService.unbindWorkspace(userId, workspaceId, principal.getId()));
        assertEquals(0, roleGrants(principal.getId(), GrantSources.ASSIGNED).size(),
                "unbinding must remove the workspace role grants in the same transaction");
        assertFalse(agentPrincipalService.listWorkspaceAgents(userId, workspaceId).stream()
                        .anyMatch(view -> principal.getId().equals(view.principalId())),
                "and the row must disappear from the workspace list");
    }
    @Test
    void instanceAdminRoleCannotBeBoundToAnAgentPrincipal() {
        GrantPreset admin = roleRepository.findByName("ADMIN").orElseThrow();
        CpApiException refused = assertThrows(CpApiException.class,
                () -> createPlainPrincipal("adminRole", List.of(admin.getId())));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
        assertEquals("ROLE_NOT_GRANTABLE", refused.getCode());
        assertTrue(refused.getMessage().contains("instance-admin role"),
                "the detail names the rule: " + refused.getMessage());
    }
    @Test
    void unknownRoleIdIsRefusedWithTheSameStableCode() {
        CpApiException refused = assertThrows(CpApiException.class,
                () -> createPlainPrincipal("bogusRole", List.of(UUID.randomUUID())));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
        assertEquals("ROLE_NOT_GRANTABLE", refused.getCode(),
                "no 404: the code must not leak which roles exist");
    }
    @Test
    void creatingAPrincipalWhoseDefaultPresetAtomsTheCreatorLacksIsRefused() {
        User weakCreator = userRepository.saveAndFlush(new User(
                "audit-weak-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com",
                "hash", "Weak creator"));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        long principalsBefore = agentPrincipalRepository.count();
        long roleBindingsBefore = roleBindingRepository.count();
        long grantsBefore = grantRepository.count();
        CpApiException refused = assertThrows(CpApiException.class,
                () -> agentPrincipalService.createPrincipal(weakCreator.getId().toString(),
                        "WeakCreatorAgent", null, snapshot));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus(), refused.getMessage());
        assertEquals("PRIVILEGE_ESCALATION", refused.getCode(),
                "the default role is a grant: the creator must hold its atoms at the instance scope");
        assertTrue(refused.getMessage().contains("action:read"),
                "the refusal names the default-role atoms it cannot grant: " + refused.getMessage());
        assertEquals(principalsBefore, agentPrincipalRepository.count(),
                "a refused creation writes no principal row (zero partial write)");
        assertEquals(roleBindingsBefore, roleBindingRepository.count(),
                "a refused creation writes no role binding row (zero partial write)");
        assertEquals(grantsBefore, grantRepository.count(),
                "a refused creation materializes no authorization grant row (zero partial write)");
    }
    @Test
    void principalWithoutRoleRowsStillWorksThroughTheLegacyCeiling() {
        AgentPrincipal principal = createPlainPrincipal("legacyFallback");
        bindToWorkspace(principal.getId());
        roleBindingRepository.deleteAll(roleBindingRepository
                .findBySubjectTypeAndScopeTypeAndScopeId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, "workspace", workspaceId));
        grantRepository.deleteAll(roleGrants(principal.getId(), GrantSources.ASSIGNED));
        AuthorizationGrant legacy = new AuthorizationGrant();
        legacy.setId(UUID.randomUUID());
        legacy.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
        legacy.setSubjectId(principal.getId());
        legacy.setSource(GrantSources.AGENT_DEFAULT);
        legacy.setScopeType("workspace");
        legacy.setScopeId(workspaceId);
        legacy.setReadState("read");
        legacy.setPermissions(objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode()
                        .put("actionClass", "read").put("resource", "*")));
        grantRepository.saveAndFlush(legacy);
        var cap = agentPrincipalService.resolveCapFor(principal.getId(), workspaceId);
        assertTrue(cap.toString().contains("action:read"),
                "a principal without role rows keeps the legacy ceiling (rollback path): " + cap);
    }
    @Test
    void workspaceRoleBindingWithoutALegacyAgentRowStillResolves() {
        AgentPrincipal principal = createPlainPrincipal("probeNoLegacyRow");
        UUID principalId = principal.getId();
        assertFalse(workspaceAgentRepository.findById(
                        new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(principalId, workspaceId)).isPresent(),
                "precondition: the principal has no legacy workspace_agents row");
        roleBindingRepository.saveAndFlush(new GrantPresetBinding(SystemGrantPresetCatalog.WS_EDITOR_ID,
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "workspace", workspaceId,
                UUID.fromString(userId)));
        roleMaterializer.materializeSubject(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                UUID.fromString(userId), workspaceId.toString());
        var cap = agentPrincipalService.resolveCapFor(principalId, workspaceId);
        assertTrue(cap.toString().contains("action:read"),
                "a workspace role binding alone must resolve the cap (second arm of the OR): " + cap);
        assertTrue(roleBindingRepository.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "workspace", workspaceId),
                "the probe itself must see that row");
        UUID otherWorkspace = workspaceFixture.createWorkspace("task-58 other workspace").getId();
        CpApiException elsewhere = assertThrows(CpApiException.class,
                () -> agentPrincipalService.resolveCapFor(principalId, otherWorkspace));
        assertEquals(HttpStatus.FORBIDDEN, elsewhere.getStatus(),
                "an unbound workspace must not resolve through another workspace's role binding");
    }
    @Test
    void workspaceOwnerBootstrapsWithPutThenRolesBindAndStrictPathStaysIntact() {
        AgentPrincipal principal = createPlainPrincipal("bl352putbootstrap");
        assertFalse(workspaceAgentRepository.findById(
                new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(principal.getId(), workspaceId)).isPresent(),
                "precondition: a fresh principal has no workspace binding yet");
        ResponseEntity<Map> put = putWorkspaceAgent(principal.getId(), token, List.of());
        assertEquals(HttpStatus.OK, put.getStatusCode(), String.valueOf(put.getBody()));
        var cap = agentPrincipalService.resolveCapFor(principal.getId(), workspaceId);
        assertTrue(cap.isArray(), "strict resolveCapFor must succeed after the PUT bootstrap: " + cap);
        ResponseEntity<Map> roles = bindRoleAs(principal.getId(), token);
        assertEquals(HttpStatus.CONFLICT, roles.getStatusCode(), String.valueOf(roles.getBody()));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", roles.getBody().get("code"));
    }
    @Test
    void nonCreatorWithAtomButUnboundIsStillNotFound() {
        AgentPrincipal principal = createPlainPrincipal("bl352notcreator");
        Bl352Caller other = registerWithRole("bl352-other", WorkspaceRole.OWNER);
        ResponseEntity<Map> response = bindRoleAs(principal.getId(), other.token());
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", response.getBody().get("code"));
    }
    @Test
    void creatorWithoutManagementAtomIsForbidden() {
        Bl352Caller viewer = registerWithRole("bl352-viewercreator", WorkspaceRole.VIEWER);
        var template = agentTemplateService.resolveForCreation(viewer.userId(), workspaceId.toString(), null);
        AgentPrincipal principal = agentPrincipalService.createPrincipal(viewer.userId(), "bl352viewer",
                null, template.snapshot(), null, null, null, null, null, null, List.of());
        ResponseEntity<Map> response = bindRoleAs(principal.getId(), viewer.token());
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("FORBIDDEN", response.getBody().get("code"));
    }
    @Test
    void nonCreatorWithoutAtomIsForbidden() {
        AgentPrincipal principal = createPlainPrincipal("bl352noatom");
        Bl352Caller nobody = registerWithRole("bl352-nobody", WorkspaceRole.VIEWER);
        ResponseEntity<Map> response = bindRoleAs(principal.getId(), nobody.token());
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
    }
    @Test
    void instanceAdminNeitherCreatorNorBoundGetsTheVisibilityNotFound() {
        Bl352Caller instanceAdmin = registerWithRole("bl352-instanceadmin", WorkspaceRole.VIEWER);
        grantInstanceAdminRole(instanceAdmin.userId());
        AgentPrincipal principalsOwnedBySomeoneElse = createPlainPrincipal("bl352othersubject");
        ResponseEntity<Map> response = bindRoleAs(principalsOwnedBySomeoneElse.getId(), instanceAdmin.token());
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", response.getBody().get("code"));
        String detail = String.valueOf(response.getBody().get("detail"));
        assertTrue(detail.contains("may exist"), "404 must say the principal may exist unseen: " + detail);
        assertTrue(detail.contains("PUT /api/v1/workspaces/"), "404 must name the supported entry: " + detail);
    }
    @Test
    void creatorFirstBindViaPutIsNeverMechanically404() {
        AgentPrincipal principal = createPlainPrincipal("bl352creatorbootstrap");
        ResponseEntity<Map> beforePut = bindRoleAs(principal.getId(), token);
        assertNotEquals(HttpStatus.NOT_FOUND, beforePut.getStatusCode(),
                "the creator must never be told the principal does not exist: " + beforePut.getBody());
        assertEquals(HttpStatus.FORBIDDEN, beforePut.getStatusCode(), String.valueOf(beforePut.getBody()));
        assertTrue(String.valueOf(beforePut.getBody().get("detail")).contains("holds no role binding"),
                "pre-bootstrap refusal must name the missing binding: " + beforePut.getBody());
        ResponseEntity<Map> put = putWorkspaceAgent(principal.getId(), token, List.of());
        assertEquals(HttpStatus.OK, put.getStatusCode(), String.valueOf(put.getBody()));
        assertTrue(agentPrincipalService.listWorkspaceAgents(userId, workspaceId).stream()
                        .anyMatch(view -> principal.getId().equals(view.principalId())),
                "the PUT bootstrap must make the principal visible in the workspace");
        ResponseEntity<Map> afterPut = bindRoleAs(principal.getId(), token);
        assertEquals(HttpStatus.CONFLICT, afterPut.getStatusCode(), String.valueOf(afterPut.getBody()));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", afterPut.getBody().get("code"));
    }
    private void grantInstanceAdminRole(String instanceAdminUserId) {
        UUID adminId = UUID.fromString(instanceAdminUserId);
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        roleBindingRepository.saveAndFlush(new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, adminId, AccessScope.INSTANCE, null, adminId));
        roleMaterializer.materializeSubject(AuthzContext.SUBJECT_USER, adminId, adminId, null);
        authzContext.invalidate(adminId);
    }
    private record Bl352Caller(String token, String userId) {}
    private Bl352Caller registerWithRole(String prefix, WorkspaceRole role) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Bl352"), AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        User user = userRepository.findByEmail(email).orElseThrow();
        workspaceFixture.bindWorkspaceRole(workspaceId, user.getId(), role);
        return new Bl352Caller(registered.getBody().getAccessToken(), user.getId().toString());
    }
    private ResponseEntity<Map> putWorkspaceAgent(UUID principalId, String callerToken,
            List<Map<String, Object>> permissions) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(callerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Workspace-Id", workspaceId.toString());
        return restClient.exchange(
                baseUrl + "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                org.springframework.http.HttpMethod.PUT,
                new HttpEntity<>(Map.of("permissions", permissions), headers), Map.class);
    }
    private ResponseEntity<Map> bindRoleAs(UUID principalId, String callerToken) {
        Map<String, Object> body = Map.of("presetId",
                roleRepository.findByName("WS_EDITOR").orElseThrow().getId().toString());
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(callerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(
                baseUrl + "/api/v1/agent-principals/" + principalId + "/presets?workspaceId=" + workspaceId,
                org.springframework.http.HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }
    private AgentPrincipal createPlainPrincipal(String name) {
        return createPlainPrincipal(name, List.of());
    }
    private AgentPrincipal createPlainPrincipal(String name, List<UUID> roleIds) {
        var template = agentTemplateService.resolveForCreation(userId, workspaceId.toString(), null);
        return agentPrincipalService.createPrincipal(userId, name, null, template.snapshot(),
                null, null, null, null, null, null, roleIds);
    }
    private void bindToWorkspace(UUID principalId) {
        var cap = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("actionClass", "read").put("resource", "*"));
        agentPrincipalService.setWorkspaceCap(userId, workspaceId, principalId, cap);
    }
    private List<AuthorizationGrant> roleGrants(UUID principalId, String source) {
        return grantRepository
                .findScopedGrants(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                        List.of(source), workspaceId)
                .stream()
                .filter(row -> "workspace".equals(row.getScopeType()))
                .toList();
    }
    private List<String> roleAtomNames(UUID principalId) {
        return roleGrants(principalId, GrantSources.ASSIGNED).stream()
                .map(row -> row.getPermissions().path(0).path("actionClass").asText())
                .toList();
    }
}
