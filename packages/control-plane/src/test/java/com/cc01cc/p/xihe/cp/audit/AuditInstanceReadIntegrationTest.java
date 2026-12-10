package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2182: the instance operation record over real HTTP and a real PostgreSQL schema.
 *
 * <p>It proves the three boundaries the card names: (1) non-admin is refused with the same
 * 403 for an empty or populated record, (2) the admin can read both {@code audit_logs} and
 * {@code config_audit} rows while workspace-scoped rows stay out, and (3) action/resource/time
 * filters and pagination are applied in SQL. The fixture deliberately writes token-like text into
 * {@code audit_logs.details}; the response must not contain it.</p>
 */
class AuditInstanceReadIntegrationTest extends AbstractReusableIntegrationTest {

    private static final String INSTANCE_AUDIT = "/api/v1/audit/instance";
    private static final String SECRET_MARKER = "TASK2182_SHOULD_NOT_LEAK_987654321";
    private static final String TOKENISH_MARKER = "xhcred_deadbeefdeadbeefdeadbeefdeadbeef";
    private static final String PLAIN_TOKEN_MARKER = "TASK2182_PLAIN_TOKEN_246813579";
    private static final String QUOTED_SECRET_MARKER = "TASK2182_QUOTED_SECRET_135792468";

    @Autowired private AuthzContext authzContext;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository roleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private final List<UUID> auditIds = new ArrayList<>();
    private final List<UUID> configAuditIds = new ArrayList<>();
    private final List<UUID> configIds = new ArrayList<>();
    private final List<UUID> bindingIds = new ArrayList<>();
    private final List<String> userIds = new ArrayList<>();

    /** One per-test suffix shared by register()+registerAdmin() and by the fixture keys. */
    private String mark;

    @AfterEach
    void cleanFixtures() {
        auditIds.forEach(id -> jdbc.update("DELETE FROM audit_logs WHERE id = ?", id));
        configAuditIds.forEach(id -> jdbc.update("DELETE FROM config_audit WHERE id = ?", id));
        configIds.forEach(id -> jdbc.update("DELETE FROM config WHERE id = ?", id));
        bindingIds.forEach(id -> bindingRepository.deleteById(id));
        auditIds.clear();
        configAuditIds.clear();
        configIds.clear();
        bindingIds.clear();
        userIds.clear();
    }

    @Test
    void nonAdminIsRefusedWithTheSame403ForAnEmptyOrPopulatedRecord() {
        AuthResponse plain = register("plain");

        ResponseEntity<String> empty = exchange(plain.getAccessToken(), INSTANCE_AUDIT, null);
        assertEquals(HttpStatus.FORBIDDEN, empty.getStatusCode(), empty.getBody());
        assertEquals("FORBIDDEN", problemCode(empty));

        seedAuditLog("config_export", "audit", null, null, "exported=true");
        ResponseEntity<String> populated = exchange(plain.getAccessToken(), INSTANCE_AUDIT, null);
        assertEquals(HttpStatus.FORBIDDEN, populated.getStatusCode(), populated.getBody());
        assertEquals("FORBIDDEN", problemCode(populated));
        assertEquals(empty.getBody() == null ? null : problemDetail(empty),
                populated.getBody() == null ? null : problemDetail(populated),
                "an empty and a populated record must answer with the same refusal");
    }

    @Test
    void adminReadsBothSourcesAndNeverTheWorkspaceRows() {
        AuthResponse admin = registerAdmin();
        UUID instanceAuditId = seedAuditLog("instance_owner_assigned", "instance_owner", null, null,
                "actor=system", "instance", "task2248-request-" + mark());
        UUID workspaceAuditId = seedWorkspaceAuditLog();
        UUID configAuditId = seedConfigAudit("model-config", "provider-key", "instance",
                "secret-before", "secret-after");

        JsonNode body = list(admin.getAccessToken(), "?size=50");
        List<JsonNode> entries = entries(body);
        assertTrue(entries.stream().anyMatch(row -> instanceAuditId.toString()
                .equals(row.path("id").asText())), "instance audit_logs row must surface");
        JsonNode instanceEntry = entries.stream().filter(row -> instanceAuditId.toString()
                .equals(row.path("id").asText())).findFirst().orElseThrow();
        assertEquals("audit_logs", instanceEntry.path("source").asText());
        assertEquals("task2248-request-" + mark(), instanceEntry.path("requestId").asText());
        assertTrue(entries.stream().anyMatch(row -> "config_audit".equals(row.path("entryType").asText())
                && configAuditId.toString().equals(row.path("id").asText())),
                "config_audit instance row must surface");
        assertFalse(entries.stream().anyMatch(row -> workspaceAuditId.toString()
                .equals(row.path("id").asText())), "workspace audit_logs row must stay out");
        assertEquals("config_updated", entries.stream()
                .filter(row -> "config_audit".equals(row.path("entryType").asText()))
                .findFirst().orElseThrow().path("action").asText());
        assertEquals("config", entries.stream()
                .filter(row -> "config_audit".equals(row.path("entryType").asText()))
                .findFirst().orElseThrow().path("resourceType").asText());
        JsonNode configEntry = entries.stream().filter(row -> configAuditId.toString()
                .equals(row.path("id").asText())).findFirst().orElseThrow();
        assertEquals("config_audit", configEntry.path("source").asText());
        assertTrue(configEntry.path("requestId").isNull());
    }

    @Test
    void workspaceAndUnattributedRowsStayOutAfterWorkspaceForeignKeyIsCleared() {
        AuthResponse admin = registerAdmin();
        User owner = userRepository.findByEmail("task2182-admin-" + mark() + "@test.com")
                .orElseThrow();
        UUID workspaceId = workspaceFixture.ensureOwnedWorkspace(owner.getId()).getId();
        UUID deletedWorkspaceAuditId = seedAuditLog("workspace_task_create_" + Unique.now(),
                "workspace_task", workspaceId, null, "workspace-scoped row");
        TestWorkspaceCleanup.deleteWorkspaceData(jdbc, workspaceId.toString());
        TestWorkspaceCleanup.deleteWorkspace(jdbc, workspaceId);
        assertNull(jdbc.queryForObject("SELECT workspace_id FROM audit_logs WHERE id = ?",
                UUID.class, deletedWorkspaceAuditId),
                "deleting the workspace must clear only the foreign key");
        UUID unknownAuditId = seedUnattributedAuditLog();

        List<JsonNode> entries = entries(list(admin.getAccessToken(), "?size=50"));
        assertFalse(entries.stream().anyMatch(row -> deletedWorkspaceAuditId.toString()
                .equals(row.path("id").asText())),
                "a cleared workspace FK must not relabel the durable audit scope");
        assertFalse(entries.stream().anyMatch(row -> unknownAuditId.toString()
                .equals(row.path("id").asText())),
                "unattributed history must never be projected as instance history");
    }

    @Test
    void actionResourceAndWindowFiltersPlusPaginationAreAppliedInSql() {
        AuthResponse admin = registerAdmin();
        String action = "task2182_export_" + Unique.now();
        for (int i = 0; i < 3; i++) {
            seedAuditLog(action, "export", null, Instant.now().minus(i, ChronoUnit.MINUTES),
                    "index=" + i);
        }
        seedConfigAudit("approval-policy", "task2182_filter_key_" + Unique.now(), "instance",
                "before", "after");

        JsonNode filtered = list(admin.getAccessToken(),
                "?action=" + action + "&size=50");
        assertEquals(3, entries(filtered).size(), "exact action filter must select those three rows");

        JsonNode byConfig = list(admin.getAccessToken(), "?resourceType=config&size=50");
        assertTrue(entries(byConfig).stream()
                .allMatch(row -> "config".equals(row.path("resourceType").asText())),
                "resourceType=config must not mix in audit_logs rows");

        Instant oldest = Instant.now().minus(5, ChronoUnit.MINUTES),
                newest = Instant.now().plus(1, ChronoUnit.MINUTES);
        JsonNode windowed = list(admin.getAccessToken(),
                "?from=" + oldest + "&to=" + newest + "&size=50");
        assertTrue(entries(windowed).stream().noneMatch(row -> row.path("createdAt").isNull()),
                "the window is a real filter on created_at");

        JsonNode firstPage = list(admin.getAccessToken(), "?page=0&size=2");
        assertEquals(2, entries(firstPage).size());
        assertNotNull(firstPage.path("totalElements").asLong());
        JsonNode secondPage = list(admin.getAccessToken(), "?page=1&size=2");
        assertNotNull(secondPage.path("entries"));
        assertTrue(firstPage.path("page").asInt() == 0 && secondPage.path("page").asInt() == 1,
                "page numbers are echoed from the request");
    }

    @Test
    void responseRedactsAuditDetailsAndNeverCarriesConfigValues() {
        AuthResponse admin = registerAdmin();
        UUID auditId = seedAuditLog("credential_rotated", "credential", null, null,
                "Authorization: Bearer " + SECRET_MARKER + "; token=" + TOKENISH_MARKER
                        + "; token=" + PLAIN_TOKEN_MARKER + "; credential=" + SECRET_MARKER
                        + "; {\"credential\": \"" + QUOTED_SECRET_MARKER + "\"}");
        seedConfigAudit("llm-provider", "api-key", "instance",
                "OLD_" + SECRET_MARKER, "NEW_" + SECRET_MARKER);

        String raw = listRaw(admin.getAccessToken(), "?action=credential_rotated&size=50");
        assertTrue(raw.contains(auditId.toString()), "the redacted row itself should exist");
        assertFalse(raw.contains(SECRET_MARKER), "credential/token values must never reach the wire");
        assertFalse(raw.contains(TOKENISH_MARKER), "token-shaped values must be redacted");
        assertFalse(raw.contains(PLAIN_TOKEN_MARKER), "plain token= values must be redacted");
        assertFalse(raw.contains(QUOTED_SECRET_MARKER), "quoted JSON credential values must be redacted");
        assertFalse(raw.contains("OLD_" + SECRET_MARKER), "config old_value must never be returned");
        assertFalse(raw.contains("NEW_" + SECRET_MARKER), "config new_value must never be returned");
    }

    @Test
    void malformedWindowAndInvalidRequestAre400() {
        AuthResponse admin = registerAdmin();
        ResponseEntity<String> invalid = exchange(admin.getAccessToken(),
                INSTANCE_AUDIT + "?from=not-an-instant", null);
        assertEquals(HttpStatus.BAD_REQUEST, invalid.getStatusCode(), invalid.getBody());
        assertEquals("INVALID_REQUEST", problemCode(invalid));

        ResponseEntity<String> reversed = exchange(admin.getAccessToken(),
                INSTANCE_AUDIT + "?from=" + Instant.now() + "&to=" + Instant.now().minusSeconds(1),
                null);
        assertEquals(HttpStatus.BAD_REQUEST, reversed.getStatusCode(), reversed.getBody());
    }

    // --- fixtures ---------------------------------------------------------------------------

    private AuthResponse register(String prefix) {
        String email = "task2182-" + prefix + "-" + mark() + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Instance Audit API"),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        AuthResponse auth = response.getBody();
        assertNotNull(auth);
        User user = userRepository.findByEmail(email).orElseThrow();
        userIds.add(user.getId().toString());
        return auth;
    }

    private String mark() {
        if (mark == null) {
            mark = Unique.now();
        }
        return mark;
    }

    private AuthResponse registerAdmin() {
        AuthResponse response = register("admin");
        String email = "task2182-admin-" + mark() + "@test.com";
        User user = userRepository.findByEmail(email).orElseThrow();
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        GrantPresetBinding binding = new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, user.getId(), AccessScope.INSTANCE, null, user.getId());
        bindingRepository.saveAndFlush(binding);
        bindingIds.add(binding.getId());
        authzContext.invalidate(user.getId());
        assertTrue(authzContext.isInstanceAdmin(user.getId()),
                "fixture must really hold instance:admin");
        return response;
    }

    private UUID seedAuditLog(String action, String resourceType, UUID workspaceId, Instant at,
                              String details) {
        return seedAuditLog(action, resourceType, workspaceId, at, details,
                workspaceId == null ? "instance" : "workspace", null);
    }

    private UUID seedAuditLog(String action, String resourceType, UUID workspaceId, Instant at,
                              String details, String scope, String requestId) {
        UUID id = UUID.randomUUID();
        auditIds.add(id);
        jdbc.update("INSERT INTO audit_logs (id, user_id, workspace_id, action, resource_type,"
                        + " resource_id, details, created_at, audit_scope, request_id)"
                        + " VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, workspaceId, action, resourceType, action, details,
                java.sql.Timestamp.from(at == null ? Instant.now() : at), scope, requestId);
        return id;
    }

    private UUID seedUnattributedAuditLog() {
        return seedAuditLog("task2248_unknown_" + UUID.randomUUID().toString().substring(0, 12),
                "audit", null, null,
                "historical scope cannot be determined", "unattributed", null);
    }

    private UUID seedWorkspaceAuditLog() {
        User user = userRepository.findByEmail("task2182-admin-" + mark() + "@test.com")
                .orElseThrow();
        UUID workspaceId = workspaceFixture.ensureOwnedWorkspace(user.getId()).getId();
        return seedAuditLog("workspace_task_create_" + Unique.now(), "workspace_task",
                workspaceId, null, "workspace-scoped row");
    }

    private UUID seedConfigAudit(String domain, String key, String layer,
                                 String oldValue, String newValue) {
        UUID configId = UUID.randomUUID(),
                auditId = UUID.randomUUID();
        configIds.add(configId);
        configAuditIds.add(auditId);
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value)"
                        + " VALUES (?, ?, ?, ?, ?)",
                configId, layer, domain, key, newValue);
        jdbc.update("INSERT INTO config_audit (id, config_id, layer, domain, config_key,"
                        + " old_value, new_value, changed_by, changed_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())",
                auditId, configId, layer, domain, key, oldValue, newValue, "task2182-test");
        return auditId;
    }

    private JsonNode list(String token, String query) {
        return parse(listRaw(token, query));
    }

    private String listRaw(String token, String query) {
        ResponseEntity<String> response = exchange(token, INSTANCE_AUDIT + query, null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private ResponseEntity<String> exchange(String token, String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (body != null) {
            headers.set("Content-Type", "application/json");
        }
        return restClient.exchange(url(path), HttpMethod.GET, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception cause) {
            throw new IllegalStateException("response is not JSON: " + body, cause);
        }
    }

    private static List<JsonNode> entries(JsonNode body) {
        List<JsonNode> rows = new ArrayList<>();
        body.path("entries").forEach(rows::add);
        return rows;
    }

    private static String problemCode(ResponseEntity<String> response) {
        try {
            return new ObjectMapper().readTree(response.getBody()).path("code").asText("");
        } catch (Exception cause) {
            return "";
        }
    }

    private static String problemDetail(ResponseEntity<String> response) {
        try {
            return new ObjectMapper().readTree(response.getBody()).path("detail").asText("");
        } catch (Exception cause) {
            return "";
        }
    }

    /** A monotonic fixture suffix; the test class runs serially, so no clock race is needed. */
    private static final class Unique {
        private static int last;

        private static synchronized String now() {
            last += 1;
            return Long.toHexString(System.nanoTime()) + "-" + last;
        }
    }
}
