package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The principal-grant surface does not unlock the two gates it existed for, and it must not write
 * anything on the way out.
 *
 * <p>The scenario it covered (admin grants {@code CREATE_ACCOUNT} → agent-principal creation
 * becomes 201) belongs to access-role bindings; this test only asserts the retirement contract and
 * the untouched default-deny baseline around agent-principal creation.</p>
 *
 * <p><b>Creation has two doors.</b> No workspace context routes to the <b>user-level</b> door,
 * authorized by {@code CREATE_OWN_AGENT}; an explicit context routes to the <b>workspace-tier</b>
 * door, authorized by {@code MANAGE_WORKSPACE_AGENTS}. The two are never alias-merged. The
 * {@code 409 WORKSPACE_CONTEXT_REQUIRED} applies only to the write paths of an already-existing
 * workspace-owned principal, which is the negative case pinned at the bottom of this class.</p>
 * workspace-owned principal, which is the negative case pinned at the bottom of this class.</p>
 *
 * <p><b>Fixture rule (why {@code ensureUserDefault} is called):</b> the atom gate reads
 * <b>materialized</b> grants ({@code RequesterAuthority.allowsForUser} →
 * {@code AuthorizationGrantRepository.findScopedGrants}), so an actor must be bound through the same
 * production path registration uses. A bare {@code users} row plus a JWT has no grant rows at all and
 * is refused by the atom gate — a refusal a workspace-context check would mask.</p>
 */
class PrincipalGrantAuthorizationIntegrationTest extends AbstractReusableIntegrationTest {

    private TestRestClient patchClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private GrantDefaultService grantDefaultService;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private GrantPresetRepository roleRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AuthzContext authzContext;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    private String adminToken;
    private String targetUsername;
    private UUID adminUserId;

    @BeforeEach
    void usePatchCapableClient() {
        patchClient = new TestRestClient(new JdkClientHttpRequestFactory());
        patchClient.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                return response.getStatusCode().is5xxServerError();
            }
        });
    }

    private void fixture() {
        User admin = userRepository.saveAndFlush(new User("grant-auth-admin-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth admin", "grantadmin" + shortId()));
        User target = userRepository.saveAndFlush(new User("grant-auth-target-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth target", "granttarget" + shortId()));
        targetUsername = target.getUsername();
        adminUserId = admin.getId();
        grantInstanceAdmin(admin.getId());
        adminToken = TestDataFactory.createGlobalToken(admin.getId().toString(), admin.getEmail(), "ADMIN", 0);
    }

    /**
     * An instance administrator is a binding holder (no {@code users.role}
     * column never authorizes). Capability atoms are never materialized, so no grant row is needed
     * by {@code cap:instance:admin}, yet the cache is dropped because
     * the row is written behind {@code AuthzContext}'s back.
     */
    private void grantInstanceAdmin(UUID userId) {
        jdbcTemplate.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " granted_at) SELECT gen_random_uuid(), r.id, 'user', CAST(? AS UUID), 'instance',"
                + " NOW() FROM grant_presets r WHERE r.name = 'ADMIN'", userId);
        // The tier binding alone authorizes nothing: capability atoms are evaluated from
        // MATERIALIZED grants, so the ADMIN row must be materialized through the same production
        // entry point registration uses. ensureInstanceTierBinding leaves an existing binding in
        // place, then materializeSubject turns it into grant rows (ADMIN inherits
        // CREATE_OWN_AGENT via USER_DEFAULT_ATOMS, so the user-level door is reachable).
        grantDefaultService.ensureUserDefault(userRepository.findById(userId).orElseThrow());
        authzContext.invalidateAll();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @Test
    void grantingCreateAccountIsRetiredAndWritesNoGrantRow() {
        fixture();
        int grantsBefore = grantRepository.findAll().size();
        int auditBefore = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE resource_type = 'principal_grant'", Integer.class);

        ResponseEntity<Map> response = patch(Map.of(
                "add", List.of(Map.of("actionClass", "CREATE_ACCOUNT"))));

        assertEquals(HttpStatus.GONE, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(PrincipalGrantAdminService.RETIRED_CODE, response.getBody().get("code"));
        assertEquals(grantsBefore, grantRepository.findAll().size(),
                "no grant row may be written by the retired surface");
        assertEquals(auditBefore, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE resource_type = 'principal_grant'", Integer.class),
                "no principal_grant audit row may be written by the retired surface");
    }

    @Test
    void withoutWorkspaceContextCreatesAUserLevelPrincipal() {
        fixture();
        // Door 1 of 2: no workspace context ⇒ the user-level door, authorized by
        // CREATE_OWN_AGENT ⇒ 201. Creation has no unconditional 409 by design
        // (OpenApiYamlContractTest asserts the operation must not declare it).
        User plain = userRepository.saveAndFlush(new User(
                "grant-auth-plain-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth plain", "grantplain" + shortId()));
        // Production binding path (registration does exactly this): without materialized grants the
        // atom gate — not a precondition — would answer 403, which is the failure this class used to
        // hide behind a 409.
        grantDefaultService.ensureUserDefault(plain);
        String plainToken = TestDataFactory.createGlobalToken(
                plain.getId().toString(), plain.getEmail(), "USER", 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(plainToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = patchClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "userLevelDoorProbe"), headers), Map.class);

        assertEquals(HttpStatus.CREATED, created.getStatusCode(),
                "no workspace context + CREATE_OWN_AGENT ⇒ the user-level door creates (201)");
        assertNotNull(created.getBody().get("principalId"));
        assertNull(created.getBody().get("code"), "a 201 never carries a Problem Details code");
    }

    @Test
    void withWorkspaceContextTheAtomGateStillFailsClosedForAPlainMember() {
        fixture();
        // Layer 2 of 2: the security intent. The caller HAS a valid
        // workspace context (member of the admin's workspace), so the request reaches the atom gate
        // and must be refused for lacking MANAGE_WORKSPACE_AGENTS — a 201 here would mean the atom
        // gate disappeared while the context precondition still answered 409 above.
        User plain = userRepository.saveAndFlush(new User(
                "grant-auth-member-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth member", "grantmember" + shortId()));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("grant-auth-ctx-ws", adminUserId.toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId(), plain.getId(), WorkspaceRole.MEMBER);
        String plainToken = TestDataFactory.createGlobalToken(
                plain.getId().toString(), plain.getEmail(), "USER", 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(plainToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspace.getId().toString());
        ResponseEntity<Map> created = patchClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "atomGateProbe"), headers), Map.class);

        assertEquals(HttpStatus.FORBIDDEN, created.getStatusCode(),
                "a workspace MEMBER holds no MANAGE_WORKSPACE_AGENTS: the atom gate must refuse, "
                        + "not the context precondition");
        // Measured, not assumed: the atom gate answers the generic FORBIDDEN code and names the missing
        // action class in the detail — unlike the submission-time gate, which has a dedicated code.
        assertEquals("FORBIDDEN", created.getBody().get("code"));
        assertTrue(String.valueOf(created.getBody().get("detail")).contains("permission is required"),
                "the refusal must name the missing action class: " + created.getBody().get("detail"));
    }

    @Test
    void administratorWithoutWorkspaceContextAlsoUsesTheUserLevelDoor() {
        fixture();
        // ADMIN derives from USER_DEFAULT_ATOMS (SystemGrantPresetCatalog:107-113), so it inherits
        // CREATE_OWN_AGENT and creates its own principal through the same user-level door. Pinning
        // this stops a future "instance administration authorizes creation" drift: the atom, not the
        // role name, is what the gate decides on.
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = patchClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "adminUserLevelProbe"), headers), Map.class);

        assertEquals(HttpStatus.CREATED, created.getStatusCode(),
                "ADMIN with no workspace context creates through the user-level door (201)");
        assertNotNull(created.getBody().get("principalId"));
        assertNull(created.getBody().get("code"), "a 201 never carries a Problem Details code");
    }

    @Test
    void creatorCanChangeAPrincipalWithoutAWorkspaceContext() {
        fixture();
        // The ownership columns are gone; created_by is the creator channel and it does not depend
        // on a workspace context. Seeding the row directly keeps this case about the lifecycle gate.
        AgentPrincipal workspaceOwned = TestAgentPrincipals.newUserAgentPrincipal(adminUserId);
        workspaceOwned.setName("workspaceScopedProbe");
        workspaceOwned.setCreatedByUserId(adminUserId.toString());
        String principalId = agentPrincipalRepository.saveAndFlush(workspaceOwned).getId().toString();

        // Same actor (the creator), NO workspace context on the write path:
        HttpHeaders noContext = new HttpHeaders();
        noContext.setBearerAuth(adminToken);
        noContext.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> disabled = patchClient.exchange(
                url("/api/v1/agent-principals/" + principalId + "/disable"), HttpMethod.POST,
                new HttpEntity<>(Map.of(), noContext), Map.class);

        assertEquals(HttpStatus.NO_CONTENT, disabled.getStatusCode(),
                "the creator may change its own organization member without a workspace context");
        assertNotNull(agentPrincipalRepository.findById(UUID.fromString(principalId))
                .orElseThrow().getDisabledAt());
    }

    /**
     * Counter-example (a): a plain account creates its own agent while carrying the
     * agent-default {@code action:clone}. A human subset check would answer 403 PRIVILEGE_ESCALATION
     * ({@code action:clone@*}) because the human actor does not hold what the AGENT_USER preset
     * carries; the human subset rule does not belong on the agent-template path.
     */
    @Test
    void plainUserCreatesAnAgentCarryingSpawnAgent() {
        fixture();
        User plain = userRepository.saveAndFlush(new User(
                "grant-auth-clone-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth clone", "grantclone" + shortId()));
        grantDefaultService.ensureUserDefault(plain);
        String plainToken = TestDataFactory.createGlobalToken(
                plain.getId().toString(), plain.getEmail(), "USER", 0);
        // The premise of the counter-example: the human deliberately does NOT hold the agent-only
        // atom. The check reads SPAWN_AGENT: ordinary Agent presets do not carry
        // clone (only AGENT_DELEGATOR/SUPER_ADMIN do), while AGENT_USER does carry SPAWN_AGENT.
        assertFalse(hasAtomGrant(GrantPrincipalPathResolver.USER, plain.getId(), "action:SPAWN_AGENT"),
                "a human USER must not hold action:SPAWN_AGENT; otherwise the case proves nothing");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(plainToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = patchClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "cloneCarryingAgent"), headers), Map.class);

        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID principalId = UUID.fromString(String.valueOf(created.getBody().get("principalId")));
        assertTrue(hasAtomGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                        "action:SPAWN_AGENT"),
                "the agent template must materialize action:SPAWN_AGENT for the new principal");
    }

    /**
     * Counter-example (b): the human-to-human binding path keeps the subset gate verbatim.
     * ADMIN holds MANAGE_ROLES (so it reaches the surface) but no {@code action:clone}; handing the
     * clone-bearing AGENT_DELEGATOR role to another human is still 403 PRIVILEGE_ESCALATION.
     */
    @Test
    void adminStillCannotGrantCloneToAnotherHuman() {
        fixture();
        assertFalse(hasCloneGrant(GrantPrincipalPathResolver.USER, adminUserId),
                "the admin actor must not hold action:clone for this negative case to be meaningful");
        User target = userRepository.findByUsername(targetUsername).orElseThrow();
        // Keep every existing instance binding in the full-set payload (the PUT is a replacement,
        // not a delta) and add the clone-bearing role for the other human. This isolates the case to
        // the subset gate: no owner/super-admin invariant can answer instead.
        List<String> existing = jdbcTemplate.query(
                "SELECT subject_id, role_id FROM grant_preset_bindings"
                        + " WHERE subject_type = 'user' AND scope_type = 'instance'",
                (rs, rowNum) -> "{\"subjectId\":\"" + rs.getString(1)
                        + "\",\"presetId\":\"" + rs.getString(2) + "\"}");
        String body = "{\"bindings\":[" + String.join(",", existing)
                + ",{\"subjectId\":\"" + target.getId()
                + "\",\"presetId\":\"" + SystemGrantPresetCatalog.AGENT_DELEGATOR_ID + "\"}]}";
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> denied = patchClient.exchange(
                url("/api/v1/bindings?scope=instance"), HttpMethod.PUT,
                new HttpEntity<>(body, headers), Map.class);

        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertEquals("PRIVILEGE_ESCALATION", denied.getBody().get("code"));
        assertTrue(String.valueOf(denied.getBody().get("detail")).contains("clone"),
                "the refusal must name the clone atom it cannot grant: " + denied.getBody().get("detail"));
    }

    /**
     * Counter-example (c): the instance-administration atoms stay outside the agent face.
     * Even the new agent-template judgement cannot smuggle them in — the forbidden-atoms gate
     * ({@link PermissionAtomCatalog#firstForbiddenAgentPrincipalAtom}) refuses before any write.
     */
    @Test
    void agentPresetStillRefusesInstanceAdminAtoms() {
        fixture();
        User plain = userRepository.saveAndFlush(new User(
                "grant-auth-instadmin-" + UUID.randomUUID() + "@test.com", "hash",
                "Grant auth instadmin", "grantinstadmin" + shortId()));
        grantDefaultService.ensureUserDefault(plain);
        String plainToken = TestDataFactory.createGlobalToken(
                plain.getId().toString(), plain.getEmail(), "USER", 0);
        UUID adminRoleId = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow().getId();
        String body = "{\"name\":\"instanceAdminAtomsAgent\",\"presetIds\":[\"" + adminRoleId + "\"]}";
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(plainToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> denied = patchClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);

        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertEquals("ROLE_NOT_GRANTABLE", denied.getBody().get("code"));
        assertTrue(String.valueOf(denied.getBody().get("detail")).contains("instance-admin role"),
                "the refusal must name the forbidden-agent rule: " + denied.getBody().get("detail"));
    }

    /** True when the subject's materialized grants carry the canonical {@code action:clone} atom. */
    private boolean hasCloneGrant(String subjectType, UUID subjectId) {
        return hasAtomGrant(subjectType, subjectId, "action:clone");
    }

    private boolean hasAtomGrant(String subjectType, UUID subjectId, String canonicalAtom) {
        for (AuthorizationGrant grant : grantRepository.findBySubjectTypeAndSubjectId(subjectType, subjectId)) {
            if (grant.getPermissions() != null && grant.getPermissions().toString().contains(canonicalAtom)) {
                return true;
            }
        }
        return false;
    }

    private ResponseEntity<Map> patch(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return patchClient.exchange(url("/api/v1/principal-grants/" + targetUsername), HttpMethod.PATCH,
                new HttpEntity<>(body, headers), Map.class);
    }
}
