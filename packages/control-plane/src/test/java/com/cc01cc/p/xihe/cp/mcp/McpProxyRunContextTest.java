package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP face must take its identity from the run credential, not from the request:
 * a token scoped to one workspace plus a different {@code X-Workspace-Id} is a 403.
 *
 * <p>These run against the live servlet stack (random port), so {@code InternalTokenFilter} and
 * {@code McpProxyController.authorize()} are the real ones. The guard runs before any workspace or
 * session lookup, which is why a chat_runs row is the only fixture needed for the refusal cases.</p>
 */
class McpProxyRunContextTest extends AbstractH2Test {

    @Autowired
    private AgentRunTokenService runTokens;

    @Autowired
    private ChatRunRepository chatRuns;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private String runToken;
    private UUID workspaceId;
    private UUID sessionId;

    @BeforeEach
    void seedRunCredential() {
        UUID runId = UUID.randomUUID();
        sessionId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        // Committed on purpose: the request is served on a different thread, which cannot see a
        // test-managed transaction.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            entityManager.createNativeQuery(
                    "create table if not exists agent_run_tokens ("
                            + " id uuid primary key, run_id uuid not null unique,"
                            + " session_id uuid not null, workspace_id uuid, agent_principal_id uuid,"
                            + " token_hash char(64) not null unique, issued_at timestamp not null,"
                            + " expires_at timestamp not null, revoked_at timestamp,"
                            + " issued_by varchar(64) not null)")
                    .executeUpdate();
            chatRuns.save(new ChatRun(runId.toString(), sessionId.toString(), userId.toString(),
                    workspaceId.toString(), "idem-" + runId, "0".repeat(64), "openai",
                    "gpt-test", "none", "running"));
        });
        runToken = runTokens.issue(runId, sessionId, workspaceId, null, null).token();
    }

    /** A lease for one workspace plus a foreign X-Workspace-Id => 403 RUN_LEASE_SCOPE_DENIED at the Lease gate. */
    @Test
    void declaringAnotherWorkspaceIsRefused() {
        ResponseEntity<String> response = callMcpWithLease(runToken,
                UUID.randomUUID().toString(), null);

        assertEquals(403, response.getStatusCode().value());
        assertTrue(response.getBody() != null && response.getBody().contains("RUN_LEASE_SCOPE_DENIED"),
                "body was: " + response.getBody());
    }

    /** ② lease + X-Session-Id: <another session> => 403 at the Lease gate. */
    @Test
    void declaringAnotherSessionIsRefused() {
        ResponseEntity<String> response = callMcpWithLease(runToken, null,
                UUID.randomUUID().toString());

        assertEquals(403, response.getStatusCode().value());
        assertTrue(response.getBody() != null && response.getBody().contains("RUN_LEASE_SCOPE_DENIED"),
                "body was: " + response.getBody());
    }

    /** ③ no declaration => the guard is not a blanket reject: it proceeds with the token's context. */
    @Test
    void undeclaredWorkspaceFallsThroughToTheTokenContext() {
        ResponseEntity<String> response = callMcpWithLease(runToken, null, null);

        assertFalse(response.getBody() != null && response.getBody().contains("RUN_CONTEXT_MISMATCH"),
                "the guard must not reject an undeclared request; body was: " + response.getBody());
        // The workspace exists only as a token claim in this fixture, so the next stage answers "no such
        // workspace" -- which is the proof that the request reached that stage at all.
        assertEquals(404, response.getStatusCode().value());
        assertTrue(response.getBody() != null && response.getBody().contains("WORKSPACE_NOT_FOUND"),
                "body was: " + response.getBody());
    }

    /** ④ the Runtime service token is not accepted on the user MCP surface. */
    @Test
    void runtimeServiceTokenCannotUseTheUserMcpSurface() {
        ResponseEntity<String> response = callMcp(
                "test-runtime-service-token", UUID.randomUUID().toString(), null);

        assertEquals(403, response.getStatusCode().value());
        assertTrue(response.getBody() != null && response.getBody().contains("RUNTIME_SCOPE_DENIED"),
                "body was: " + response.getBody());
    }

    private ResponseEntity<String> callMcpWithLease(String lease, String workspaceHeader,
                                                   String sessionHeader) {
        return callMcp(lease, workspaceHeader, sessionHeader, true);
    }

    private ResponseEntity<String> callMcp(String token, String workspaceHeader, String sessionHeader) {
        return callMcp(token, workspaceHeader, sessionHeader, false);
    }

    private ResponseEntity<String> callMcp(String token, String workspaceHeader, String sessionHeader,
                                           boolean asLease) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (asLease) {
            headers.set("x-xh-run-lease", token);
        } else {
            headers.setBearerAuth(token);
        }
        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        if (workspaceHeader != null) {
            headers.set("X-Workspace-Id", workspaceHeader);
        }
        if (sessionHeader != null) {
            headers.set("X-Session-Id", sessionHeader);
        }
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        return restClient.exchange(url("/api/v1/mcp"), HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }
}
