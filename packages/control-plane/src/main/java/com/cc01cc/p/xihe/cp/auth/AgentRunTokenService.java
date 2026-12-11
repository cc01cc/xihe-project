package com.cc01cc.p.xihe.cp.auth;

import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Mint / verify / revoke the run-bound Lease.
 *
 * <p>The credential is a signed Lease ({@link RunLeaseCodec}) with run, session,
 * workspace, audience, operation mask and expiry. The database stores only its
 * SHA-256 digest plus the revocation id, so a dump cannot mint a Lease. Runtime
 * verifies signature, audience and scope locally; this service adds the
 * authoritative liveness facts (revocation, run terminal, Agent disabled).</p>
 *
 * <p>Revocation is the control: it is written inside the terminal transaction
 * and is idempotent. {@code expires_at} is only the backstop for a run whose
 * terminal write never happened.</p>
 */
@Service
public class AgentRunTokenService {

    private static final Logger logger = LoggerFactory.getLogger(AgentRunTokenService.class);

    /** Terminal {@code chat_runs.status} values; mirrors ChatRunTerminalService#isTerminalStatus. */
    private static final String TERMINAL_IN_LIST = "'succeeded','partial','failed','cancelled','ambiguous'";

    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    /** Production value; free text in the table so a later spawn/continuation issuer is identifiable. */
    public static final String ISSUER_DISPATCH = "cp-dispatch";

    /** Upper bound on the backstop TTL: 7 days. Revocation, not expiry, is the real control. */
    public static final long MAX_TTL_HOURS = 168;

    /** Outcome of one verification attempt; only {@link #VALID} carries a context. */
    public enum Status {
        MISSING,
        INVALID,
        EXPIRED,
        REVOKED,
        RUN_TERMINAL,
        AGENT_DISABLED,
        AUDIENCE_MISMATCH,
        OPERATION_NOT_ALLOWED,
        RUN_MISMATCH,
        SESSION_MISMATCH,
        WORKSPACE_MISMATCH,
        VALID
    }

    public record Verification(Status status, RunTokenContext context) {
        public boolean valid() {
            return status == Status.VALID;
        }

        public static Verification rejected(Status status) {
            return new Verification(status, null);
        }
    }

    /** The plaintext Lease plus the identity it stands for; the token is never stored. */
    public record IssuedToken(String token, RunTokenContext context, Instant expiresAt) {
    }

    /** After-commit signal; the Runtime revocation copy is not part of the DB transaction. */
    public record RunLeaseRevoked(UUID tokenId, UUID runId, Instant expiresAt) {
    }

    private final EntityManager entityManager;
    private final RunLeaseCodec codec;
    private final ApplicationEventPublisher events;
    private final Duration ttl;

    public AgentRunTokenService(
            EntityManager entityManager,
            ObjectMapper objectMapper,
            ApplicationEventPublisher events,
            @Value("${cp.agent-run-token.ttl-hours:24}") long ttlHours,
            @Value("${cp.runtime-inbound-token:}") String signingKey) {
        this.entityManager = entityManager;
        this.events = events;
        this.codec = new RunLeaseCodec(signingKey, objectMapper);
        if (ttlHours < 1 || ttlHours > MAX_TTL_HOURS) {
            throw new IllegalArgumentException(
                    "cp.agent-run-token.ttl-hours must be within 1.." + MAX_TTL_HOURS + ", got " + ttlHours);
        }
        this.ttl = Duration.ofHours(ttlHours);
    }

    @Transactional
    public IssuedToken issue(UUID runId, UUID sessionId, UUID workspaceId,
                             UUID agentPrincipalId, String issuedBy) {
        return issue(runId, sessionId, workspaceId, agentPrincipalId, issuedBy,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.ALL_RUN);
    }

    /**
     * Mint (or rotate) the Lease for one run.
     *
     * <p>{@code run_id} is UNIQUE, so re-dispatch rotates the digest of the one
     * row instead of adding a second credential. A previously revoked row keeps
     * {@code revoked_at}; a fresh plaintext is a new name for a dead credential.</p>
     */
    @Transactional
    public IssuedToken issue(UUID runId, UUID sessionId, UUID workspaceId,
                             UUID agentPrincipalId, String issuedBy,
                             String audience, long operations) {
        if (!RunLeaseCodec.AUDIENCE.equals(audience)) {
            throw new IllegalArgumentException("unsupported run-lease audience: " + audience);
        }
        if ((operations & ~RunLeaseOperations.ALL_RUN) != 0) {
            throw new IllegalArgumentException("run lease requests operations outside ALL_RUN");
        }
        // The token row and the signed claims must be one set of facts. A re-dispatch may
        // legitimately omit the optional scope (a workspace-less session, an unbound run),
        // so resolve the authoritative values from chat_runs once and use that same set for
        // both the mint and the row write. A caller-supplied value that contradicts the run
        // is rejected instead of silently winning.
        RunBinding binding = resolveRunBinding(runId, sessionId, workspaceId, agentPrincipalId);
        UUID effectiveSession = binding.sessionId();
        UUID effectiveWorkspace = binding.workspaceId();
        UUID effectivePrincipal = binding.agentPrincipalId();
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        UUID tokenId = tokenIdOfRun(runId);
        if (tokenId == null) {
            tokenId = UUID.randomUUID();
        }
        String token = codec.mint(new RunLeaseCodec.Claims(
                tokenId, runId, effectiveSession, effectiveWorkspace, audience, operations, now, expiresAt));
        String hash = sha256Hex(token);
        String issuer = issuedBy == null || issuedBy.isBlank() ? ISSUER_DISPATCH : issuedBy;

        int updated = entityManager.createNativeQuery(
                        "update agent_run_tokens set token_hash = :hash, issued_at = :issuedAt,"
                                + " expires_at = :expiresAt, issued_by = :issuedBy,"
                                + " session_id = cast(:sessionId as uuid),"
                                + " workspace_id = cast(:workspaceId as uuid),"
                                + " agent_principal_id = cast(:principalId as uuid),"
                                + " revoked_at = case when revoked_at is null then null"
                                + "      else greatest(revoked_at, :issuedAt) end"
                                + " where run_id = cast(:runId as uuid)")
                .setParameter("hash", hash)
                .setParameter("issuedAt", Timestamp.from(now))
                .setParameter("expiresAt", Timestamp.from(expiresAt))
                .setParameter("issuedBy", issuer)
                .setParameter("sessionId", effectiveSession.toString())
                .setParameter("workspaceId", effectiveWorkspace == null ? null : effectiveWorkspace.toString())
                .setParameter("principalId", effectivePrincipal == null ? null : effectivePrincipal.toString())
                .setParameter("runId", runId.toString())
                .executeUpdate();

        if (updated == 0) {
            entityManager.createNativeQuery(
                            "insert into agent_run_tokens"
                                    + " (id, run_id, session_id, workspace_id, agent_principal_id,"
                                    + "  token_hash, issued_at, expires_at, issued_by)"
                                    + " values (cast(:id as uuid), cast(:runId as uuid),"
                                    + "  cast(:sessionId as uuid), cast(:workspaceId as uuid),"
                                    + "  cast(:principalId as uuid), :hash, :issuedAt, :expiresAt, :issuedBy)")
                    .setParameter("id", tokenId.toString())
                    .setParameter("runId", runId.toString())
                    .setParameter("sessionId", effectiveSession.toString())
                    .setParameter("workspaceId", effectiveWorkspace == null ? null : effectiveWorkspace.toString())
                    .setParameter("principalId", effectivePrincipal == null ? null : effectivePrincipal.toString())
                    .setParameter("hash", hash)
                    .setParameter("issuedAt", Timestamp.from(now))
                    .setParameter("expiresAt", Timestamp.from(expiresAt))
                    .setParameter("issuedBy", issuer)
                    .executeUpdate();
        }

        logger.debug("[RUN_LEASE] service=cp event=issued runId={} tokenId={} audience={} ops={} expiresAt={}",
                runId, tokenId, audience, operations, expiresAt);
        return new IssuedToken(token,
                new RunTokenContext(tokenId, runId, effectiveSession, effectiveWorkspace, effectivePrincipal,
                        audience, operations, expiresAt),
                expiresAt);
    }

    /** The run's durable identity: what {@code verify()} compares the signed claims against. */
    private record RunBinding(UUID sessionId, UUID workspaceId, UUID agentPrincipalId) {
    }

    private RunBinding resolveRunBinding(UUID runId, UUID sessionId, UUID workspaceId,
                                         UUID agentPrincipalId) {
        List<?> rows = entityManager.createNativeQuery(
                        "select session_id, workspace_id, agent_principal_id"
                                + " from chat_runs where id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getResultList();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("run lease requested for an unknown run: " + runId);
        }
        Object[] row = (Object[]) rows.get(0);
        UUID durableSession = asUuid(row[0]);
        if (durableSession == null) {
            throw new IllegalStateException("chat run has no session: " + runId);
        }
        UUID durableWorkspace = asUuid(row[1]);
        UUID durablePrincipal = asUuid(row[2]);
        if (sessionId != null && !sessionId.equals(durableSession)) {
            throw new IllegalArgumentException("run lease session contradicts the run: " + runId);
        }
        // A durable value wins; only a legacy run with no stamped column falls back to the
        // caller. Anything else would mint claims/facts verify() must reject, or widen scope.
        if (durableWorkspace != null && workspaceId != null && !workspaceId.equals(durableWorkspace)) {
            logger.warn("[RUN_LEASE] service=cp event=binding_drift field=workspace runId={}", runId);
        }
        if (durablePrincipal != null && agentPrincipalId != null
                && !agentPrincipalId.equals(durablePrincipal)) {
            logger.warn("[RUN_LEASE] service=cp event=binding_drift field=principal runId={}", runId);
        }
        return new RunBinding(durableSession,
                durableWorkspace != null ? durableWorkspace : workspaceId,
                durablePrincipal != null ? durablePrincipal : agentPrincipalId);
    }

    /** Verify signature/audience/expiry, then the authoritative DB liveness facts. */
    @Transactional(readOnly = true)
    public Verification verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Verification.rejected(Status.MISSING);
        }
        RunLeaseCodec.Claims claims;
        try {
            claims = codec.verify(rawToken, Instant.now());
        } catch (RunLeaseCodec.LeaseRejectedException rejected) {
            return Verification.rejected(switch (rejected.reason()) {
                case EXPIRED -> Status.EXPIRED;
                case AUDIENCE_MISMATCH -> Status.AUDIENCE_MISMATCH;
                default -> Status.INVALID;
            });
        }
        String hash = sha256Hex(rawToken);
        List<?> rows = entityManager.createNativeQuery(
                        "select t.id, t.run_id, t.session_id, t.workspace_id, t.agent_principal_id,"
                                + " case when t.revoked_at is not null then 'REVOKED'"
                                + "      when t.expires_at <= CURRENT_TIMESTAMP then 'EXPIRED'"
                                + "      when r.status in (" + TERMINAL_IN_LIST + ") then 'RUN_TERMINAL'"
                                + "      when p.disabled_at is not null then 'AGENT_DISABLED'"
                                + "      else 'VALID' end"
                                + " from agent_run_tokens t"
                                + " join chat_runs r on r.id = t.run_id"
                                + " left join agent_principals p on p.id = t.agent_principal_id"
                                + " where t.token_hash = :hash")
                .setParameter("hash", hash)
                .getResultList();
        if (rows.isEmpty()) {
            return Verification.rejected(Status.INVALID);
        }
        Object[] row = (Object[]) rows.get(0);
        Status status = Status.valueOf(String.valueOf(row[5]));
        if (status != Status.VALID) {
            return Verification.rejected(status);
        }
        UUID tokenId = asUuid(row[0]);
        UUID runId = asUuid(row[1]);
        UUID sessionId = asUuid(row[2]);
        UUID workspaceId = asUuid(row[3]);
        if (!claims.jti().equals(tokenId)
                || !claims.runId().equals(runId)
                || !claims.sessionId().equals(sessionId)
                || !java.util.Objects.equals(claims.workspaceId(), workspaceId)) {
            logger.warn("[RUN_LEASE] service=cp event=claim_row_mismatch runId={} tokenId={}",
                    claims.runId(), claims.jti());
            return Verification.rejected(Status.INVALID);
        }
        return new Verification(Status.VALID, new RunTokenContext(
                tokenId, runId, sessionId, workspaceId, asUuid(row[4]),
                claims.audience(), claims.operations(), claims.expiresAt()));
    }

    /**
     * Verify and enforce the request's declared scope. A contradiction is
     * rejected, never overridden by the token's wider context.
     */
    @Transactional(readOnly = true)
    public Verification verifyFor(String rawToken, long requiredOperations,
                                  String declaredRunId, String declaredSessionId,
                                  String declaredWorkspaceId) {
        Verification verification = verify(rawToken);
        if (!verification.valid()) {
            return verification;
        }
        RunTokenContext context = verification.context();
        if (!context.coversRun(declaredRunId)) {
            return Verification.rejected(Status.RUN_MISMATCH);
        }
        if (!context.covers(declaredWorkspaceId, declaredSessionId)) {
            return Verification.rejected(declaredSessionId != null
                    ? Status.SESSION_MISMATCH : Status.WORKSPACE_MISMATCH);
        }
        if (!context.allows(requiredOperations)) {
            return Verification.rejected(Status.OPERATION_NOT_ALLOWED);
        }
        return verification;
    }

    /**
     * Revoke the Lease of one run inside the caller's terminal transaction.
     * Idempotent: a second call changes no row.
     */
    @Transactional
    public int revokeForRun(UUID runId) {
        int changed = entityManager.createNativeQuery(
                        "update agent_run_tokens set revoked_at = greatest(CURRENT_TIMESTAMP, issued_at)"
                                + " where run_id = cast(:runId as uuid) and revoked_at is null")
                .setParameter("runId", runId.toString())
                .executeUpdate();
        if (changed > 0) {
            logger.debug("[RUN_LEASE] service=cp event=revoked runId={}", runId);
            publishRevocation(runId);
        }
        return changed;
    }

    private void publishRevocation(UUID runId) {
        if (events == null) {
            return;
        }
        List<?> rows = entityManager.createNativeQuery(
                        "select id, expires_at from agent_run_tokens where run_id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getResultList();
        if (rows.isEmpty()) {
            return;
        }
        Object[] row = (Object[]) rows.get(0);
        Instant expiresAt = instantOf(row[1]);
        events.publishEvent(new RunLeaseRevoked(
                asUuid(row[0]), runId, expiresAt));
    }

    private UUID tokenIdOfRun(UUID runId) {
        List<?> rows = entityManager.createNativeQuery(
                        "select id from agent_run_tokens where run_id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getResultList();
        return rows.isEmpty() ? null : asUuid(rows.get(0));
    }

    static String sha256Hex(String value) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static UUID asUuid(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof UUID uuid) {
            return uuid;
        }
        if (value instanceof byte[] bytes) {
            if (bytes.length != 16) {
                return null;
            }
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
            return new UUID(buffer.getLong(), buffer.getLong());
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        return UUID.fromString(text);
    }

    private static Instant instantOf(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.time.LocalDateTime local) {
            return local.toInstant(java.time.ZoneOffset.UTC);
        }
        if (value instanceof java.time.OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        return Instant.now();
    }
}
