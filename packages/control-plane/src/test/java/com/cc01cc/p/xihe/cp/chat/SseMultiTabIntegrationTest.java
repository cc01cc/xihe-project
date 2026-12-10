package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BL-306: the SSE registry must survive multiple connections of one user (two tabs) and must not
 * leak an entry when a tab reconnects with the same connection instance.
 */
class SseMultiTabIntegrationTest extends AbstractIntegrationTest {

    @Autowired private SseEmitterManager sseManager;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private com.cc01cc.p.xihe.cp.chat.repository.SessionRepository sessions;
    @Autowired private com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository principals;

    private String token;
    private String ownerId;
    private String workspaceId;
    private UUID sessionId;

    @BeforeEach
    void fixture() {
        AuthResponse owner = register("bl306-sse-owner");
        token = owner.getAccessToken();
        ownerId = owner.getUser().getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("BL306 sse ws", ownerId).getId().toString();

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(ownerId));
        principal.setName("BL306 sse agent");
        principal.setCreatedByUserId(ownerId);
        principal = principals.saveAndFlush(principal);

        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setWorkspaceId(workspaceId);
        session.setUserId(ownerId);
        session.setTitle("BL306 sse session");
        sessionId = sessions.saveAndFlush(session).getId();
    }

    @AfterEach
    void tearDown() {
        sseManager.complete(sessionId.toString());
    }

    private SseStream open(String connectionId) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(baseUrl + "/api/v1/events?sessionId="
                + sessionId + "&connectionId=" + connectionId).toURL().openConnection();
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.setRequestProperty("X-XH-SSE-Connection-Id", connectionId);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15_000);
        SseStream stream = new SseStream(connection);
        Thread.ofPlatform().start(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        stream.lines.add(line.substring(5).trim());
                    }
                }
            } catch (Exception ignored) {
                // stream closed by the test / replaced by reconnect
            }
        });
        waitUntil(stream.lines, payload -> payload.contains("\"type\":\"connected\""), 10_000,
                "the connected frame of connection " + connectionId);
        return stream;
    }

    @Test
    void sameUserTwoTabsCoexistAndClosingOneLeavesTheOtherAlive() throws Exception {
        SseStream firstTab = open("tab-a");
        SseStream secondTab = open("tab-b");
        assertEquals(2, sseManager.activeConnectionCount(sessionId.toString()),
                "a second tab must not kick the first one");

        sseManager.send(sessionId.toString(), "usage",
                Map.of("runId", "r1", "type", "usage"));
        // Both legs are hard assertions now: "two tabs coexist" means both really received r1.
        waitUntil(secondTab.lines, payload -> payload.contains("\"runId\":\"r1\""), 10_000,
                "tab B receiving r1");
        waitUntil(firstTab.lines, payload -> payload.contains("\"runId\":\"r1\""), 10_000,
                "tab A receiving r1");

        firstTab.close();
        // The closed tab is cleaned up when the next broadcast hits the dead connection; the
        // surviving tab must still receive the event. Server-side removal is asynchronous (a
        // blocked send only fails on the next write / heartbeat), so this test asserts delivery,
        // not an immediate count drop.
        sseManager.send(sessionId.toString(), "usage",
                Map.of("runId", "r2", "type", "usage"));
        waitUntil(secondTab.lines, payload -> payload.contains("\"runId\":\"r2\""), 10_000,
                "the surviving tab B receiving r2 after tab A closed");
        assertTrue(secondTab.lines.stream().anyMatch(payload -> payload.contains("\"runId\":\"r2\"")),
                "closing one tab must leave the other receiving events");
    }

    @Test
    void reconnectWithSameConnectionIdReplacesInsteadOfAccumulating() throws Exception {
        SseStream first = open("tab-fixed");
        waitForConnectionCount(1);
        first.close();

        SseStream latest = null;
        for (int attempt = 0; attempt < 3; attempt += 1) {
            latest = open("tab-fixed");
            waitForConnectionCount(1);
        }

        sseManager.send(sessionId.toString(), "usage",
                Map.of("runId", "after-reconnect", "type", "usage"));
        assertEquals(1, sseManager.activeConnectionCount(sessionId.toString()),
                "reconnects with the same connection instance must not leak entries");
        // task-269: a surviving entry that receives nothing would still satisfy the count check.
        waitUntil(latest.lines, payload -> payload.contains("\"runId\":\"after-reconnect\""), 10_000,
                "the reconnected tab receiving a post-reconnect event");
    }

    private void waitForConnectionCount(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (sseManager.activeConnectionCount(sessionId.toString()) == expected) {
                return;
            }
            Thread.sleep(50);
        }
        assertEquals(expected, sseManager.activeConnectionCount(sessionId.toString()));
    }

    /**
     * task-269: the timeout path MUST fail. The previous version fell out of the loop and returned
     * normally, so "wait until tab B received the event" silently passed when tab B received
     * nothing at all — the broadcast claim was never actually asserted (and the slower the machine,
     * the greener it looked). Any wait/poll/retry helper has to fail on its timeout path.
     */
    private static void waitUntil(List<String> lines, java.util.function.Predicate<String> condition,
                                  long timeoutMs, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (lines.stream().anyMatch(condition)) {
                return;
            }
            Thread.sleep(50);
        }
        org.junit.jupiter.api.Assertions.fail("timed out after " + timeoutMs + "ms waiting for " + what
                + "; frames received so far = " + lines);
    }

    private AuthResponse register(String label) {
        var response = restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new com.cc01cc.p.xihe.cp.auth.RegisterRequest(label.toLowerCase(java.util.Locale.ROOT)
                        .replaceAll("[^a-z0-9]", "") + "-" + UUID.randomUUID() + "@test.com",
                        com.cc01cc.p.xihe.cp.integration.TestDataFactory.PASSWORD, label),
                AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        return response.getBody();
    }

    private static final class SseStream {
        private final HttpURLConnection connection;
        private final List<String> lines = new CopyOnWriteArrayList<>();

        private SseStream(HttpURLConnection connection) {
            this.connection = connection;
        }

        private void close() {
            connection.disconnect();
        }
    }
}
