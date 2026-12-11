package com.cc01cc.p.xihe.cp.chat;


import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.LoginRequest;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0528 wire-level assertions for the public Guidance surface (frozen:
 * spec/session/chat-run-operation.md §Run Guidance): idempotency replay status,
 * non-active run 409 with frozen code, snapshot ordering and cross-user isolation.
 */
class ChatRunGuidanceHttpIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private ChatRunRepository runs;

    @Autowired
    private ChatRunGuidanceService service;

    @Autowired
    private SessionRepository sessions;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;

    private String email;
    private final String password = TestDataFactory.PASSWORD;
    private String userId;
    private String workspaceId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        email = "guidance-http-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, password, "Guidance HTTP");
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        assertTrue(reg.getStatusCode().is2xxSuccessful());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId)).getId().toString();

        Session session = new Session(workspaceId, userId, "Guidance HTTP Session");
        session.setId(UUID.randomUUID());
        sessionId = sessions.save(session).getId().toString();
    }

    private String bearer() {
        ResponseEntity<AuthResponse> login = restClient.postForEntity(
                baseUrl + "/api/v1/auth/login", new LoginRequest(email, password), AuthResponse.class);
        return "Bearer " + login.getBody().getAccessToken();
    }

    private String bearerAsOtherUser() {
        String other = "guidance-other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(other, password, "Other"), AuthResponse.class);
        ResponseEntity<AuthResponse> login = restClient.postForEntity(
                baseUrl + "/api/v1/auth/login", new LoginRequest(other, password), AuthResponse.class);
        return "Bearer " + login.getBody().getAccessToken();
    }

    private String createRun(String status) {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "guidance-http-" + UUID.randomUUID(), "hash", "provider", "model", "workspace", status);
        return runs.save(run).getId().toString();
    }

    private HttpEntity<Map<String, Object>> entity(String token, Map<String, Object> body, String idemKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token.replace("Bearer ", ""));
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idemKey != null) {
            headers.set("Idempotency-Key", idemKey);
        }
        return new HttpEntity<>(body, headers);
    }

    @Test
    void submitReplayReturns200WhileFirstReturns201() {
        String runId = createRun("running");
        String token = bearer();
        String url = baseUrl + "/api/v1/chat/runs/" + runId + "/guidance";

        ResponseEntity<Map<String, Object>> first = restClient.exchange(url, HttpMethod.POST,
                entity(token, Map.of("content", "prefer the smaller change"), "idem-http-1"),
                new ParameterizedTypeReference<>() { });
        ResponseEntity<Map<String, Object>> replay = restClient.exchange(url, HttpMethod.POST,
                entity(token, Map.of("content", "prefer the smaller change"), "idem-http-1"),
                new ParameterizedTypeReference<>() { });

        assertEquals(201, first.getStatusCode().value());
        assertEquals("pending", first.getBody().get("status"));
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(first.getBody().get("id"), replay.getBody().get("id"), "replay must return original id");
    }

    @Test
    void submitOnNonActiveRunReturns409WithFrozenCode() {
        String runId = createRun("queued");
        // The shared TestRestClient does not throw on 4xx (AbstractIntegrationTest init):
        // assert on the response entity directly.
        ResponseEntity<String> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/guidance", HttpMethod.POST,
                entity(bearer(), Map.of("content", "hello"), "idem-409"), String.class);
        assertEquals(409, response.getStatusCode().value());
        assertTrue(response.getBody().contains("GUIDANCE_RUN_NOT_ACTIVE"));
    }

    /** PLAN-0543 D2/V4: knowing runId and key is not a capability; only the owner replays. */
    @Test
    void replayAsNonOwnerReturns403WithoutRecordMetadata() throws Exception {
        String runId = createRun("running");
        String content = "prefer the smaller change";
        ResponseEntity<Map<String, Object>> first = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/guidance", HttpMethod.POST,
                entity(bearer(), Map.of("content", content), "idem-owner-only"),
                new ParameterizedTypeReference<>() { });
        assertEquals(201, first.getStatusCode().value());
        String guidanceId = (String) first.getBody().get("id");

        ResponseEntity<String> foreign = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/guidance", HttpMethod.POST,
                entity(bearerAsOtherUser(), Map.of("content", content), "idem-owner-only"), String.class);

        assertEquals(403, foreign.getStatusCode().value());
        assertFalse(foreign.getBody().contains(guidanceId), "no record id may leak");
        assertFalse(foreign.getBody().contains(content), "no content may leak");
        for (String field : List.of("runId", "sessionId", "sequence", "createdAt")) {
            assertFalse(foreign.getBody().contains("\"" + field + "\""),
                    "no " + field + " metadata may leak");
        }
        JsonNode problem = new ObjectMapper().readTree(foreign.getBody());
        assertEquals(403, problem.path("status").asInt(),
                "the only status is the HTTP problem status, never the record status");
    }

    @Test
    void ownerReplayAfterConsumeReturns200WithStoredStatus() {
        String runId = createRun("streaming");
        String token = bearer();
        String url = baseUrl + "/api/v1/chat/runs/" + runId + "/guidance";
        ResponseEntity<Map<String, Object>> first = restClient.exchange(url, HttpMethod.POST,
                entity(token, Map.of("content", "once"), "idem-after-consume"),
                new ParameterizedTypeReference<>() { });
        String guidanceId = (String) first.getBody().get("id");
        service.consume(runId, guidanceId);

        ResponseEntity<Map<String, Object>> replay = restClient.exchange(url, HttpMethod.POST,
                entity(token, Map.of("content", "once"), "idem-after-consume"),
                new ParameterizedTypeReference<>() { });

        assertEquals(200, replay.getStatusCode().value());
        assertEquals(guidanceId, replay.getBody().get("id"));
        assertEquals("consumed", replay.getBody().get("status"),
                "replay returns the stored record instead of resurrecting pending");
    }

    /** PLAN-0543 T1.4: internal consume is the Agent's only ack surface. */
    @Test
    void internalConsumeAcknowledgesOnceReplaysAndRejectsExpired() {
        String runId = createRun("streaming");
        String submitUrl = baseUrl + "/api/v1/chat/runs/" + runId + "/guidance";

        ResponseEntity<Map<String, Object>> submitted = restClient.exchange(submitUrl, HttpMethod.POST,
                entity(bearer(), Map.of("content", "consume me"), "idem-internal-1"),
                new ParameterizedTypeReference<>() { });
        String guidanceId = (String) submitted.getBody().get("id");

        ResponseEntity<Map<String, Object>> consumed = internalConsume(runId, guidanceId);
        assertEquals(200, consumed.getStatusCode().value());
        assertEquals("consumed", consumed.getBody().get("status"));
        assertEquals(Boolean.TRUE, consumed.getBody().get("firstConsumption"));

        ResponseEntity<Map<String, Object>> replay = internalConsume(runId, guidanceId);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(Boolean.FALSE, replay.getBody().get("firstConsumption"));

        ResponseEntity<Map<String, Object>> pending = restClient.exchange(submitUrl, HttpMethod.POST,
                entity(bearer(), Map.of("content", "will expire"), "idem-internal-2"),
                new ParameterizedTypeReference<>() { });
        String pendingId = (String) pending.getBody().get("id");
        ChatRun run = runs.findById(UUID.fromString(runId)).orElseThrow();
        run.setStatus("succeeded");
        run.setTerminalAt(Instant.now());
        runs.save(run);
        service.settleTerminal(UUID.fromString(runId));

        ResponseEntity<String> expired = restClient.exchange(
                internalConsumeUrl(runId, pendingId), HttpMethod.POST, internalEntity(runId), String.class);
        // A terminal run revokes its Lease, so the consume route is no longer reachable at all:
        // the transport answers 401 before the guidance expiry branch can produce a 409.
        assertEquals(401, expired.getStatusCode().value(), expired.getBody());
    }

    @Test
    void internalConsumeOnMissingOrCrossRunGuidanceReturns404() {
        String runId = createRun("running");
        String otherRunId = createRun("running");
        ResponseEntity<Map<String, Object>> submitted = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/guidance", HttpMethod.POST,
                entity(bearer(), Map.of("content", "cross run"), "idem-internal-404"),
                new ParameterizedTypeReference<>() { });
        String guidanceId = (String) submitted.getBody().get("id");

        ResponseEntity<String> missing = restClient.exchange(
                internalConsumeUrl(runId, UUID.randomUUID().toString()), HttpMethod.POST,
                internalEntity(runId), String.class);
        assertEquals(404, missing.getStatusCode().value());
        assertTrue(missing.getBody().contains("GUIDANCE_RUN_NOT_FOUND"));

        ResponseEntity<String> crossRun = restClient.exchange(
                internalConsumeUrl(otherRunId, guidanceId), HttpMethod.POST,
                internalEntity(otherRunId), String.class);
        assertEquals(404, crossRun.getStatusCode().value());
        assertTrue(crossRun.getBody().contains("GUIDANCE_RUN_NOT_FOUND"));
        assertEquals(1, service.pendingForAgent(runId).size(), "the original row stays pending");
    }

    private String internalConsumeUrl(String runId, String guidanceId) {
        return baseUrl + "/internal/v1/chat/runs/" + runId + "/guidance/" + guidanceId + "/consume";
    }

    private ResponseEntity<Map<String, Object>> internalConsume(String runId, String guidanceId) {
        return restClient.exchange(internalConsumeUrl(runId, guidanceId), HttpMethod.POST,
                internalEntity(runId), new ParameterizedTypeReference<>() { });
    }

    private HttpEntity<Void> internalEntity(String runId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-xh-run-lease", leaseForRun(runId));
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(headers);
    }

    /**
     * Guidance consume is a run-scoped business surface (`cap:internal_service` via a Lease),
     * not the Agent service credential's narrow config endpoint.
     */
    private String leaseForRun(String runId) {
        var run = runs.findById(UUID.fromString(runId)).orElseThrow();
        return runTokens.issue(run.getId(), UUID.fromString(run.getSessionId()),
                UUID.fromString(run.getWorkspaceId()), run.getAgentPrincipalId(),
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    @Test
    void snapshotOrdersBySequenceAndIsolatesForeignUser() {
        String runId = createRun("running");
        String token = bearer();
        String url = baseUrl + "/api/v1/chat/runs/" + runId + "/guidance";
        restClient.exchange(url, HttpMethod.POST, entity(token, Map.of("content", "one"), "idem-s1"),
                new ParameterizedTypeReference<Map<String, Object>>() { });
        restClient.exchange(url, HttpMethod.POST, entity(token, Map.of("content", "two"), "idem-s2"),
                new ParameterizedTypeReference<Map<String, Object>>() { });

        ResponseEntity<Map<String, Object>> mine = restClient.exchange(url, HttpMethod.GET,
                entity(token, null, null), new ParameterizedTypeReference<>() { });
        assertEquals(200, mine.getStatusCode().value());
        List<Map<String, Object>> items = castItems(mine.getBody().get("items"));
        assertEquals(2, items.size());
        assertEquals(1, items.get(0).get("sequence"));
        assertEquals(2, items.get(1).get("sequence"));
        assertEquals("user", items.get(0).get("sourceKind"));
        assertEquals("one", items.get(0).get("content"));

        ResponseEntity<String> foreign = restClient.exchange(url, HttpMethod.GET,
                entity(bearerAsOtherUser(), null, null), String.class);
        assertEquals(403, foreign.getStatusCode().value(),
                "another user must not read this run's guidance");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castItems(Object raw) {
        return (List<Map<String, Object>>) raw;
    }
}
