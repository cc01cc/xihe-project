package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1231: the per-run credential store.
 *
 * <p>Runs on the H2 lane because every fact under test lives in JPA-created tables. The
 * {@code agent_run_tokens} table itself is created by V190 in production and has no entity, so
 * this class installs the same column shape here ({@code @BeforeEach}) — the PostgreSQL lane is
 * what validates the real DDL.</p>
 */
// Class-level transaction: the setUp DDL and every assertion run inside one, which Hibernate
// requires for native DDL/DML; the rollback also keeps the shared H2 schema clean between tests.
@Transactional
class AgentRunTokenServiceTest extends AbstractH2Test {

    @Autowired
    private AgentRunTokenService service;

    @Autowired
    private ChatRunRepository chatRuns;

    @Autowired
    private EntityManager entityManager;

    private UUID runId;
    private UUID sessionId;
    private UUID workspaceId;

    @BeforeEach
    void setUp() {
        // Mirrors V190 minus the PostgreSQL-only trigger / partial index, which the PG lane covers.
        entityManager.createNativeQuery(
                "create table if not exists agent_run_tokens ("
                        + " id uuid primary key,"
                        + " run_id uuid not null unique,"
                        + " session_id uuid not null,"
                        + " workspace_id uuid,"
                        + " agent_principal_id uuid,"
                        + " token_hash char(64) not null unique,"
                        + " issued_at timestamp not null,"
                        + " expires_at timestamp not null,"
                        + " revoked_at timestamp,"
                        + " issued_by varchar(64) not null)")
                .executeUpdate();

        runId = UUID.randomUUID();
        sessionId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        chatRuns.saveAndFlush(new ChatRun(runId.toString(), sessionId.toString(), userId.toString(),
                workspaceId.toString(), "idem-" + runId, "0".repeat(64), "openai",
                "gpt-test", "none", "running"));
    }

    @Test
    void issuedTokenVerifiesWithTheRunContext() {
        AgentRunTokenService.IssuedToken issued =
                service.issue(runId, sessionId, workspaceId, null, AgentRunTokenService.ISSUER_DISPATCH);

        assertNotNull(issued.token());
        assertTrue(issued.token().startsWith("xhlease.v1."));
        assertTrue(issued.token().length() > 100);

        AgentRunTokenService.Verification verification = service.verify(issued.token());
        assertEquals(AgentRunTokenService.Status.VALID, verification.status());
        assertEquals(runId, verification.context().runId());
        assertEquals(sessionId, verification.context().sessionId());
        assertEquals(workspaceId, verification.context().workspaceId());
        assertEquals("xihe-run-bound", verification.context().audience());
        assertEquals(RunLeaseOperations.ALL_RUN, verification.context().operations());
    }

    @Test
    void tamperedTokenIsInvalid() {
        String token = service.issue(runId, sessionId, workspaceId, null, null).token();
        char first = token.charAt(0);
        String tampered = (first == 'A' ? 'B' : 'A') + token.substring(1);

        assertEquals(AgentRunTokenService.Status.INVALID, service.verify(tampered).status());
    }

    @Test
    void missingTokenIsMissingNotInvalid() {
        assertEquals(AgentRunTokenService.Status.MISSING, service.verify(null).status());
        assertEquals(AgentRunTokenService.Status.MISSING, service.verify("  ").status());
    }

    @Test
    void revokedTokenIsRefused() {
        String token = service.issue(runId, sessionId, workspaceId, null, null).token();
        assertEquals(1, service.revokeForRun(runId));
        // Revoking twice changes nothing; the row already carries the timestamp.
        assertEquals(0, service.revokeForRun(runId));

        assertEquals(AgentRunTokenService.Status.REVOKED, service.verify(token).status());
    }

    @Test
    void expiredTokenIsRefusedEvenWhenNotRevoked() {
        String token = service.issue(runId, sessionId, workspaceId, null, null).token();
        entityManager.createNativeQuery(
                        "update agent_run_tokens set expires_at = dateadd('SECOND', -1, current_timestamp)")
                .executeUpdate();

        assertEquals(AgentRunTokenService.Status.EXPIRED, service.verify(token).status());
    }

    @Test
    void tokenOfTerminalRunIsRefusedEvenIfRevocationWasMissed() {
        String token = service.issue(runId, sessionId, workspaceId, null, null).token();
        ChatRun run = chatRuns.findById(runId).orElseThrow();
        run.setStatus("succeeded");
        chatRuns.saveAndFlush(run);

        assertEquals(AgentRunTokenService.Status.RUN_TERMINAL, service.verify(token).status());
    }

    /**
     * task-1855: lifecycle disable revokes live tokens in the same transaction, but a token issued
     * for a still-running row must also be refused by verification itself. Otherwise a revocation
     * write that never landed would keep the credential usable.
     */
    @Test
    void liveRunTokenIsRefusedWhenItsAgentPrincipalIsDisabled() {
        UUID principalId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        entityManager.createNativeQuery("insert into agent_principals"
                        + " (id, name, created_by_user_id, agent_owner_user_id, created_at,"
                        + "  origin, disabled_at, accepts_delegation, content_visibility_policy, data_partition)"
                        + " values (:id, 'disabled-agent', :createdBy, :owner,"
                        + "  current_timestamp, 'USER', current_timestamp, FALSE, 'ALL', 'principal')")
                .setParameter("id", principalId)
                .setParameter("createdBy", ownerId.toString())
                .setParameter("owner", ownerId)
                .executeUpdate();

        String token = service.issue(runId, sessionId, workspaceId, principalId, null).token();

        assertEquals(AgentRunTokenService.Status.AGENT_DISABLED, service.verify(token).status());
    }

    /**
     * task-1984: a disable revokes the live run credential; the released stream then re-dispatches
     * the same run ({\code ChatRunExecution.encodeRequest} calls {@code issue} again) and must not
     * erase that durable marker. The re-issued plaintext is a new name for a dead credential: it
     * verifies as REVOKED, not VALID, until the run itself terminates.
     */
    @Test
    void aRevokedRowStaysRevokedWhenTheSameRunIsReissued() {
        String first = service.issue(runId, sessionId, workspaceId, null, null).token();
        assertEquals(1, service.revokeForRun(runId));

        String second = service.issue(runId, sessionId, workspaceId, null, null).token();

        assertNotEquals(first, second, "the dispatch payload carries a fresh plaintext");
        assertEquals(AgentRunTokenService.Status.REVOKED, service.verify(second).status(),
                "the durable revocation survives rotation; a reissue must not resurrect the run");
        Object revokedAt = entityManager.createNativeQuery(
                        "select revoked_at from agent_run_tokens where run_id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getSingleResult();
        assertNotNull(revokedAt, "the row keeps the revocation timestamp");
    }

    @Test
    void reissueRotatesTheDigestInsteadOfAddingASecondRow() {
        String first = service.issue(runId, sessionId, workspaceId, null, null).token();
        String second = service.issue(runId, sessionId, workspaceId, null, null).token();

        assertNotEquals(first, second);
        assertFalse(service.verify(first).valid(), "the previous plaintext must stop working");
        assertTrue(service.verify(second).valid());
        Object rows = entityManager.createNativeQuery(
                        "select count(*) from agent_run_tokens where run_id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getSingleResult();
        assertEquals(1L, ((Number) rows).longValue());
    }

    /**
     * A re-dispatch may omit the optional scope (workspace-less session, unbound run). The
     * mint and the row write must then use the same authoritative values from {@code chat_runs};
     * otherwise the stored row is written but the signed claims stay null and {@code verify()}
     * rejects its own freshly minted token.
     */
    @Test
    void reissueWithOmittedScopeStaysVerifiable() {
        String first = service.issue(runId, sessionId, workspaceId, null, null).token();
        assertTrue(service.verify(first).valid());

        String second = service.issue(runId, null, null, null, null).token();

        AgentRunTokenService.Verification verification = service.verify(second);
        assertEquals(AgentRunTokenService.Status.VALID, verification.status());
        assertEquals(sessionId, verification.context().sessionId());
        assertEquals(workspaceId, verification.context().workspaceId());
    }

    @Test
    void declaredRunSessionAndWorkspaceContradictionsAreRejected() {
        AgentRunTokenService.IssuedToken issued =
                service.issue(runId, sessionId, workspaceId, null, null);

        assertEquals(AgentRunTokenService.Status.RUN_MISMATCH,
                service.verifyFor(issued.token(), 0, UUID.randomUUID().toString(), null, null).status());
        assertEquals(AgentRunTokenService.Status.SESSION_MISMATCH,
                service.verifyFor(issued.token(), 0, null, UUID.randomUUID().toString(), null).status());
        assertEquals(AgentRunTokenService.Status.WORKSPACE_MISMATCH,
                service.verifyFor(issued.token(), 0, null, null, UUID.randomUUID().toString()).status());
    }

    @Test
    void operationMaskIsSignedAndEnforced() {
        AgentRunTokenService.IssuedToken issued = service.issue(
                runId, sessionId, workspaceId, null, null,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.CONTEXT);

        assertEquals(AgentRunTokenService.Status.VALID,
                service.verifyFor(issued.token(), RunLeaseOperations.CONTEXT, null, null, null).status());
        assertEquals(AgentRunTokenService.Status.OPERATION_NOT_ALLOWED,
                service.verifyFor(issued.token(), RunLeaseOperations.MCP, null, null, null).status());
    }
}
