package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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

class WorkspaceMembershipSeamIntegrationTest extends AbstractReusableIntegrationTest {
    private static final String PASSWORD = "Seam-pass-1";
    @Autowired
    private JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private AuthzContext authzContext;
    private TestRestClient api() {
        TestRestClient api = new TestRestClient(new JdkClientHttpRequestFactory());
        api.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.HttpStatusCode statusCode) {
                return statusCode.is5xxServerError();
            }
        });
        return api;
    }
    @Test
    void bindingApiGrantsMembershipForEveryReader() throws Exception {
        String ownerToken = register("seam-owner@test.com");
        String workspaceId = createWorkspace(ownerToken, "seam-binding");
        String superToken = superAdmin("seam-binding-admin@test.com");
        String memberId = userIdOf(register("seam-member@test.com"));
        String memberToken = login("seam-member@test.com");
        assertEquals(HttpStatus.FORBIDDEN,
                call(HttpMethod.GET, "/api/v1/workspaces/" + workspaceId, null, memberToken,
                        workspaceId).getStatusCode());
        List<Map<String, String>> desired = new java.util.ArrayList<>(
                workspaceBindings(superToken, workspaceId));
        desired.add(Map.of("subjectId", memberId, "presetId", roleId("WS_EDITOR")));
        ResponseEntity<String> granted = call(HttpMethod.PUT,
                "/api/v1/bindings?scope=workspace&scopeId=" + workspaceId,
                Map.of("bindings", desired), superToken);
        assertEquals(HttpStatus.OK, granted.getStatusCode(), granted.getBody());
        assertEquals(HttpStatus.OK,
                call(HttpMethod.GET, "/api/v1/workspaces/" + workspaceId, null, memberToken,
                        workspaceId).getStatusCode());
        ResponseEntity<String> members = call(HttpMethod.GET,
                "/api/v1/workspaces/" + workspaceId + "/members", null, memberToken, workspaceId);
        assertEquals(HttpStatus.OK, members.getStatusCode(), members.getBody());
        assertTrue(objectMapper.readTree(members.getBody()).findValuesAsString("userId")
                        .contains(memberId),
                "the granted subject appears in the member list");
        ResponseEntity<String> workspaces = call(HttpMethod.GET, "/api/v1/workspaces", null,
                memberToken);
        assertEquals(HttpStatus.OK, workspaces.getStatusCode(), workspaces.getBody());
        assertTrue(objectMapper.readTree(workspaces.getBody()).findValuesAsString("id")
                        .contains(workspaceId),
                "the workspace appears in the subject's workspace list");
        assertEquals(PresetAtomExpectations.materializedAtomCount(SystemGrantPresetCatalog.WS_EDITOR),
                grantRows(memberId, workspaceId),
                "WS_EDITOR materializes one row per catalog action atom (0651 M2 widened 4→7)");
    }
    @Test
    void memberRemovalDropsTheBindingForEveryReader() throws Exception {
        String ownerToken = register("seam-removal-owner@test.com");
        String ownerId = userIdOf(ownerToken);
        String workspaceId = createWorkspace(ownerToken, "seam-removal");
        String memberId = userIdOf(register("seam-removal-member@test.com"));
        String memberToken = login("seam-removal-member@test.com");
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                        + " scope_id, granted_at) SELECT gen_random_uuid(), r.id, 'user',"
                        + " CAST(? AS UUID), 'workspace', CAST(? AS UUID), NOW()"
                        + " FROM grant_presets r WHERE r.name = 'WS_EDITOR'", memberId, workspaceId);
        assertEquals(HttpStatus.OK,
                call(HttpMethod.GET, "/api/v1/workspaces/" + workspaceId, null, memberToken,
                        workspaceId).getStatusCode());
        assertEquals(List.of("WS_EDITOR"), workspaceTierRoles(memberId, workspaceId));
        ResponseEntity<String> removed = call(HttpMethod.DELETE,
                "/api/v1/workspaces/" + workspaceId + "/members/" + memberId, null, ownerToken);
        assertEquals(HttpStatus.NO_CONTENT, removed.getStatusCode(), removed.getBody());
        assertTrue(workspaceTierRoles(memberId, workspaceId).isEmpty());
        assertEquals(HttpStatus.FORBIDDEN,
                call(HttpMethod.GET, "/api/v1/workspaces/" + workspaceId, null, memberToken,
                        workspaceId).getStatusCode());
        assertEquals(List.of("WS_OWNER"), workspaceTierRoles(ownerId, workspaceId));
    }
    @Test
    void nonMemberDenialIsLoggedAsActionAtomDeniedWithSourceNone() throws Exception {
        String ownerToken = register("seam-atom-owner@test.com");
        String workspaceId = createWorkspace(ownerToken, "seam-atom");
        String outsiderToken = register("seam-atom-outsider@test.com");
        String outsiderId = userIdOf(outsiderToken);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        ch.qos.logback.classic.Logger policyLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RequesterAuthority.class);
        policyLogger.addAppender(appender);
        ResponseEntity<String> denied;
        try {
            denied = call(HttpMethod.GET, "/api/v1/workspaces/" + workspaceId + "/members",
                    null, outsiderToken);
        } finally {
            policyLogger.detachAppender(appender);
        }
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), denied.getBody());
        ch.qos.logback.classic.spi.ILoggingEvent event = appender.list.stream()
                .filter(candidate -> candidate.getFormattedMessage()
                        .contains("event=action_atom_denied"))
                .filter(candidate -> candidate.getFormattedMessage()
                        .contains("subject=" + outsiderId))
                .findFirst().orElse(null);
        assertNotNull(event, "the member-face denial must log action_atom_denied: " + appender.list);
        assertEquals(ch.qos.logback.classic.Level.WARN, event.getLevel());
        java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
        for (String part : event.getFormattedMessage().split(" ")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                fields.put(part.substring(0, eq), part.substring(eq + 1));
            }
        }
        assertEquals(5, fields.size(), event.getFormattedMessage());
        assertEquals("action:MANAGE_WORKSPACE_MEMBERS", fields.get("atom"));
        assertEquals(outsiderId, fields.get("subject"));
        assertEquals(workspaceId, fields.get("workspaceId"));
        assertEquals("none", fields.get("source"));
    }
    @Test
    void memberListReadsDoNotWriteAuditRowsButADeniedGrantStillDoes() throws Exception {
        String ownerToken = register("seam-audit-owner-" + UUID.randomUUID() + "@test.com");
        String workspaceId = createWorkspace(ownerToken, "seam-audit");
        String adminToken = instanceAdmin("seam-audit-admin-" + UUID.randomUUID() + "@test.com");
        String subjectId = userIdOf(
                register("seam-audit-subject-" + UUID.randomUUID() + "@test.com"));
        int before = auditRows();
        String deniedSql = "SELECT COUNT(*) FROM audit_logs"
                + " WHERE action = 'role_grant_guard_denied'";
        int deniedBefore = countRows(deniedSql);
        for (int attempt = 1; attempt <= 3; attempt++) {
            ResponseEntity<String> read = call(HttpMethod.GET,
                    "/api/v1/workspaces/" + workspaceId + "/members", null, ownerToken, workspaceId);
            assertEquals(HttpStatus.OK, read.getStatusCode(),
                    "member-list GET #" + attempt + ": " + read.getBody());
        }
        assertEquals(before, auditRows(),
                "V7: three member-list GETs must leave the audit_logs row count unchanged");
        assertEquals(deniedBefore, countRows(deniedSql),
                "the read face must not fabricate a denial row either");
        ResponseEntity<String> denied = call(HttpMethod.PUT, "/api/v1/bindings?scope=instance",
                Map.of("bindings", List.of(Map.of("subjectId", subjectId,
                        "presetId", roleId("SUPER_ADMIN")))), adminToken);
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), denied.getBody());
        String deniedBody = denied.getBody();
        assertNotNull(deniedBody, "a 403 must carry a problem body");
        assertTrue(deniedBody.contains("PRIVILEGE_ESCALATION"), deniedBody);
        assertEquals(before + 1, auditRows(),
                "the rejected escalation adds exactly its one audited decision row");
        assertEquals(deniedBefore + 1, countRows(deniedSql),
                "the added row is the guard's denial, not a read-face row");
    }
    private String superAdmin(String email) throws Exception {
        register(email);
        String userId = userIdOf(login(email));
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                        + " granted_at) SELECT CAST(? AS UUID), r.id, 'user', CAST(? AS UUID),"
                        + " 'instance', NOW() FROM grant_presets r WHERE r.name = 'SUPER_ADMIN'",
                UUID.randomUUID().toString(), userId);
        materializeInstance(userId);
        return login(email);
    }
    private String instanceAdmin(String email) throws Exception {
        register(email);
        String userId = userIdOf(login(email));
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                        + " granted_at) SELECT CAST(? AS UUID), r.id, 'user', CAST(? AS UUID),"
                        + " 'instance', NOW() FROM grant_presets r WHERE r.name = 'ADMIN'",
                UUID.randomUUID().toString(), userId);
        materializeInstance(userId);
        return login(email);
    }
    private void materializeInstance(String userId) {
        jdbc.update("DELETE FROM grants WHERE subject_type = 'user' AND subject_id = CAST(? AS UUID)"
                + " AND source = 'assigned' AND scope_type = 'instance'", userId);
        jdbc.update("INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id,"
                        + " permissions, source, scope_type, read_state)"
                        + " SELECT gen_random_uuid(), 'user', CAST(? AS UUID), 'user',"
                        + " CAST(? AS UUID), jsonb_build_array(jsonb_build_object('actionClass',"
                        + " rp.action_class) || CASE WHEN rp.resource_pattern = '*' THEN '{}'::jsonb"
                        + " ELSE jsonb_build_object('resource', rp.resource_pattern) END),"
                        + " 'assigned', 'instance', 'read'"
                        + " FROM grant_preset_bindings b JOIN grant_preset_atoms rp ON rp.role_id = b.role_id"
                        + " WHERE b.subject_type = 'user' AND b.subject_id = CAST(? AS UUID)"
                + " AND b.scope_type = 'instance' AND rp.action_class NOT LIKE 'cap:%'",
                userId, userId, userId);
        authzContext.invalidate(UUID.fromString(userId));
    }
    private String createWorkspace(String token, String prefix) throws Exception {
        return workspaceFixture.createOwnedWorkspace(prefix + "-" + UUID.randomUUID(), userIdOf(token))
                .getId().toString();
    }
    private List<Map<String, String>> workspaceBindings(String token, String workspaceId)
            throws Exception {
        ResponseEntity<String> listed = call(HttpMethod.GET,
                "/api/v1/bindings?scope=workspace&scopeId=" + workspaceId, null, token);
        assertEquals(HttpStatus.OK, listed.getStatusCode(), listed.getBody());
        List<Map<String, String>> pairs = new java.util.ArrayList<>();
        for (JsonNode binding : objectMapper.readTree(listed.getBody()).path("bindings")) {
            pairs.add(Map.of("subjectId", binding.path("subjectId").asText(),
                    "presetId", binding.path("presetId").asText()));
        }
        return pairs;
    }
    private ResponseEntity<String> call(HttpMethod method, String path, Object body, String token) {
        return call(method, path, body, token, null);
    }
    private ResponseEntity<String> call(HttpMethod method, String path, Object body, String token,
                                        String workspaceHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (workspaceHeader != null) {
            headers.set("X-Workspace-Id", workspaceHeader);
        }
        return api().exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }
    private String register(String email) throws Exception {
        ResponseEntity<String> response = api().postForEntity(url("/api/v1/auth/register"),
                Map.of("email", email, "password", PASSWORD, "name", "Seam"), String.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }
    private String login(String email) throws Exception {
        ResponseEntity<String> response = api().postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", email, "password", PASSWORD), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return objectMapper.readTree(response.getBody()).path("accessToken").asText();
    }
    private String userIdOf(String token) {
        return jwtTokenProvider.getUserIdFromToken(token);
    }
    private String roleId(String name) {
        return jdbc.queryForObject("SELECT CAST(id AS VARCHAR) FROM grant_presets WHERE name = ?",
                String.class, name);
    }
    private List<String> workspaceTierRoles(String userId, String workspaceId) {
        return jdbc.queryForList("SELECT r.name FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                        + " WHERE b.subject_type = 'user' AND b.subject_id = CAST(? AS UUID)"
                        + " AND b.scope_type = 'workspace' AND b.scope_id = CAST(? AS UUID)"
                        + " AND r.name LIKE 'WS_%' ORDER BY r.name",
                String.class, userId, workspaceId);
    }
    private int grantRows(String userId, String workspaceId) {
        return countRows("SELECT COUNT(*) FROM grants WHERE subject_type = 'user'"
                + " AND subject_id = CAST(? AS UUID) AND source = 'assigned'"
                + " AND scope_type = 'workspace' AND scope_id = CAST(? AS UUID)",
                userId, workspaceId);
    }
    private int auditRows() {
        return countRows("SELECT COUNT(*) FROM audit_logs");
    }
    private int countRows(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        assertNotNull(count);
        return count;
    }
}
