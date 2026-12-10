package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL and HTTP coverage for a concurrent workspace-create quota race.
 *
 * <p>The creation gate locks the owner {@code users} row before counting; two simultaneous
 * {@code POST /api/v1/workspaces} requests at a limit of one must therefore serialize into one
 * created workspace and one stable 409.</p>
 */
class WorkspaceQuotaConcurrentHttpTest extends AbstractIntegrationTest {

    private static final WireMockServer RUNTIME =
            new WireMockServer(wireMockConfig().dynamicPort());

    static {
        RUNTIME.start();
    }

    @DynamicPropertySource
    static void runtimeUrl(DynamicPropertyRegistry registry) {
        registry.add("cp.mcp.runtime-url", () -> "http://localhost:" + RUNTIME.port());
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserRepository users;

    @Autowired
    private JwtTokenProvider tokens;

    private UUID owner;
    private String token;

    @BeforeEach
    void fixture() throws Exception {
        RUNTIME.resetAll();
        RUNTIME.stubFor(post(urlEqualTo("/internal/v1/runtime/capabilities/direct-attach/probe"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"contractVersion\":\"v1\",\"backendKind\":\"windows-host\","
                                + "\"backendRevision\":\"builtin\",\"maturity\":\"stable\","
                                + "\"executionMode\":\"windows-host\",\"available\":true}")));
        RUNTIME.stubFor(post(urlEqualTo("/internal/v1/runtime/workspaces"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ok\"}")));

        clearQuota();
        String email = "workspace-quota-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "WorkspaceQuota"),
                AuthResponse.class);
        assertNotNull(registration.getBody());
        User user = users.findByEmail(email).orElseThrow();
        owner = user.getId();
        token = tokens.createAccessToken(owner.toString(), email, 0);
    }

    @Test
    void concurrentCreatesDoNotExceedTheWorkspaceCap() throws Exception {
        setQuota(1);
        long baseline = ownedWorkspaceCount(owner);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> first = pool.submit(
                    () -> createAfterGate(ready, start, "race-a"));
            Future<ResponseEntity<Map>> second = pool.submit(
                    () -> createAfterGate(ready, start, "race-b"));

            assertTrue(ready.await(10, TimeUnit.SECONDS),
                    "both HTTP workspace-create workers should reach the start gate");
            start.countDown();

            ResponseEntity<Map> firstResponse = first.get(30, TimeUnit.SECONDS);
            ResponseEntity<Map> secondResponse = second.get(30, TimeUnit.SECONDS);
            List<ResponseEntity<Map>> responses = List.of(firstResponse, secondResponse);

            long created = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.CREATED)
                    .count();
            long refused = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.CONFLICT)
                    .count();
            assertEquals(1, created, "exactly one concurrent create should be accepted");
            assertEquals(1, refused, "the other concurrent create should be quota-refused");

            ResponseEntity<Map> accepted = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.CREATED)
                    .findFirst().orElseThrow();
            assertNotNull(accepted.getBody());
            assertNotNull(accepted.getBody().get("id"));

            ResponseEntity<Map> rejected = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.CONFLICT)
                    .findFirst().orElseThrow();
            Map<?, ?> problem = rejected.getBody();
            assertNotNull(problem);
            assertEquals("PRINCIPAL_QUOTA_EXCEEDED", problem.get("code"));
            assertEquals(HttpStatus.CONFLICT.value(), problem.get("status"));
            assertTrue(String.valueOf(problem.get("detail")).contains("maxWorkspacesPerUser"),
                    "the problem detail should name the workspace quota key");

            assertEquals(baseline + 1, ownedWorkspaceCount(owner),
                    "the refusal must not persist a second owner binding");
        } finally {
            start.countDown();
            pool.shutdownNow();
            clearQuota();
        }
    }

    private ResponseEntity<Map> createAfterGate(
            CountDownLatch ready, CountDownLatch start, String suffix)
            throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("HTTP workspace-create start gate timed out");
        }
        Path hostPath = Files.createTempDirectory("ws-quota-race-" + suffix + "-");
        Map<String, Object> body = Map.of(
                "name", "ws-quota-race-" + suffix + "-" + UUID.randomUUID(),
                "storageMode", "direct_attach",
                "executionMode", "windows-host",
                "acknowledgeNoIsolation", true,
                "roots", List.of(Map.of("path", hostPath.toAbsolutePath().toString())));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url("/api/v1/workspaces"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private long ownedWorkspaceCount(UUID userId) {
        Long count = jdbc.queryForObject(
                "SELECT count(DISTINCT b.scope_id) FROM grant_preset_bindings b"
                        + " JOIN grant_presets r ON r.id = b.role_id"
                        + " JOIN workspaces w ON w.id = b.scope_id"
                        + " WHERE b.subject_type = 'user' AND b.subject_id = ?"
                        + " AND b.scope_type = 'workspace'"
                        + " AND r.name IN ('WS_OWNER','WS_EDITOR','WS_VIEWER')"
                        + " AND w.deleted_at IS NULL",
                Long.class, userId);
        return count == null ? 0 : count;
    }

    private void setQuota(long limit) {
        clearQuota();
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy',"
                        + " 'maxWorkspacesPerUser', ?, 'test', now(), now())",
                UUID.randomUUID(),
                Long.toString(limit));
    }

    private void clearQuota() {
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy'"
                + " AND config_key = 'maxWorkspacesPerUser'");
    }

    @AfterAll
    static void stopRuntime() {
        RUNTIME.stop();
    }
}
