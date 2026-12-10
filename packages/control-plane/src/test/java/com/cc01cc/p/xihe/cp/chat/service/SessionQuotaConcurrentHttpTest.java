package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL and HTTP coverage for the active-session quota gate under concurrent creation.
 *
 * <p>The gate locks the owning user row before counting active sessions, so two simultaneous
 * {@code POST /api/v1/sessions} requests at a limit of one must serialize: exactly one request
 * creates a Session and the other returns the existing quota conflict. The assertion uses the
 * route's real status and problem body rather than assuming a service-layer exception status.</p>
 */
class SessionQuotaConcurrentHttpTest extends AbstractIntegrationTest {

    private static final String QUOTA_DOMAIN = "multiuser-policy";
    private static final String SESSION_QUOTA_KEY = "maxActiveSessionsPerUser";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProviderConnectionRepository providerConnections;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Test
    void concurrentSessionCreatesDoNotExceedTheActiveSessionCap() throws Exception {
        Fixture fixture = createFixture();
        long baseline = activeSessionCount(fixture.userId());
        setSessionQuota(1);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> first = pool.submit(
                    () -> createAfterGate(ready, start, fixture, "quota-race-a"));
            Future<ResponseEntity<Map>> second = pool.submit(
                    () -> createAfterGate(ready, start, fixture, "quota-race-b"));

            assertTrue(ready.await(10, TimeUnit.SECONDS),
                    "both HTTP session-create workers should reach the start gate");
            start.countDown();

            ResponseEntity<Map> firstResponse = first.get(30, TimeUnit.SECONDS);
            ResponseEntity<Map> secondResponse = second.get(30, TimeUnit.SECONDS);

            var responses = List.of(firstResponse, secondResponse);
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
                    .findFirst()
                    .orElseThrow();
            assertNotNull(accepted.getBody());
            assertNotNull(accepted.getBody().get("id"), "the accepted Session must have an id");

            ResponseEntity<Map> rejected = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.CONFLICT)
                    .findFirst()
                    .orElseThrow();
            Map<?, ?> problem = rejected.getBody();
            assertNotNull(problem);
            assertEquals("PRINCIPAL_QUOTA_EXCEEDED", problem.get("code"));
            assertEquals(HttpStatus.CONFLICT.value(), problem.get("status"));
            String detail = String.valueOf(problem.get("detail"));
            assertTrue(detail.contains(SESSION_QUOTA_KEY),
                    "the problem detail should identify the session quota key: " + detail);

            assertEquals(baseline + 1, activeSessionCount(fixture.userId()),
                    "the quota refusal must not persist a second active Session");
        } finally {
            start.countDown();
            pool.shutdownNow();
            clearSessionQuota();
        }
    }

    private ResponseEntity<Map> createAfterGate(
            CountDownLatch ready,
            CountDownLatch start,
            Fixture fixture,
            String title) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("HTTP session-create start gate timed out");
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(fixture.token());
        headers.set("X-Workspace-Id", fixture.workspaceId());
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of(
                "title", title,
                "modelProvider", fixture.modelProvider(),
                "modelName", fixture.modelName(),
                "providerConnectionId", fixture.providerConnectionId());
        return restClient.exchange(
                url("/api/v1/sessions"),
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                Map.class);
    }

    private Fixture createFixture() {
        String email = "session-quota-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "SessionQuota"),
                AuthResponse.class);
        assertNotNull(registration.getBody());
        assertNotNull(registration.getBody().getAccessToken());

        User user = userRepository.findByEmail(email).orElseThrow();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(user.getId());
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", user.getId().toString(),
                "session-quota-" + UUID.randomUUID());
        return new Fixture(user.getId(), workspace.getId().toString(),
                registration.getBody().getAccessToken(), connection.getProviderId(),
                "gpt-test", connection.getId().toString());
    }

    private long activeSessionCount(UUID userId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM sessions WHERE user_id = ? AND archived = false",
                Long.class, userId);
        return count == null ? 0 : count;
    }

    private void setSessionQuota(long limit) {
        clearSessionQuota();
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', ?, ?, ?, 'test', now(), now())",
                UUID.randomUUID(), QUOTA_DOMAIN, SESSION_QUOTA_KEY, Long.toString(limit));
    }

    private void clearSessionQuota() {
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                        + " AND domain = ? AND config_key = ?",
                QUOTA_DOMAIN, SESSION_QUOTA_KEY);
    }

    private record Fixture(UUID userId, String workspaceId, String token,
                           String modelProvider, String modelName, String providerConnectionId) {
    }
}
