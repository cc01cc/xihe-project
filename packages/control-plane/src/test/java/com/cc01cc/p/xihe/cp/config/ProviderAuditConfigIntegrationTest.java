package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1821: providerAudit is a declared, layered agent-config key whose frozen
 * Session value and Agent effective view agree.
 */
class ProviderAuditConfigIntegrationTest extends AbstractIntegrationTest {

    private static final String DOMAIN = "agent-config";
    private static final String KEY = "providerAudit";
    private static final String SERVICE_TOKEN = "dev-token-not-secure";

    @Autowired
    private ConfigService configService;

    @Autowired
    private ConfigKeyRegistry registry;

    @Autowired
    private SessionConfigSnapshotService snapshots;

    @Autowired
    private ConfigAuditRepository audits;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    private UUID user;
    private UUID workspace;

    @BeforeEach
    void clearProviderAuditRows() {
        jdbc.update("DELETE FROM config_audit WHERE domain = ? AND config_key = ?", DOMAIN, KEY);
        jdbc.update("DELETE FROM config WHERE domain = ? AND config_key = ?", DOMAIN, KEY);
        ResponseEntity<Map> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                Map.of("email", "provider-audit-" + System.nanoTime() + "@test.com",
                        "password", TestDataFactory.PASSWORD, "name", "Provider Audit"),
                Map.class);
        assertEquals(HttpStatus.CREATED, registration.getStatusCode());
        user = UUID.fromString(jwtTokenProvider.getUserIdFromToken(
                (String) registration.getBody().get("accessToken")));
        workspace = workspaceFixture
                .createOwnedWorkspace("Provider audit " + System.nanoTime(), user.toString())
                .getId();
    }

    @Test
    void declarationIsClosedAndDefaultsToTheAuditPreservingTier() {
        ConfigKeyRegistry.KeyDecl declaration = registry.declaration(DOMAIN, KEY);
        assertNotNull(declaration);
        assertEquals("enum", declaration.type());
        assertEquals("full", declaration.defaultValue().asText());
        assertEquals(List.of("full", "metadata", "off"), declaration.constraint().enumValues());
        assertEquals("reject", declaration.constraint().mode());
        assertTrue(declaration.layers().containsAll(
                Set.of("instance", "user", "workspace", "workspace-default")));
        assertTrue(declaration.lockable());
        assertFalse(declaration.explicitOnly());

        assertEquals("full", configService.resolve(DOMAIN, KEY, null, null));
        assertEquals("full", configService.effective(DOMAIN, null, null).entries().get(KEY));
        assertSnapshot("full", "default");
    }

    @Test
    void instanceValueReachesSnapshotEffectiveAndAgentWire() {
        configService.putLayer("instance", DOMAIN, Map.of(KEY, "metadata"),
                "task-1821-instance", null, null);

        assertProjection("metadata", "instance");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(SERVICE_TOKEN);
        ResponseEntity<Map> response = restClient.exchange(
                url("/internal/v1/config/effective/" + DOMAIN),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<?, ?> entries = (Map<?, ?>) response.getBody().get("entries");
        assertEquals("metadata", entries.get(KEY));
    }

    @Test
    void userValueReachesSnapshotAndEffectiveView() {
        configService.putLayer("user", DOMAIN, Map.of(KEY, "off"),
                "task-1821-user", user, null);

        assertProjection("off", "user");
    }

    @Test
    void workspaceDefaultValueReachesSnapshotAndEffectiveView() {
        configService.putLayer("workspace-default", DOMAIN, Map.of(KEY, "metadata"),
                "task-1821-workspace-default", null, null);

        assertProjection("metadata", "workspace-default");
    }

    @Test
    void workspaceValueReachesSnapshotAndEffectiveView() {
        configService.putLayer("workspace", DOMAIN, Map.of(KEY, "off"),
                "task-1821-workspace", null, workspace);

        assertProjection("off", "workspace");
    }

    @Test
    void invalidTierIsRejectedAndAuditContainsOnlyTheTierToken() {
        assertThrows(IllegalArgumentException.class, () -> configService.putLayer(
                "user", DOMAIN, Map.of(KEY, "verbose"), "task-1821-invalid", user, null));
        assertEquals("full", configService.resolve(DOMAIN, KEY, user, workspace));

        configService.putLayer("user", DOMAIN, Map.of(KEY, "metadata"),
                "task-1821-audit", user, null);
        ConfigAuditEntity audit = audits.findAll().stream()
                .filter(row -> "task-1821-audit".equals(row.getChangedBy()))
                .findFirst()
                .orElseThrow();
        assertEquals(DOMAIN, audit.getDomain());
        assertEquals(KEY, audit.getConfigKey());
        assertEquals("metadata", audit.getNewValue());
        assertFalse(audit.getNewValue().contains("body"));
    }

    private void assertProjection(String expected, String source) {
        assertEquals(expected, configService.resolve(DOMAIN, KEY, user, workspace));
        assertEquals(expected, configService.effective(DOMAIN, user, workspace).entries().get(KEY));
        assertSnapshot(expected, source);
    }

    private void assertSnapshot(String expected, String source) {
        JsonNode snapshot = snapshots.compute(user.toString(), workspace.toString());
        JsonNode entry = snapshot.path("values").path(DOMAIN + "." + KEY);
        assertEquals(expected, entry.path("v").asText());
        assertEquals(source, entry.path("src").asText());
        assertFalse(entry.path("clamped").asBoolean());
    }
}
