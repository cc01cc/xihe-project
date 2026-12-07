package com.cc01cc.p.xihe.cp.auth;

import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
 * Mint / verify / revoke the per-run credential introduced by task-1231 (D-1953).
 *
 * <p>Storage is hash-only ({@code V190__agent_run_tokens.sql}): the plaintext exists in the
 * dispatch payload and in the agent's run context, never in the database, so a dump cannot mint
 * tokens. Verification answers one question — "which run is this, and is that run still
 * allowed to speak?" — and refuses rather than falling back to the instance-wide secret.</p>
 *
 * <p>Revocation is the authoritative control and happens inside the terminal transaction
 * ({@code ChatRunTerminalService}); {@code expires_at} is only a backstop for a run whose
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
        /** No credential presented at all. */
        MISSING,
        /** Presented, but no row matches the digest (forged / rotated away). */
        INVALID,
        /** Past {@code expires_at} and not revoked. */
        EXPIRED,
        /** Revoked by the terminal transition. */
        REVOKED,
        /** Not revoked, not expired, but the run already reached a terminal status. */
        RUN_TERMINAL,
        /** The run is live but its Agent principal was disabled after the token was issued. */
        AGENT_DISABLED,
        /** Usable. */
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

    /** The plaintext token plus the identity it stands for; the token is never stored. */
    public record IssuedToken(String token, RunTokenContext context, Instant expiresAt) {
    }

    private final EntityManager entityManager;
    private final Duration ttl;

    public AgentRunTokenService(
            EntityManager entityManager,
            @Value("${cp.agent-run-token.ttl-hours:24}") long ttlHours) {
        this.entityManager = entityManager;
        // V190 only asserts expires_at > issued_at. Without an upper bound a misconfiguration (or
        // a bug in a future caller) could mint a decade-long credential; the authoritative control
        // is the terminal revocation, so refuse the absurd value at startup rather than clamp it.
        if (ttlHours < 1 || ttlHours > MAX_TTL_HOURS) {
            throw new IllegalArgumentException(
                    "cp.agent-run-token.ttl-hours must be within 1.." + MAX_TTL_HOURS + ", got " + ttlHours);
        }
        this.ttl = Duration.ofHours(ttlHours);
    }

    /**
     * Mint (or rotate) the credential for one run.
     *
     * <p>{@code run_id} is UNIQUE, so a re-dispatch of the same run must not leave two rows. It
     * rotates the digest of the existing row instead: the store is hash-only by design, which
     * means the previous plaintext is unrecoverable, and the caller is rendering a fresh payload
     * in the same flow — the retried request carries the token minted here.</p>
     *
     * <p><b>Revocation is durable across rotation.</b> A run whose token was already revoked must
     * not be made usable again by a later dispatch: the row keeps {@code revoked_at}, so the fresh
     * digest is a fresh name for a dead credential and {@link #verify} answers {@code REVOKED}
     * before the run-terminal fallback.</p>
     *
     * <p>Context columns are taken from the caller and enforced against {@code chat_runs} by the
     * V190 trigger; a caller that disagrees with the run cannot mint a token, it gets a
     * constraint violation rather than a silently widened credential.</p>
     */
    @Transactional
    public IssuedToken issue(UUID runId, UUID sessionId, UUID workspaceId,
                             UUID agentPrincipalId, String issuedBy) {
        String token = mintToken();
        String hash = sha256Hex(token);
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        String issuer = issuedBy == null || issuedBy.isBlank() ? ISSUER_DISPATCH : issuedBy;

        int updated = entityManager.createNativeQuery(
                        "update agent_run_tokens set token_hash = :hash, issued_at = :issuedAt,"
                                + " expires_at = :expiresAt, issued_by = :issuedBy,"
                                + " revoked_at = case when revoked_at is null then null"
                                + "      else greatest(revoked_at, :issuedAt) end"
                                + " where run_id = cast(:runId as uuid)")
                .setParameter("hash", hash)
                .setParameter("issuedAt", Timestamp.from(now))
                .setParameter("expiresAt", Timestamp.from(expiresAt))
                .setParameter("issuedBy", issuer)
                .setParameter("runId", runId.toString())
                .executeUpdate();

        UUID tokenId;
        if (updated == 0) {
            tokenId = UUID.randomUUID();
            entityManager.createNativeQuery(
                            "insert into agent_run_tokens"
                                    + " (id, run_id, session_id, workspace_id, agent_principal_id,"
                                    + "  token_hash, issued_at, expires_at, issued_by)"
                                    + " values (cast(:id as uuid), cast(:runId as uuid),"
                                    + "  cast(:sessionId as uuid), cast(:workspaceId as uuid),"
                                    + "  cast(:principalId as uuid), :hash, :issuedAt, :expiresAt, :issuedBy)")
                    .setParameter("id", tokenId.toString())
                    .setParameter("runId", runId.toString())
                    .setParameter("sessionId", sessionId.toString())
                    .setParameter("workspaceId", workspaceId == null ? null : workspaceId.toString())
                    .setParameter("principalId", agentPrincipalId == null ? null : agentPrincipalId.toString())
                    .setParameter("hash", hash)
                    .setParameter("issuedAt", Timestamp.from(now))
                    .setParameter("expiresAt", Timestamp.from(expiresAt))
                    .setParameter("issuedBy", issuer)
                    .executeUpdate();
        } else {
            tokenId = tokenIdOfRun(runId);
        }

        logger.debug("[RUN_TOKEN] service=cp event=issued runId={} tokenId={} expiresAt={}",
                runId, tokenId, expiresAt);
        return new IssuedToken(token,
                new RunTokenContext(tokenId, runId, sessionId, workspaceId, agentPrincipalId),
                expiresAt);
    }

    /**
     * Verify a presented plaintext token.
     *
     * <p>The join makes {@code chat_runs} the authority on liveness: a token whose run already
     * terminated is refused even if the revocation write never landed (RUN_TERMINAL), so there is
     * no window where "terminal but still accepted" depends on one UPDATE succeeding.</p>
     */
    @Transactional(readOnly = true)
    public Verification verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Verification.rejected(Status.MISSING);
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
        return new Verification(status, new RunTokenContext(
                asUuid(row[0]), asUuid(row[1]), asUuid(row[2]), asUuid(row[3]), asUuid(row[4])));
    }

    /**
     * Revoke the credential of one run. Called from inside the terminal transaction so a
     * rolled-back termination also rolls the revocation back.
     *
     * <p>{@code greatest(CURRENT_TIMESTAMP, issued_at)}: {@code issued_at} is stamped from the JVM
     * clock ({@link #issue}), while {@code CURRENT_TIMESTAMP} is the database clock. On a host whose
     * containers trail the JVM by a couple of seconds (measured 2.6 s on the test PG under Docker
     * Desktop) the raw DB clock would land *before* the issue stamp and V190's
     * {@code ck_agent_run_tokens_revoke_after_issue} would reject a legitimately sequential
     * issue→revoke pair. Clamping to the issue stamp keeps the invariant "never revoked before it
     * was issued" true by construction and is a no-op when the two clocks agree.
     *
     * @return the number of rows changed (0 when the run never had a token)
     */
    @Transactional
    public int revokeForRun(UUID runId) {
        int changed = entityManager.createNativeQuery(
                        "update agent_run_tokens set revoked_at = greatest(CURRENT_TIMESTAMP, issued_at)"
                                + " where run_id = cast(:runId as uuid) and revoked_at is null")
                .setParameter("runId", runId.toString())
                .executeUpdate();
        if (changed > 0) {
            logger.debug("[RUN_TOKEN] service=cp event=revoked runId={}", runId);
        }
        return changed;
    }

    private UUID tokenIdOfRun(UUID runId) {
        List<?> rows = entityManager.createNativeQuery(
                        "select id from agent_run_tokens where run_id = cast(:runId as uuid)")
                .setParameter("runId", runId.toString())
                .getResultList();
        return rows.isEmpty() ? null : asUuid(rows.get(0));
    }

    private static String mintToken() {
        byte[] raw = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(raw);
        return ENCODER.encodeToString(raw);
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
            // H2 hands a native-query UUID back as its 16-byte binary form; PostgreSQL returns a
            // UUID object. Same column, two JDBC shapes — decode both rather than assume one.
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
}
