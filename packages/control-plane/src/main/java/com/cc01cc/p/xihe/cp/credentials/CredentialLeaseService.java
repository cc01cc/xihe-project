package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.entity.CredentialEvent;
import com.cc01cc.p.xihe.cp.credentials.entity.CredentialLease;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialEventRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * PLAN-0497 M1 (T1.2; contract: 0497 design §方案 1/2, decisions #2/#7/#10, I1-I6):
 * the generic credential lease — issue (tier gate + status gate + expected_revision
 * snapshot + hash-only token), redeem (bindings + revision + single-use TTL in one
 * compare-and-set) and one-step delivery (decrypt under the credential AAD).
 *
 * <p>Authorization ({@code credential_use} evaluation) and approval stay on the
 * tool-call boundary (M2); this service is the fail-closed delivery body. Every
 * mutation writes the credential_events rows (lease_issued / lease_redeemed, actor
 * {@code agent:<principalId>}) plus the AuditLogger stream — never a value.</p>
 */
@Service
public class CredentialLeaseService {

    static final Duration DEFAULT_TTL = Duration.ofMinutes(5);
    private static final String TOKEN_PREFIX = "cl_";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CredentialLeaseRepository credentialLeaseRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialEventRepository credentialEventRepository;
    private final CredentialEnvelope credentialEnvelope;
    private final AuditLogger auditLogger;
    private final SecureRandom random = new SecureRandom();

    public CredentialLeaseService(CredentialLeaseRepository credentialLeaseRepository,
            CredentialRepository credentialRepository,
            CredentialEventRepository credentialEventRepository,
            CredentialEnvelope credentialEnvelope,
            AuditLogger auditLogger) {
        this.credentialLeaseRepository = credentialLeaseRepository;
        this.credentialRepository = credentialRepository;
        this.credentialEventRepository = credentialEventRepository;
        this.credentialEnvelope = credentialEnvelope;
        this.auditLogger = auditLogger;
    }

    public record IssuedLease(String token, UUID leaseId, Instant expiresAt, int expectedRevision) {}

    public record AcquiredCredential(String leaseId, Instant expiresAt, int revision, String plaintext) {}

    /** A non-redeemed, run-bound credential variable token. */
    public record IssuedVariableToken(
            String token, UUID leaseId, Instant expiresAt, int expectedRevision) {}

    /** The resolved secret material for one valid token. Never serialize this record. */
    public record ResolvedVariable(String credentialId, int revision, String secretValue) {}

    /**
     * One-step delivery (M1 final: issue and delivery run inside one handler step,
     * consistent with the spawn_agent precedent). Returns the plaintext to the tool
     * result path — M2 filters it out of model history / UI projection / audit.
     */
    @Transactional
    public AcquiredCredential acquire(String credentialId, String principalId, String sessionId,
            String runId, String workspaceId) {
        IssuedLease issued = issueLease(credentialId, principalId, sessionId, runId, workspaceId);
        redeemLease(issued.token(), principalId, sessionId, runId, workspaceId);

        Credential credential = requireCredential(credentialId);
        String plaintext = credentialEnvelope.decrypt(credential);
        return new AcquiredCredential(issued.leaseId().toString(), issued.expiresAt(),
                issued.expectedRevision(), plaintext);
    }

    /**
     * Issue a lease for an active lease-tier credential: fail-closed tier/status
     * gates, binding snapshot, expected_revision snapshot (0495) and a hash-only
     * token (I1/I2). Writes the lease_issued audit event.
     */
    @Transactional
    public IssuedLease issueLease(String credentialId, String principalId, String sessionId,
            String runId, String workspaceId) {
        Credential credential = requireLeasable(credentialId);
        String token = TOKEN_PREFIX + randomToken();
        CredentialLease lease = persistLease(credential, token, principalId, sessionId, runId, workspaceId);

        recordDeliveryEvent(credential, agentActor(principalId), CredentialEvent.TYPE_LEASE_ISSUED);
        return new IssuedLease(token, lease.getId(), lease.getExpiresAt(), lease.getExpectedRevision());
    }

    /**
     * Issues the token the model uses in ordinary tool arguments. Unlike the
     * single-use delivery lease, this token remains reusable for the same run
     * until its TTL expires; every use is still gated by the run binding and
     * the exact {@code credential_use} decision at the MCP boundary.
     */
    @Transactional
    public IssuedVariableToken issueVariableToken(String credentialId, String principalId,
            String sessionId, String runId, String workspaceId) {
        Credential credential = requireLeasable(credentialId);
        String token = CredentialTokenFormat.generate(random);
        CredentialLease lease = persistLease(credential, token, principalId, sessionId, runId, workspaceId);

        recordDeliveryEvent(credential, agentActor(principalId), CredentialEvent.TYPE_LEASE_ISSUED);
        return new IssuedVariableToken(token, lease.getId(), lease.getExpiresAt(),
                lease.getExpectedRevision());
    }

    /**
     * Resolves a variable token for one tool call. This method never consumes
     * the lease: the same token may be reused inside the same run. Expired,
     * redeemed, cross-run, cross-session, cross-workspace, disabled and stale
     * revision leases all fail closed and are indistinguishable to the caller.
     */
    @Transactional(readOnly = true)
    public Optional<ResolvedVariable> resolveVariableToken(String token, String principalId,
            String sessionId, String runId, String workspaceId) {
        if (!CredentialTokenFormat.isToken(token)) {
            return Optional.empty();
        }
        CredentialLease lease = credentialLeaseRepository.findByLeaseHash(hash(token)).orElse(null);
        if (lease == null
                || lease.getRedeemedAt() != null
                || lease.getExpiresAt() == null
                || !lease.getExpiresAt().isAfter(Instant.now())
                || !lease.getPrincipalId().equals(principalId)
                || !lease.getSessionId().equals(sessionId)
                || !lease.getRunId().equals(runId)
                || !lease.getWorkspaceId().equals(workspaceId)) {
            return Optional.empty();
        }
        Credential credential = credentialRepository
                .findByIdAndDeletedAtIsNull(UUID.fromString(lease.getCredentialId()))
                .orElse(null);
        if (credential == null
                || !Credential.STATUS_ACTIVE.equals(credential.getStatus())
                || credential.getRevision() != lease.getExpectedRevision()) {
            return Optional.empty();
        }
        String secretValue = tokenValue(credentialEnvelope.decrypt(credential));
        if (secretValue == null || secretValue.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedVariable(
                credential.getId().toString(), credential.getRevision(), secretValue));
    }

    private Credential requireLeasable(String credentialId) {
        Credential credential = requireCredential(credentialId);
        if (!Credential.STATUS_ACTIVE.equals(credential.getStatus())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "CREDENTIAL_DISABLED",
                    "Only active credentials can be leased");
        }
        if (!Credential.TIER_LEASE.equals(credential.getDeliveryTier())) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CREDENTIAL_TIER_MISMATCH",
                    "acquire_credential only serves the lease delivery tier (decision #7)");
        }
        return credential;
    }

    private CredentialLease persistLease(Credential credential, String token, String principalId,
            String sessionId, String runId, String workspaceId) {
        CredentialLease lease = new CredentialLease();
        lease.setId(UUID.randomUUID());
        lease.setLeaseHash(hash(token));
        lease.setCredentialId(credential.getId().toString());
        lease.setPrincipalId(principalId);
        lease.setSessionId(sessionId);
        lease.setRunId(runId);
        lease.setWorkspaceId(workspaceId);
        lease.setExpectedRevision(credential.getRevision());
        lease.setExpiresAt(Instant.now().plus(DEFAULT_TTL));
        credentialLeaseRepository.save(lease);
        return lease;
    }

    /**
     * Redeem body for the single-use + TTL + binding + revision constraints (I1):
     * bindings must match the issuing context, the credential revision must still
     * equal the issued snapshot, and consumption is one compare-and-set update —
     * already-redeemed (409) and expired (410) leases fail closed. Writes the
     * lease_redeemed audit event on success.
     */
    @Transactional
    public void redeemLease(String leaseToken, String principalId, String sessionId,
            String runId, String workspaceId) {
        CredentialLease lease = credentialLeaseRepository.findByLeaseHash(hash(leaseToken))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "LEASE_NOT_FOUND",
                        "Credential lease not found"));
        if (!lease.getPrincipalId().equals(principalId)
                || !lease.getSessionId().equals(sessionId)
                || !lease.getRunId().equals(runId)
                || !lease.getWorkspaceId().equals(workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "LEASE_BINDING_MISMATCH",
                    "Credential lease binding does not match the request context");
        }
        Credential credential = requireCredential(lease.getCredentialId());
        // Wave review: redeem stays fail-closed on its own — a credential disabled
        // after issue must not deliver (mirrors the issue-time status gate).
        if (!Credential.STATUS_ACTIVE.equals(credential.getStatus())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "CREDENTIAL_DISABLED",
                    "Only active credentials can be redeemed");
        }
        if (credential.getRevision() != lease.getExpectedRevision()) {
            throw new CpApiException(HttpStatus.CONFLICT, "CREDENTIAL_REVISION_CHANGED",
                    "Credential revision changed after the lease was issued");
        }
        int consumed = credentialLeaseRepository.consumeIfValid(lease.getId(), Instant.now());
        if (consumed == 0) {
            CredentialLease current = credentialLeaseRepository.findById(lease.getId())
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "LEASE_NOT_FOUND",
                            "Credential lease not found"));
            if (current.getRedeemedAt() != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "LEASE_ALREADY_REDEEMED",
                        "Credential lease was already redeemed");
            }
            throw new CpApiException(HttpStatus.GONE, "LEASE_EXPIRED",
                    "Credential lease has expired");
        }
        recordDeliveryEvent(credential, agentActor(principalId), CredentialEvent.TYPE_LEASE_REDEEMED);
    }

    private Credential requireCredential(String credentialId) {
        UUID id;
        try {
            id = UUID.fromString(credentialId);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CREDENTIAL_ID",
                    "credentialId must be a valid UUID", e);
        }
        return credentialRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND",
                        "Credential not found"));
    }

    private void recordDeliveryEvent(Credential credential, String actor, String eventType) {
        CredentialEvent event = new CredentialEvent();
        event.setId(UUID.randomUUID());
        event.setCredentialId(credential.getId().toString());
        event.setEventType(eventType);
        event.setActor(actor);
        event.setOwnerType(credential.getOwnerType());
        event.setOwnerId(credential.getOwnerId());
        credentialEventRepository.save(event);

        auditLogger.recordCredentialEvent(actor, "credential_" + eventType,
                credential.getId().toString(), credential.getOwnerType(), credential.getOwnerId(),
                credential.getKind(), credential.getDeliveryTier(), credential.getFingerprint());
    }

    private static String agentActor(String principalId) {
        return "agent:" + principalId;
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String tokenValue(String plaintext) {
        try {
            JsonNode payload = JSON.readTree(plaintext);
            if (payload == null) {
                return null;
            }
            JsonNode token = payload.get("token");
            if (token != null && token.isTextual()) {
                return token.textValue();
            }
            JsonNode accessKey = payload.get("accessKey");
            JsonNode secretKey = payload.get("secretKey");
            if (accessKey == null || secretKey == null
                    || !accessKey.isTextual() || !secretKey.isTextual()) {
                return null;
            }
            return accessKey.textValue() + "\n" + secretKey.textValue();
        } catch (Exception e) {
            return null;
        }
    }
}
