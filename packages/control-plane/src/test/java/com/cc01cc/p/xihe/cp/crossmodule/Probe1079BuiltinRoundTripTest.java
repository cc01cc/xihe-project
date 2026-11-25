package com.cc01cc.p.xihe.cp.crossmodule;

import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1079 probe (temporary): proves the instance-layer read→write round-trip contract over real
 * HTTP on PostgreSQL. Run against the pre-fix service it must be red (409 on an untouched echo).
 */
class Probe1079BuiltinRoundTripTest extends AbstractWireMockPgTest {

    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private AuthzContext authzContext;
    @Autowired private GrantPresetRepository roleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private PresetGrantMaterializer roleGrantMaterializer;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApiRequestTemplateService templates;

    private String token;
    private String userId;

    private void grantInstanceAdmin(UUID target) {
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        bindingRepository.saveAndFlush(new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, target, AccessScope.INSTANCE, null, target));
        roleGrantMaterializer.materializeSubject("user", target, target, null);
        authzContext.invalidate(target);
        assertTrue(authzContext.isInstanceAdmin(target), "fixture must really hold instance:admin");
    }

    private void login() {
        token = registerAndLogin();
        userId = jwtTokenProvider.getUserIdFromToken(token);
        Workspace ws = TestDataFactory.directAttachWorkspace("task-1079 probe");
        ws = workspaceRepository.save(ws);
        workspaceFixture.bindWorkspaceRole(ws.getId().toString(), userId, WorkspaceRole.OWNER);
        token = jwtTokenProvider.createAccessToken(userId, jwtTokenProvider.getEmailFromToken(token), "USER",
                ws.getId().toString(), 0);
        grantInstanceAdmin(UUID.fromString(userId));
    }

    private ResponseEntity<Map> get(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private ResponseEntity<Map> put(String path, Map<String, String> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(url(path), HttpMethod.PUT, new HttpEntity<>(body, headers), Map.class);
    }

    private String instanceTemplates() {
        ResponseEntity<Map> read = get("/api/v1/config/api-request-templates?layer=instance");
        assertEquals(HttpStatus.OK, read.getStatusCode(), String.valueOf(read.getBody()));
        return String.valueOf(read.getBody().get("templates"));
    }

    private boolean isBuiltin(JsonNode row) {
        for (JsonNode builtin : templates.builtins()) {
            if (row.path("id").asText().equals(builtin.path("id").asText())
                    && row.path("version").asInt() == builtin.path("version").asInt()) {
                return true;
            }
        }
        return false;
    }

    @Test
    void untouchedInstanceEchoRoundTripsAndKeepsBuiltinsUnpersisted() throws Exception {
        login();
        String echoed = instanceTemplates();
        JsonNode rows = objectMapper.readTree(echoed);
        long builtinRows = 0;
        for (JsonNode row : rows) {
            if (isBuiltin(row)) {
                builtinRows++;
            }
        }
        assertTrue(builtinRows >= 2, "the instance read face must expose built-in rows");

        ResponseEntity<Map> echoedPut = put("/api/v1/config/instance/api-request-templates",
                Map.of("templates", echoed));
        assertEquals(HttpStatus.OK, echoedPut.getStatusCode(),
                "read → untouched whole-table PUT must be accepted: " + echoedPut.getBody());

        var node = objectMapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("version", 1)
                .put("name", "probe copy").put("description", "probe").put("apiTypeId", "openai-chat-completions")
                .put("apiTypeVersion", 1)
                .put("bodySource", "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],\"stream\":true}")
                .put("status", "published");
        var withUserRow = objectMapper.createArrayNode();
        rows.forEach(withUserRow::add);
        withUserRow.add(node);
        assertEquals(HttpStatus.OK, put("/api/v1/config/instance/api-request-templates",
                Map.of("templates", objectMapper.writeValueAsString(withUserRow))).getStatusCode());
        String stored = instanceTemplates();
        assertTrue(stored.contains(node.path("id").asText()), "a user-authored row must persist");

        Number rowsCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM config WHERE layer='instance' AND domain='api-request-templates' "
                        + "AND config_key='templates'", Number.class);
        String storedTemplates = jdbc.queryForObject(
                "SELECT config_value FROM config WHERE layer='instance' AND domain='api-request-templates' "
                        + "AND config_key='templates'", String.class);
        assertEquals(1, rowsCount.intValue(), "one templates row: " + storedTemplates);
        for (JsonNode builtin : templates.builtins()) {
            assertFalse(storedTemplates.contains(builtin.path("id").asText()),
                    "built-in rows are code-owned and must not be persisted: " + builtin.path("id").asText());
        }
        assertTrue(storedTemplates.contains(node.path("id").asText()), "user row persists: " + storedTemplates);
    }

    @Test
    void tamperedBuiltinRowIsStillRejected() throws Exception {
        login();
        JsonNode rows = objectMapper.readTree(instanceTemplates());
        for (JsonNode row : rows) {
            if (!isBuiltin(row)) {
                continue;
            }
            var tampered = objectMapper.createArrayNode();
            ObjectNode copy = ((ObjectNode) row).deepCopy();
            copy.put("bodySource", "{\"model\":\"forged\"}");
            tampered.add(copy);
            ResponseEntity<Map> refused = put("/api/v1/config/instance/api-request-templates",
                    Map.of("templates", objectMapper.writeValueAsString(tampered)));
            assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(), String.valueOf(refused.getBody()));
            assertEquals("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", refused.getBody().get("code"));
            assertTrue(String.valueOf(refused.getBody().get("detail")).contains("copy"),
                    "the refusal must tell the user to copy the built-in: " + refused.getBody());
            return;
        }
        throw new AssertionError("no built-in row found on the instance read face");
    }
}
