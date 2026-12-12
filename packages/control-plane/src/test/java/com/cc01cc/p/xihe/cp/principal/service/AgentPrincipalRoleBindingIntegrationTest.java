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

/**
 * An agent principal's permission is a <b>role binding</b>. The contract is only worth anything
 * if binding actually changes behaviour
 * immediately, so this class asserts the two states plus the guard rails around them:
 *
 * <ol>
 *   <li>bind &rarr; effective <b>now</b> (the workspace's atoms appear as {@code source='assigned'});</li>
 *   <li>unbind &rarr; gone <b>now</b> (and the row disappears from the workspace list);</li>
 *   <li>an instance-administrator role cannot be bound to an agent principal at all;</li>
 *   <li>an unknown role id is refused with the same stable code (no existence leak);</li>
 *   <li>a principal with <b>no</b> role rows still works through the snapshot ceiling — the
 *       rollback path stays open.</li>
 * </ol>
 */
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
        // Exec left the editor default, so the expected set is the workspace read/write/delete
        // triangle — asserting exec here would pin an atom the role no longer carries.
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

    /**
     * P0 regression guard: putting MEMORY_WRITE_SELF on WS_* roles turns every "bind an agent to a
     * workspace with a default workspace role" call into 403 ROLE_NOT_GRANTABLE (the atom is
     * agent-forbidden). This test binds the editor role and asserts both halves: the binding
     * succeeds, and the materialized agent atoms never contain SELF.
     */
    @Test
    void defaultWorkspaceRoleBindsToAgentAndCarriesNoAgentForbiddenAtom() {
        AgentPrincipal principal = createPlainPrincipal("bl349Bindable");
        bindToWorkspace(principal.getId());

        List<String> atoms = roleAtomNames(principal.getId());
        // The exec atom is not part of the editor default; the triangle it must still carry is
        // read/write/delete.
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

    /**
     * End-to-end at the HTTP boundary:
     * {@code PUT /api/v1/workspaces/{ws}/agents/{principal}} with the default workspace role must
     * return 200 — a 403 ROLE_NOT_GRANTABLE here means WS_EDITOR (the default agent
     * workspace role) carried the agent-forbidden MEMORY_WRITE_SELF. Also asserts the materialized
     * atoms of the agent no longer contain that atom.
     */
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

    /**
     * The creation path's <b>default role</b> ({@code AGENT_USER}) is also a grant, so a creator that
     * does not hold its atoms must be refused — before any principal row is written.
     *
     * <p>This case is separate because the workspace-side structural default binding does not cover
     * the creation path's instance-level default role, and the default grant set is the easiest place
     * to leak silently: a narrowed creator could still mint an agent with default permissions.</p>
     *
     * <p>"Zero writes" counts three kinds of rows: {@code agent_principals} /
     * {@code grant_preset_bindings} / {@code authorization_grants}. Counting principals alone is not
     * enough — an implementation that writes the binding before validating leaves orphan rows.</p>
     */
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
        // Simulate a snapshot-era row: drop the role side entirely, leave the snapshot behind.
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

    /**
     * {@code requireActiveWorkspaceBinding} has an {@code OR} because a principal may reach a
     * workspace through a <b>workspace-scoped role binding alone</b> — the {@code workspace_agents}
     * row is optional narrowing, not the reach itself. That second arm is exactly what a
     * "list every binding of the workspace, then contains()" implementation misses, so the existence
     * probe must keep answering it: with a role binding and <b>no</b> workspace_agents row the cap
     * still resolves (no 403 FORBIDDEN "holds no role binding").
     */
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

        // The probe's scope predicate is load-bearing: the same principal in *another* workspace owns
        // no binding there, so the reach gate must still answer 403 — the existence probe must never
        // degrade into "this subject has a binding somewhere".
        // A brand-new workspace (ensureOwnedWorkspace is idempotent and would hand back the same
        // one) — the fixture createWorkspace() variant opens no membership, which is what makes this
        // an unbound workspace for the principal.
        UUID otherWorkspace = workspaceFixture.createWorkspace("task-58 other workspace").getId();
        CpApiException elsewhere = assertThrows(CpApiException.class,
                () -> agentPrincipalService.resolveCapFor(principalId, otherWorkspace));
        assertEquals(HttpStatus.FORBIDDEN, elsewhere.getStatus(),
                "an unbound workspace must not resolve through another workspace's role binding");
    }

    /**
     * The correct first-bind entry is PUT (the structured default binding, which no cap gate guards);
     * the roles endpoint is usable only once a cap exists. The closed loop also proves that a pure-API
     * bootstrap works, that the strict path (session/dispatch precondition) is not relaxed, and that
     * the cap invariant still holds.
     */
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

        // ③ cap 不变量仍然生效：PUT 给的是**空 cap**，所以 roles 端点加角色必须被拒（409 设计行为，
        //    这正是"roles 不能当首绑入口"的代码依据，也是我们**没有**放宽 cap 的证明）。
        ResponseEntity<Map> roles = bindRoleAs(principal.getId(), token);
        assertEquals(HttpStatus.CONFLICT, roles.getStatusCode(), String.valueOf(roles.getBody()));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", roles.getBody().get("code"));
    }

    /** Negative 1: a non-creator with the atom but no binding ⇒ 404 (a workspace admin cannot bind anyone). */
    @Test
    void nonCreatorWithAtomButUnboundIsStillNotFound() {
        AgentPrincipal principal = createPlainPrincipal("bl352notcreator");
        Bl352Caller other = registerWithRole("bl352-other", WorkspaceRole.OWNER);

        ResponseEntity<Map> response = bindRoleAs(principal.getId(), other.token());

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", response.getBody().get("code"));
    }

    /** Negative 2: the creator itself without MANAGE_WORKSPACE_AGENTS ⇒ 403 (creator is not the atom). */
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

    /** Negative 3: a non-creator without the atom ⇒ 403 (the atom gate answers first, not "invisible"). */
    @Test
    void nonCreatorWithoutAtomIsForbidden() {
        AgentPrincipal principal = createPlainPrincipal("bl352noatom");
        Bl352Caller nobody = registerWithRole("bl352-nobody", WorkspaceRole.VIEWER);

        ResponseEntity<Map> response = bindRoleAs(principal.getId(), nobody.token());

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
    }

    /**
     * An instance administrator with a workspace context, neither creator nor bound ⇒ the
     * visibility gate answers 404.
     *
     * <p>This fills the cell the other four cases miss: the atom is present (instance-level
     * {@code MANAGE_AGENT_PRINCIPALS}), but the workspace branch of {@code requireVisible} recognises
     * only "bound" or "creator", and instanceTier does not participate there ⇒ 404
     * {@code AGENT_PRINCIPAL_NOT_FOUND}, not 403 (atom missing) and not 409 (the later cap gate). It
     * is also the code-level proof that an instance tier passes the authorization gate but not the
     * visibility gate.</p>
     */
    @Test
    void instanceAdminNeitherCreatorNorBoundGetsTheVisibilityNotFound() {
        // 实例管理员必须是该工作区成员，否则 listWorkspaceAgents 的 requireWorkspaceMember 先抛 403
        // （WORKSPACE_ACCESS_DENIED），就测不到可见性门这一层了。
        Bl352Caller instanceAdmin = registerWithRole("bl352-instanceadmin", WorkspaceRole.VIEWER);
        grantInstanceAdminRole(instanceAdmin.userId());
        AgentPrincipal principalsOwnedBySomeoneElse = createPlainPrincipal("bl352othersubject");

        ResponseEntity<Map> response = bindRoleAs(principalsOwnedBySomeoneElse.getId(), instanceAdmin.token());

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", response.getBody().get("code"));
        // 404 的 message 必须说清「可能只是看不见」并给出 PUT 前进路径，而不是让人以为是权限不足。
        String detail = String.valueOf(response.getBody().get("detail"));
        assertTrue(detail.contains("may exist"), "404 must say the principal may exist unseen: " + detail);
        assertTrue(detail.contains("PUT /api/v1/workspaces/"), "404 must name the supported entry: " + detail);
    }

    /**
     * The creator's first bind never mechanically answers 404, and it must really go through the PUT
     * bootstrap (asserting roles 200 alone is not enough).
     *
     * <p>The roles endpoint is not the first-bind entry (no cap ⇒ 409 ROLE_BINDING_EXCEEDS_CAP); the
     * first bind goes through {@code PUT /workspaces/{workspaceId}/agents/{principalId}}, and the
     * creator visibility exception (createdByUserId) keeps the first step out of the "binding needs
     * visibility, visibility comes from the binding" deadlock.</p>
     */
    @Test
    void creatorFirstBindViaPutIsNeverMechanically404() {
        AgentPrincipal principal = createPlainPrincipal("bl352creatorbootstrap");

        // ① 首绑前打 roles：创建者可见性例外放行（不是 404），撞的是「还没有工作区角色绑定」
        //    （403 FORBIDDEN，AgentPrincipalService.requireActiveWorkspaceBinding:1158-1161）。
        ResponseEntity<Map> beforePut = bindRoleAs(principal.getId(), token);
        assertNotEquals(HttpStatus.NOT_FOUND, beforePut.getStatusCode(),
                "the creator must never be told the principal does not exist: " + beforePut.getBody());
        assertEquals(HttpStatus.FORBIDDEN, beforePut.getStatusCode(), String.valueOf(beforePut.getBody()));
        assertTrue(String.valueOf(beforePut.getBody().get("detail")).contains("holds no role binding"),
                "pre-bootstrap refusal must name the missing binding: " + beforePut.getBody());

        // ② 真的调 PUT（首绑入口），而不是假设它能行。
        ResponseEntity<Map> put = putWorkspaceAgent(principal.getId(), token, List.of());
        assertEquals(HttpStatus.OK, put.getStatusCode(), String.valueOf(put.getBody()));

        // ③ after the first bind the subject joins that workspace's visible set — visibility comes from the binding.
        assertTrue(agentPrincipalService.listWorkspaceAgents(userId, workspaceId).stream()
                        .anyMatch(view -> principal.getId().equals(view.principalId())),
                "the PUT bootstrap must make the principal visible in the workspace");

        // ④ 再打 roles：仍受空 cap 约束（409），全程没有 404。
        ResponseEntity<Map> afterPut = bindRoleAs(principal.getId(), token);
        assertEquals(HttpStatus.CONFLICT, afterPut.getStatusCode(), String.valueOf(afterPut.getBody()));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", afterPut.getBody().get("code"));
    }

    /** 给一个已注册用户绑 instance 级 ADMIN 角色并立即物化。 */
    private void grantInstanceAdminRole(String instanceAdminUserId) {
        UUID adminId = UUID.fromString(instanceAdminUserId);
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        roleBindingRepository.saveAndFlush(new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, adminId, AccessScope.INSTANCE, null, adminId));
        roleMaterializer.materializeSubject(AuthzContext.SUBJECT_USER, adminId, adminId, null);
        authzContext.invalidate(adminId);
    }

    private record Bl352Caller(String token, String userId) {}

    /** 注册一个新用户并给它在该工作区的角色（OWNER 持有 MANAGE_WORKSPACE_AGENTS，VIEWER 不持有）。 */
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

    /** A minimal cap that both the principal and the actor hold — the binding is optional narrowing. */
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
