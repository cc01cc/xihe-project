package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import static org.junit.jupiter.api.Assertions.assertEquals;

abstract class GrantPresetAdminApiIntegrationTestBase extends AbstractReusableIntegrationTest {
    static final String PASSWORD = "Roles-pass-1";

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    AuthzContext authzContext;

    @Autowired
    JwtTokenProvider jwtTokenProvider;

    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;

    @Autowired
    PresetGrantMaterializer materializer;

    @Autowired
    RequesterAuthority requesterAuthority;

    TestRestClient api;

    @BeforeEach
    void resetState() {
        api = new TestRestClient(new JdkClientHttpRequestFactory());
        api.setFailOnServerErrorsOnly();
        jdbc.update("DELETE FROM grant_preset_bindings WHERE role_id IN"
                + " (SELECT id FROM grant_presets WHERE is_system = false)");
        jdbc.update("DELETE FROM grant_preset_atoms WHERE role_id IN"
                + " (SELECT id FROM grant_presets WHERE is_system = false)");
        jdbc.update("DELETE FROM grant_presets WHERE is_system = false");
        for (UUID id : jdbc.queryForList(
                "SELECT id FROM workspaces WHERE name LIKE 'role-api-%'", UUID.class)) {
            com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup.deleteWorkspace(jdbc, id);
        }
    }

    static JsonNode findAtom(JsonNode atoms, String name) {
        String canonical = name.startsWith(AtomNames.CAPABILITY_PREFIX)
                ? name : AtomNames.action(name);
        for (JsonNode atom : atoms) {
            if (canonical.equals(atom.path("name").asText())) {
                return atom;
            }
        }
        throw new AssertionError("atom not in catalog: " + name);
    }

    List<String> grantRowFingerprints(String subjectId) {
        return jdbc.queryForList("SELECT g.id || '|' || g.source || '|' "
                        + "|| COALESCE(g.origin_preset_id::text, '-') || '|' "
                        + "|| (g.permissions #>> '{0,actionClass}') || '@' "
                        + "|| COALESCE(g.permissions #>> '{0,resource}', '*') AS fp "
                        + "FROM grants g WHERE g.subject_type = 'user'"
                        + " AND g.subject_id = CAST(? AS UUID) AND g.source = 'assigned'"
                        + " ORDER BY fp", String.class, subjectId);
    }

    void insertCapabilityGrantRow(String subjectId) {
        jdbc.update("INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id,"
                        + " permissions, source, scope_type, scope_id, read_state)"
                        + " VALUES (gen_random_uuid(), NULL, NULL, 'user', CAST(? AS UUID),"
                        + " CAST(? AS jsonb), 'assigned', 'instance', NULL, 'read')",
                subjectId, "[{\"actionClass\":\"cap:workspace:admin\"}]");
    }

    String superAdmin(String email) throws Exception {
        register(email);
        String userId = userIdOf(login(email));
        grantInstanceRole(userId, "SUPER_ADMIN");
        return login(email);
    }

    String createRole(String token, String name, List<String> atoms) throws Exception {
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/presets",
                Map.of("name", name, "displayName", name, "atoms", atoms), token);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        return objectMapper.readTree(created.getBody()).path("id").asText();
    }

    List<Map<String, String>> instanceBindings(String token) throws Exception {
        ResponseEntity<String> listed = call(HttpMethod.GET, "/api/v1/bindings?scope=instance",
                null, token);
        assertEquals(HttpStatus.OK, listed.getStatusCode(), listed.getBody());
        List<Map<String, String>> pairs = new ArrayList<>();
        for (JsonNode binding : objectMapper.readTree(listed.getBody()).path("bindings")) {
            pairs.add(Map.of("subjectId", binding.path("subjectId").asText(),
                    "presetId", binding.path("presetId").asText()));
        }
        return pairs;
    }

    List<Map<String, String>> workspaceBindings(String token, String workspaceId)
            throws Exception {
        ResponseEntity<String> listed = call(HttpMethod.GET,
                "/api/v1/bindings?scope=workspace&scopeId=" + workspaceId, null, token);
        assertEquals(HttpStatus.OK, listed.getStatusCode(), listed.getBody());
        List<Map<String, String>> pairs = new ArrayList<>();
        for (JsonNode binding : objectMapper.readTree(listed.getBody()).path("bindings")) {
            pairs.add(Map.of("subjectId", binding.path("subjectId").asText(),
                    "presetId", binding.path("presetId").asText()));
        }
        return pairs;
    }

    ResponseEntity<String> appendInstanceBinding(String token, String subjectId,
                                                         String roleId) throws Exception {
        List<Map<String, String>> desired = new ArrayList<>(instanceBindings(token));
        desired.add(Map.of("subjectId", subjectId, "presetId", roleId));
        return putBindings(token, "instance", null, desired);
    }

    int grantRows(String subjectId, String scopeType, String scopeId) {
        return countRows("SELECT COUNT(*) FROM grants WHERE subject_id = CAST(? AS UUID)"
                        + " AND source = ? AND scope_type = ?"
                        + (scopeId == null ? "" : " AND scope_id = CAST(? AS UUID)"),
                scopeId == null
                        ? new Object[] {subjectId, GrantSources.ASSIGNED, scopeType}
                        : new Object[] {subjectId, GrantSources.ASSIGNED, scopeType, scopeId});
    }

    int bindingRows(String subjectId) {
        return countRows("SELECT COUNT(*) FROM grant_preset_bindings WHERE subject_id = CAST(? AS UUID)"
                + " AND scope_type = 'instance'", subjectId);
    }

    ResponseEntity<String> putBindings(String token, String scope, String scopeId,
                                               List<Map<String, String>> bindings) {
        String path = "/api/v1/bindings?scope=" + scope
                + (scopeId == null ? "" : "&scopeId=" + scopeId);
        return call(HttpMethod.PUT, path, Map.of("bindings", bindings), token);
    }

    String createWorkspace(String token) throws Exception {
        return workspaceFixture.createOwnedWorkspace("role-api-" + UUID.randomUUID(), userIdOf(token))
                .getId().toString();
    }

    ResponseEntity<String> call(HttpMethod method, String path, Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return api.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }

    String register(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/register"),
                Map.of("email", email, "password", PASSWORD, "name", "Roles"), String.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }

    String login(String email) throws Exception {
        ResponseEntity<String> response = api.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", email, "password", PASSWORD), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }

    String userIdOf(String token) {
        return jwtTokenProvider.getUserIdFromToken(token);
    }

    void grantInstanceRole(String userId, String roleName) {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                        + " granted_at) SELECT CAST(? AS UUID), r.id, 'user', CAST(? AS UUID),"
                        + " 'instance', NOW() FROM grant_presets r WHERE r.name = ?",
                UUID.randomUUID().toString(), userId, roleName);
        materializer.materializeSubject(AuthzContext.SUBJECT_USER, UUID.fromString(userId), null,
                null);
        authzContext.invalidate(UUID.fromString(userId));
    }

    String roleId(String name) {
        return jdbc.queryForObject("SELECT CAST(id AS VARCHAR) FROM grant_presets WHERE name = ?",
                String.class, name);
    }

    int tokenVersion(String userId) {
        return jdbc.queryForObject("SELECT token_version FROM users WHERE id = CAST(? AS UUID)",
                Integer.class, userId);
    }

    int countRows(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    int auditCount(String action) {
        return countRows("SELECT COUNT(*) FROM audit_logs WHERE action = ?", action);
    }

    static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.isObject() ? node.path("name").asText()
                : node.asText()));
        return values;
    }
}
