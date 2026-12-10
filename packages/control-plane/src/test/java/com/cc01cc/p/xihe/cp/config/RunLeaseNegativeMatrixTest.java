package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2281 negative matrix: a run Lease is not an internal master key, and the
 * Runtime service credential is only a transport identity for its whitelist.
 */
class RunLeaseNegativeMatrixTest extends AbstractH2Test {

    private static final String SERVICE_TOKEN = "test-runtime-service-token";

    @Autowired private AgentRunTokenService leases;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private JdbcTemplate jdbc;

    private UUID sessionId;
    private UUID runId;
    private String lease;

    @AfterEach
    void cleanup() {
        if (runId != null) {
            jdbc.update("delete from agent_run_tokens where run_id = ?", runId);
            jdbc.update("delete from chat_runs where id = ?", runId);
        }
        if (sessionId != null) {
            jdbc.update("delete from sessions where id = ?", sessionId);
        }
    }

    private void seedRun() {
        sessionId = UUID.randomUUID();
        runId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        Session session = new Session(workspaceId.toString(), userId.toString(), "lease matrix");
        session.setId(sessionId);
        session.setConfigSnapshot(new ObjectMapper().createObjectNode());
        sessions.saveAndFlush(session);
        ChatRun run = new ChatRun(runId.toString(), sessionId.toString(), userId.toString(),
                workspaceId.toString(), "idem-" + runId, "0".repeat(64), "openai",
                "gpt-test", "none", "running");
        chatRuns.saveAndFlush(run);
        lease = leases.issue(runId, sessionId, workspaceId, null,
                AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    private ResponseEntity<Map> call(String method, String path, String bearer) {
        return call(method, path, bearer, Map.of());
    }

    private ResponseEntity<Map> call(String method, String path, String bearer,
                                     Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return restClient.exchange(url(path), HttpMethod.valueOf(method),
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> callWithLease(String method, String path, String lease) {
        return callWithLease(method, path, lease, Map.of());
    }

    private ResponseEntity<Map> callWithLease(String method, String path, String lease,
                                              Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-xh-run-lease", lease);
        return restClient.exchange(url(path), HttpMethod.valueOf(method),
                new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void runLeaseIsRejectedOnAdminChatPolicyAndCredentialFaces() {
        seedRun();

        assertScopeDenied(callWithLease("GET", "/api/v1/users", lease));
        assertScopeDenied(callWithLease("GET", "/api/v1/chat/runs/" + runId, lease));
        assertScopeDenied(callWithLease("GET", "/api/v1/policy", lease));
        assertScopeDenied(callWithLease("GET", "/api/v1/credentials", lease));
    }

    @Test
    void runLeaseIsRejectedOnRuntimeInfrastructureAndCredentialRotation() {
        seedRun();

        assertScopeDenied(callWithLease("POST", "/internal/v1/runtime/heartbeat", lease,
                Map.of("deviceId", "lease-matrix", "status", "READY")));
        assertScopeDenied(callWithLease("GET", "/internal/v1/credentials/rotation/status", lease));
    }

    @Test
    void runLeaseOnUnknownInternalPathIsScopeDenied() {
        seedRun();

        assertScopeDenied(callWithLease("GET", "/internal/v1/audit/entries", lease));
        assertScopeDenied(callWithLease("GET", "/internal/v1/not-a-run-surface", lease));
    }

    @Test
    void runLeaseCannotDeclareAnotherRunOrWorkspaceInTheQuery() {
        seedRun();

        assertScopeDenied(callWithLease("GET",
                "/internal/v1/attachments/" + UUID.randomUUID()
                        + "/content?runId=" + UUID.randomUUID(), lease));
        assertScopeDenied(callWithLease("GET",
                "/internal/v1/context/" + sessionId + "/snapshot?runId=" + UUID.randomUUID(),
                lease));
        assertScopeDenied(callWithLease("GET",
                "/internal/v1/context/" + sessionId + "/snapshot?workspaceId=" + UUID.randomUUID(),
                lease));
    }

    @Test
    void runLeaseReachesOnlyItsOwnRunScopedSurface() {
        seedRun();

        assertEquals(HttpStatus.OK.value(),
                callWithLease("GET", "/internal/v1/chat/runs/" + runId + "/approval/waiting", lease)
                        .getStatusCode().value());

        ResponseEntity<Map> foreign = callWithLease("GET",
                "/internal/v1/chat/runs/" + UUID.randomUUID() + "/approval/waiting", lease);
        assertEquals(HttpStatus.FORBIDDEN.value(), foreign.getStatusCode().value());
        assertTrue(String.valueOf(foreign.getBody()).contains("RUN_LEASE_SCOPE_DENIED"));
    }

    @Test
    void leaseInAuthorizationIsNotAccepted() {
        seedRun();

        ResponseEntity<Map> response = call("GET",
                "/internal/v1/chat/runs/" + runId + "/approval/waiting", lease);

        assertEquals(HttpStatus.UNAUTHORIZED.value(), response.getStatusCode().value());
        assertTrue(String.valueOf(response.getBody()).contains("RUN_LEASE_MISSING"));
    }

    @Test
    void conflictingLeaseHeadersAreRejected() {
        seedRun();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-xh-run-lease", lease);
        headers.setBearerAuth("xhlease.v1.other.signature");
        ResponseEntity<Map> response = restClient.exchange(
                url("/internal/v1/chat/runs/" + runId + "/approval/waiting"),
                HttpMethod.GET, new HttpEntity<>(Map.of(), headers), Map.class);

        assertEquals(HttpStatus.UNAUTHORIZED.value(), response.getStatusCode().value());
        assertTrue(String.valueOf(response.getBody()).contains("RUN_LEASE_INVALID"));
    }

    @Test
    void llmDispatchBodyCannotNameAnotherRun() {
        seedRun();

        ResponseEntity<Map> response = callWithLease("POST", "/internal/v1/llm/dispatch", lease,
                Map.of(
                        "runId", UUID.randomUUID().toString(),
                        "apiTypeId", "openai",
                        "apiTypeVersion", 1,
                        "connectionRevision", 1,
                        "bodyBase64", ""));

        assertEquals(HttpStatus.FORBIDDEN.value(), response.getStatusCode().value());
    }

    @Test
    void providerLeaseBodyCannotNameAnotherRun() {
        seedRun();

        ResponseEntity<Map> response = callWithLease("POST",
                "/internal/v1/provider-leases/redeem", lease,
                Map.of(
                        "lease", "provider-credential-lease",
                        "runId", UUID.randomUUID().toString(),
                        "providerConnectionId", "conn",
                        "providerId", "openai",
                        "model", "gpt-test",
                        "connectionRevision", 1));

        assertEquals(HttpStatus.FORBIDDEN.value(), response.getStatusCode().value());
    }

    @Test
    void serviceTokenReachesOnlyItsWhitelistAndNeverRotation() {
        assertEquals(HttpStatus.OK.value(),
                call("POST", "/internal/v1/runtime/heartbeat", SERVICE_TOKEN,
                        Map.of("deviceId", "lease-matrix", "status", "READY"))
                        .getStatusCode().value());
        assertEquals(HttpStatus.FORBIDDEN.value(),
                call("GET", "/internal/v1/credentials/rotation/status", SERVICE_TOKEN)
                        .getStatusCode().value());
        assertEquals(HttpStatus.FORBIDDEN.value(),
                call("GET", "/internal/v1/context/" + UUID.randomUUID() + "/snapshot", SERVICE_TOKEN)
                        .getStatusCode().value());
        assertEquals(HttpStatus.FORBIDDEN.value(),
                call("GET", "/api/v1/users", SERVICE_TOKEN).getStatusCode().value());
    }

    private static void assertScopeDenied(ResponseEntity<Map> response) {
        assertEquals(HttpStatus.FORBIDDEN.value(), response.getStatusCode().value());
        assertTrue(String.valueOf(response.getBody()).contains("RUN_LEASE_SCOPE_DENIED"));
    }
}
