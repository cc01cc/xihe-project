package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import tools.jackson.databind.JsonNode;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPrincipalControllerContractTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceAgentRepository bindingRepository;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository roleBindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Autowired private com.cc01cc.p.xihe.cp.policy.GrantDefaultService grantDefaultService;

    private UUID userId;
    private String token;
    private UUID workspaceId;
    private final List<UUID> testRoleIds = new java.util.ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        if (userId != null) {
            List<UUID> principalIds = jdbcTemplate.queryForList(
                    "SELECT id FROM agent_principals WHERE created_by_user_id = ?::uuid", UUID.class, userId.toString());
            for (UUID principalId : principalIds) {
                bindingRepository.deleteAll(bindingRepository.findByIdPrincipalId(principalId));
                grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
                jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_principal' "
                        + "AND CAST(resource_id AS VARCHAR) = ?", principalId.toString());
                principalRepository.deleteById(principalId);
            }
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            roleBindingRepository.deleteAll(
                    roleBindingRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
        }
        for (UUID roleId : testRoleIds) {
            permissionRepository.deleteAll(permissionRepository.findByIdRoleId(roleId));
            accessRoleRepository.deleteById(roleId);
        }
        testRoleIds.clear();
    }

    @Test
    void createAccountRequiresIndependentGrantAndCreatesSnapshotWithoutWorkspaceBinding() throws Exception {
        fixture();
        int principalCount = principalRepository.findAll().size();

        // Layer 1 of 2: there is no context precondition — a contextless create is the user-level
        // door authorized by CREATE_OWN_AGENT. The equivalent
        // fail-closed proof is the atom gate itself: an actor holding no grants gets 403.
        ResponseEntity<Map> denied = mutate(HttpMethod.POST, "/api/v1/agent-principals",
                Map.of("name", "NoGrant"), contextlessToken());
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertEquals("FORBIDDEN", denied.getBody().get("code"));
        // Layer 2 of 2: valid workspace context, no MANAGE_WORKSPACE_AGENTS ⇒ 403 (the original intent;
        // asserting only Layer 1 above would let the workspace atom gate disappear unnoticed).
        ResponseEntity<Map> forbidden = create(Map.of("name", "NoGrantInContext"), workspaceId);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode(), String.valueOf(forbidden.getBody()));
        assertEquals(principalCount, principalRepository.findAll().size());
        assertEquals(0, auditCount());

        addGrant("MANAGE_WORKSPACE_AGENTS", "*");
        // `scope` is not part of the create body: the tier field is gone, and
        // `AgentPrincipalCreateRequest` is additionalProperties:false, so an unknown field answers 400
        // INVALID_REQUEST. `scope` is not a view field either.
        ResponseEntity<Map> created = create(Map.of("name", "BareDefaultAgent"), workspaceId);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        Map<String, Object> body = created.getBody();
        assertNotNull(body);
        assertNotNull(body.get("principalId"));
        assertEquals(null, body.get("templateId"));
        assertEquals(null, body.get("templateName"));
        assertFalse(body.containsKey("permissions"));
        assertFalse(body.containsKey("scope"),
                "D-174 removed the principal tier from the wire (no `scope` in AgentPrincipalView)");
        assertEquals("USER", body.get("origin"));
        assertEquals("principal", body.get("dataPartition"));
        assertEquals("owner_metadata_only", body.get("contentVisibilityPolicy"));
        assertFalse(body.containsKey("ownerUserId"));
        assertFalse(body.containsKey("ownership"));
        // The persona key is part of the create echo.
        // Fixture appends no persona, so the value must be the *built-in default template* persona
        // (non-null, non-blank) — the wire may not omit the key, and may not synthesize a different
        // string than what the frozen snapshot holds.
        assertTrue(body.containsKey("systemPrompt"),
                "task-974/R35: AgentPrincipalWireView always projects the persona key: " + body);
        assertTrue(body.get("systemPrompt") instanceof String persona && !persona.isBlank(),
                "the built-in default template persona is not empty: " + body);
        assertFalse(body.containsKey("provider"));

        UUID principalId = UUID.fromString((String) body.get("principalId"));
        var principal = principalRepository.findById(principalId).orElseThrow();
        assertEquals("BareDefaultAgent", principal.getName());
        assertEquals(userId.toString(), principal.getCreatedByUserId());
        assertTrue(principal.getTemplateSnapshot().path("templateName").isNull());
        // The echo is the persisted value, not a re-derived default — same key, same text.
        assertEquals(principal.getTemplateSnapshot().path("systemPrompt").asText(),
                body.get("systemPrompt"),
                "the create echo projects template_snapshot.systemPrompt verbatim: " + body);
        // The default template snapshot is the caller's materialized atom set (instance USER default
        // set ∪ workspace ring ∪ the management atom granted here), derived from the role catalog
        // rather than written as literals. The fixture binds the caller as MEMBER, which normalizes
        // to EDITOR, so the workspace ring is the WS_EDITOR atom set.
        java.util.Set<String> expectedDefaultAtoms = new java.util.HashSet<>(
                com.cc01cc.p.xihe.cp.policy.PresetAtomExpectations.materializedAtoms(
                        SystemGrantPresetCatalog.USER));
        expectedDefaultAtoms.addAll(com.cc01cc.p.xihe.cp.policy.PresetAtomExpectations.materializedAtoms(
                SystemGrantPresetCatalog.WS_EDITOR));
        expectedDefaultAtoms.add(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS));
        assertEquals(expectedDefaultAtoms,
                new java.util.HashSet<>(actionClasses(principal.getTemplateSnapshot().path("permissions"))),
                "the default template snapshot is the caller's materialized atom set");
        assertTrue(bindingRepository.findByIdPrincipalId(principalId).isEmpty());
        // Creation materializes the default instance role, one atom per row (uq_grants_role_atom).
        // The agent's default instance role is AGENT_USER (not USER); the expectation is derived from
        // the role catalog as the single source, never written as literals.
        java.util.Set<String> expectedAtoms =
                com.cc01cc.p.xihe.cp.policy.PresetAtomExpectations.declaredAtoms(SystemGrantPresetCatalog.AGENT_USER);
        java.util.Set<String> actualAtoms = new java.util.HashSet<>(jdbcTemplate.queryForList(
                "SELECT jsonb_array_elements(permissions)->>'actionClass' FROM grants"
                        + " WHERE subject_type = 'agent_principal' AND subject_id = ?::uuid",
                String.class, principalId));
        assertEquals(expectedAtoms, actualAtoms,
                "each bound-role atom is exactly one grant row: " + actualAtoms);
        assertEquals(1, auditCount());
        assertEquals(principalId.toString(), jdbcTemplate.queryForObject(
                "SELECT resource_id FROM audit_logs WHERE action = 'agent_principal_created' AND user_id = ?::uuid",
                String.class, userId));
    }

    @Test
    void createEchoExposesDefaultUserDataPolicies() {
        fixture();
        addGrant("MANAGE_WORKSPACE_AGENTS", "*");

        ResponseEntity<Map> created = create(Map.of("name", "UserDataPoliciesAgent"), workspaceId);

        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals("principal", created.getBody().get("dataPartition"));
        assertEquals("owner_metadata_only", created.getBody().get("contentVisibilityPolicy"));
    }

    @Test
    void createRejectsInjectedFieldsBeforeWriting() throws Exception {
        fixture();
        addGrant("MANAGE_WORKSPACE_AGENTS", "*");
        int principalCount = principalRepository.findAll().size();
        ResponseEntity<Map> response = create(Map.of(
                "name", "Injected", "templateId", UUID.randomUUID().toString(), "createdByUserId", UUID.randomUUID().toString()));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(principalCount, principalRepository.findAll().size());
        assertEquals(0, auditCount());

        ResponseEntity<Map> blankTemplate = create(Map.of("name", "BlankTemplate", "templateId", ""));
        assertEquals(HttpStatus.BAD_REQUEST, blankTemplate.getStatusCode());
        assertEquals(principalCount, principalRepository.findAll().size());
        assertEquals(0, auditCount());
    }

    /** Existence is resolved first; an unknown id is a 404 even without a workspace context. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"disable", "update"})
    void mutationWithoutWorkspaceContextOnAnUnknownIdAnswersNotFound(String operation) {
        fixture();
        // 这个调用者没有任何 workspace membership；存在性判定不依赖上下文。
        String contextlessToken = contextlessToken();
        UUID unknown = UUID.randomUUID();
        ResponseEntity<Map> response = operation.equals("disable")
                ? mutate(HttpMethod.POST, "/api/v1/agent-principals/" + unknown + "/disable", null, contextlessToken)
                : mutate(HttpMethod.PATCH, "/api/v1/agent-principals/" + unknown,
                        Map.of("contextPolicy", Map.of("memory", Map.of("enabled", true))), contextlessToken);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(),
                "D-196: existence is resolved first, so an unknown id is a 404 even without a context "
                        + "(the accepted residual oracle) (" + operation + "): " + response.getBody());
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", response.getBody().get("code"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"disable", "update"})
    void mutationWithoutWorkspaceContextOnAnotherCreatorsRowAnswers403(String operation) {
        fixture();
        String contextlessToken = contextlessToken();
        // An ordinary organization member created by the fixture user; the contextless caller is
        // a different account with no management channel.
        com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal principal =
                com.cc01cc.p.xihe.cp.support.TestAgentPrincipals.newUserAgentPrincipal(userId);
        principal.setName("ws-scoped-" + UUID.randomUUID());
        principal.setCreatedByUserId(userId.toString());
        principal.setTemplateId("template-1");
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        UUID principalId = principalRepository.saveAndFlush(principal).getId();

        ResponseEntity<Map> response = operation.equals("disable")
                ? mutate(HttpMethod.POST, "/api/v1/agent-principals/" + principalId + "/disable",
                        null, contextlessToken)
                : mutate(HttpMethod.PATCH, "/api/v1/agent-principals/" + principalId,
                        Map.of("contextPolicy", Map.of("memory", Map.of("enabled", true))), contextlessToken);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(),
                "a non-creator without management authority is refused (" + operation + "): "
                        + response.getBody());
        // LEAD 2026-12-07: disable is the lifecycle door (AgentLifecycleService), while PATCH
        // goes through the principal settings door (PrincipalLifecycleSupport). Both refuse the
        // same caller; the code strings differ by gate, not by authority.
        assertEquals(operation.equals("disable") ? "AGENT_LIFECYCLE_FORBIDDEN"
                : "AGENT_PRINCIPAL_MANAGE_FORBIDDEN", response.getBody().get("code"));
    }

    /** A caller with no workspace membership at all — no interceptor fallback can invent a context. */
    private String contextlessToken() {
        User contextless = userRepository.saveAndFlush(new User(
                "principal-create-contextless-" + UUID.randomUUID() + "@test.com", "hash", "Contextless"));
        return TestDataFactory.createGlobalToken(
                contextless.getId().toString(), contextless.getEmail(), "USER", 0);
    }

    private ResponseEntity<Map> mutate(HttpMethod method, String path, Map<String, Object> body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        // PATCH 需要 JDK client（URLConnection 不支持 PATCH）；4xx 不抛异常，便于断言状态码。
        com.cc01cc.p.xihe.cp.support.TestRestClient client = new com.cc01cc.p.xihe.cp.support.TestRestClient(
                new org.springframework.http.client.JdkClientHttpRequestFactory());
        client.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.client.ClientHttpResponse response)
                    throws java.io.IOException {
                return response.getStatusCode().is5xxServerError();
            }
        });
        return client.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User("principal-create-" + UUID.randomUUID() + "@test.com", "hash", "Principal create test"));
        userId = user.getId();
        token = TestDataFactory.createGlobalToken(userId.toString(), user.getEmail(), "USER", 0);
        // Create gives a new agent the default AGENT_USER atoms, and GrantabilityGuard requires the
        // caller to hold them, so the fixture claims the instance USER default set through the
        // production registration path (the same call AuthService makes) instead of naming atoms.
        grantDefaultService.ensureUserDefault(user);
        // agent-principal 创建有两层门，两层都要能测到 ——
        // (1) 无上下文时走 CREATE_OWN_AGENT，无默认授权 ⇒ 403；
        // (2) 有上下文但主体缺 MANAGE_WORKSPACE_AGENTS ⇒ 403。
        // 这个 Workspace 只为第 (2) 层提供合法上下文，且**不能由被测算用户自己拥有**：
        // WS_OWNER 会物化 MANAGE_WORKSPACE_AGENTS（workspace:admin），那样第 (2) 层就永远绿。
        // 所以让一个独立账号当 owner，被测用户只做 MEMBER。
        User workspaceOwner = userRepository.saveAndFlush(new User(
                "principal-create-wsowner-" + UUID.randomUUID() + "@test.com", "hash", "Workspace owner"));
        workspaceId = workspaceFixture.createOwnedWorkspace(
                "principal-create-ctx", workspaceOwner.getId().toString()).getId();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.MEMBER);
    }

    /**
     * The caller ceiling is seeded through a role: a test-only role bound at instance scope
     * and materialized into {@code grants(source='assigned')}.
     *
     * <p>The previous helper wrote a {@code source='direct'} row, which the authorization gates no
     * longer read ({@code GrantSources.EVALUATION_SOURCES} excludes the retired sources). Keeping the
     * helper on {@code role} is also what the product does: a direct row is not an authorization
     * input any more.</p>
     */
    private void addGrant(String actionClass, String resource) {
        UUID roleId = UUID.randomUUID();
        accessRoleRepository.save(new GrantPreset(roleId, "TEST_GRANT_" + roleId.toString().replace("-", "").toUpperCase(), "Test grant role",
                "test-only role", false));
        permissionRepository.save(new GrantPresetAtom(roleId,
                com.cc01cc.p.xihe.cp.policy.AtomNames.action(actionClass), resource));
        roleBindingRepository.save(new GrantPresetBinding(roleId, "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
        testRoleIds.add(roleId);
    }

    private List<String> actionClasses(JsonNode permissions) {
        return java.util.stream.StreamSupport.stream(permissions.spliterator(), false)
                .map(atom -> atom.path("actionClass").asText()).toList();
    }

    private int auditCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_principal_created' AND user_id = ?::uuid",
                Integer.class, userId);
    }

    private ResponseEntity<Map> create(Map<String, Object> body) {
        return create(body, null);
    }

    private ResponseEntity<Map> create(Map<String, Object> body, UUID withWorkspace) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (withWorkspace != null) {
            headers.set("X-Workspace-Id", withWorkspace.toString());
        }
        return restClient.exchange(url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }
}
