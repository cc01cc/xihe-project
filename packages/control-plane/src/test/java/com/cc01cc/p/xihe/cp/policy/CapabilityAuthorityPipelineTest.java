package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CapabilityAuthorityPipelineTest extends AbstractIntegrationTest {
    private static final String INTERNAL_TOKEN = "test-runtime-service-token";
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private GrantPresetRepository accessRoleRepository;
    @Autowired
    private GrantPresetBindingRepository bindingRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private PresetGrantMaterializer materializer;
    @Autowired
    private AuthzContext authzContext;
    @Test
    void capabilityOnlyAdminPassesTheUrlLayerGate() {
        Session session = register("cap-admin-" + UUID.randomUUID() + "@test.com");
        assertEquals(HttpStatus.FORBIDDEN.value(), postLogs(session.token()),
                "control: a registered USER has no instance-administration capability");
        bindInstanceRole(session.userId(), SystemGrantPresetCatalog.ADMIN);
        assertTrue(authzContext.isInstanceAdmin(session.userId()),
                "PLAN-0610 W4a: cap:instance:admin comes from the binding — users.role is not "
                        + "mapped any more, so the capability is the only decision input");
        assertEquals(HttpStatus.OK.value(), postLogs(session.token()),
                "cap:instance:admin alone satisfies hasAuthority() on the URL layer");
    }
    @Test
    void plainAuthenticatedUserIsForbiddenButAuthenticated() {
        Session session = register("cap-user-" + UUID.randomUUID() + "@test.com");
        assertEquals(HttpStatus.CONFLICT.value(), getSessions(session.token()),
                "authenticated() still admits an ordinary user on /api/v1/**; missing workspace"
                        + " context is a 409, not an authentication failure");
        assertEquals(HttpStatus.FORBIDDEN.value(), postLogs(session.token()),
                "the LOGS endpoint now requires cap:instance:admin");
        assertEquals(HttpStatus.UNAUTHORIZED.value(), getSessions(null),
                "no token stays 401");
    }
    @Test
    void internalServiceTokenKeepsItsSurfaceAndIsNotAnAdministrator() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(INTERNAL_TOKEN);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> heartbeat = restClient.exchange(
                baseUrl + "/internal/v1/runtime/heartbeat", HttpMethod.POST,
                new HttpEntity<>(Map.of("deviceId", "cap-pipeline-test", "status", "READY"), headers),
                Map.class);
        assertEquals(HttpStatus.OK.value(), heartbeat.getStatusCode().value(),
                "cap:runtime_infra still passes the exact Runtime whitelist");
        assertEquals(HttpStatus.FORBIDDEN.value(), postLogs(INTERNAL_TOKEN),
                "the service identity is not an instance administrator");
    }
    @Test
    void tokenIsRejectedAfterTheEpochBump() {
        Session session = register("cap-epoch-" + UUID.randomUUID() + "@test.com");
        assertEquals(HttpStatus.CONFLICT.value(), getSessions(session.token()),
                "the fresh token authenticates (409 = reached the workspace-context guard)");
        User user = userRepository.findById(session.userId()).orElseThrow();
        user.bumpTokenVersion();
        userRepository.save(user);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), getSessions(session.token()),
                "a token issued before the epoch bump must not authenticate (I4/old-token 401)");
    }
    @Test
    void bootstrapAdminStartsWithSuperAdminBindingAndMaterializedAtoms() {
        User admin = userRepository.findByEmail("admin@xihe.local").orElseThrow();
        assertTrue(authzContext.isInstanceSuper(admin.getId()),
                "T1.9 seed: the bootstrap admin holds cap:instance:super before any login");
        assertTrue(authzContext.isInstanceAdmin(admin.getId()));
        assertTrue(authzContext.canWorkspaceAdmin(admin.getId(), UUID.randomUUID()),
                "instance:admin covers every workspace (decision #15 / V12)");
        List<AuthorizationGrant> rows = grantRepository.findBySubjectTypeAndSubjectIdAndSource(
                "user", admin.getId(), GrantSources.ASSIGNED);
        assertEquals(PermissionAtomCatalog.actionAtoms().size()
                        + SystemGrantPresetCatalog.mcpCeilingAtoms().size(), rows.size(),
                "SUPER_ADMIN materializes every action atom plus the mcp:* ceiling rows "
                        + "(task-870); the 3 capability atoms are authorities");
        rows.forEach(row -> assertFalse(
                PermissionAtomCatalog.isCapabilityAtom(
                        row.getPermissions().get(0).get("actionClass").asText()),
                "capability atoms never reach grants (design #23)"));
    }
    @Test
    void removingTheAdminBindingTakesWorkspaceAdminAwayImmediately() {
        Session operator = register("cap-v4d-operator-" + UUID.randomUUID() + "@test.com");
        bindInstanceRole(operator.userId(), SystemGrantPresetCatalog.ADMIN);
        Session target = register("cap-v4d-target-" + UUID.randomUUID() + "@test.com");
        bindInstanceRole(target.userId(), SystemGrantPresetCatalog.ADMIN);
        UUID someWorkspace = UUID.randomUUID();
        assertTrue(authzContext.canWorkspaceAdmin(target.userId(), someWorkspace),
                "V4④ positive: ADMIN's default grant set covers every workspace");
        assertTrue(authzContext.isInstanceAdmin(target.userId()),
                "the same binding is the instance-administrator capability");
        List<Map<String, String>> desired = instanceBindingPairs(operator.token()).stream()
                .filter(pair -> !target.userId().toString().equals(pair.get("subjectId")))
                .toList();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(operator.token());
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> replaced = restClient.exchange(url("/api/v1/bindings?scope=instance"),
                HttpMethod.PUT, new HttpEntity<>(Map.of("bindings", desired), headers), Map.class);
        assertEquals(HttpStatus.OK.value(), replaced.getStatusCode().value(),
                String.valueOf(replaced.getBody()));
        assertFalse(authzContext.isInstanceAdmin(target.userId()),
                "V4④ reverse: the capability follows the binding, not the user");
        assertFalse(authzContext.canWorkspaceAdmin(target.userId(), someWorkspace),
                "deleting the grant must flip canWorkspaceAdmin inside the cache window");
        assertFalse(authzContext.capabilitiesFor(target.userId()).workspaceAdminAll(),
                "a second read in the same window must not resurrect the old snapshot");
    }
    private record Session(String token, UUID userId) {
    }
    private Session register(String email) {
        ResponseEntity<Map> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                Map.of("email", email, "password", TestDataFactory.PASSWORD, "name", "CapPipeline"),
                Map.class);
        assertEquals(HttpStatus.CREATED.value(), response.getStatusCode().value());
        Map<?, ?> body = assertNotNullBody(response.getBody());
        String token = (String) body.get("accessToken");
        Map<?, ?> user = (Map<?, ?>) body.get("user");
        assertNotNull(token, "registration must return an access token");
        assertNotNull(user, "registration must return the user view");
        return new Session(token, UUID.fromString((String) user.get("id")));
    }
    private static Map<?, ?> assertNotNullBody(Map<?, ?> body) {
        assertNotNull(body, "response body must not be empty");
        return body;
    }
    private void bindInstanceRole(UUID userId, String roleName) {
        GrantPreset role = accessRoleRepository.findByName(roleName).orElseThrow();
        bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectId("user", userId));
        bindingRepository.save(new GrantPresetBinding(role.getId(), "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }
    private int postLogs(String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/logs",
                HttpMethod.POST, new HttpEntity<>(Map.of("entries", List.of()), headers), Map.class);
        return response.getStatusCode().value();
    }
    private Map<?, ?> sessionsBody(String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        return response.getBody();
    }
    private int getSessions(String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        return response.getStatusCode().value();
    }
    private List<Map<String, String>> instanceBindingPairs(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<Map> listed = restClient.exchange(baseUrl + "/api/v1/bindings?scope=instance",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK.value(), listed.getStatusCode().value(),
                String.valueOf(listed.getBody()));
        Map<?, ?> body = assertNotNullBody(listed.getBody());
        List<Map<String, String>> pairs = new java.util.ArrayList<>();
        for (Object row : (List<?>) body.get("bindings")) {
            Map<?, ?> binding = (Map<?, ?>) row;
            pairs.add(Map.of("subjectId", String.valueOf(binding.get("subjectId")),
                    "presetId", String.valueOf(binding.get("presetId"))));
        }
        return pairs;
    }
}
