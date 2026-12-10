package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.credentials.CredentialNotFoundException;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PLAN-0553: the only provider-side gateway to credential plaintext. Provider
 * connections store an owner-neutral credential id; every use is gated by
 * credential kind/tier/status and by the credential-domain RBAC
 * ({@code credential_use@credential:<id>} or owner match).
 */
@Service
public class ProviderCredentialAccess {

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(ProviderCredentialAccess.class);

    private final CredentialRepository credentials;
    private final CredentialEnvelope credentialEnvelope;
    private final GrantAuthorizationService grants;
    private final ObjectMapper objectMapper;
    private final AuditLogger audit;

    public ProviderCredentialAccess(
            CredentialRepository credentials,
            CredentialEnvelope credentialEnvelope,
            GrantAuthorizationService grants,
            ObjectMapper objectMapper,
            AuditLogger audit) {
        this.credentials = credentials;
        this.credentialEnvelope = credentialEnvelope;
        this.grants = grants;
        this.objectMapper = objectMapper;
        this.audit = audit;
    }

    /** Link/verify/use gate: active token credential, lease tier, owner or credential_use. */
    @Transactional(readOnly = true)
    public Credential requireUsable(UUID credentialId, String userId, String workspaceId) {
        Credential credential = requireUsableShape(credentialId);
        if (!canUse(credential, userId, workspaceId)) {
            auditDenied(null, credential, userId, workspaceId, "no_use_grant");
            throw new CpApiException(HttpStatus.FORBIDDEN, "CREDENTIAL_USE_DENIED",
                    "The current principal cannot use this credential");
        }
        return credential;
    }

    /**
     * PLAN-0622 M1.4 (design §2, K2/K4): the agent-principal arm.
     *
     * <p><b>Conjunction, never disjunction.</b> The three legacy arms are the primary authority and
     * are evaluated first, unchanged. The principal's own {@code credential_use} grant only adds
     * the case those arms do not cover, and it is vetoed when the credential must not be borrowed:
     * another account's USER credential, or a WORKSPACE credential of a different workspace. A
     * principal grant therefore can never spend someone else's key, and it can never widen what
     * {@code canUse} already decided.</p>
     *
     * <p>Every credential in the current model is USER- or WORKSPACE-owned (V63
     * {@code ck_credentials_owner_type}), so the arm is structurally redundant with arms ①②③ for
     * today's data; it becomes the deciding authority the moment an instance-level owner type is
     * introduced, which is exactly why the veto lives here and not only at the binding site. Only
     * ids are logged (K5).</p>
     */
    @Transactional(readOnly = true)
    public Credential requireUsableForAgentPrincipal(UUID credentialId, String userId, String workspaceId,
                                                     String agentPrincipalId, boolean agentPrincipalGrantedUse) {
        Credential credential = requireUsableShape(credentialId);
        if (canUse(credential, userId, workspaceId)) {
            return credential;
        }
        if (agentPrincipalGrantedUse && !borrowingRefused(credential, userId, workspaceId)) {
            logger.info("[POLICY] event=credential_use_via_agent_principal principal={} credential={} workspace={}",
                    agentPrincipalId, credential.getId(), workspaceId);
            return credential;
        }
        if (agentPrincipalGrantedUse) {
            logger.warn("[POLICY] event=credential_use_via_agent_principal_denied principal={} credential={}"
                            + " workspace={} reason=not_borrowable",
                    agentPrincipalId, credential.getId(), workspaceId);
            auditDenied(agentPrincipalId, credential, userId, workspaceId, "not_borrowable");
        } else {
            auditDenied(agentPrincipalId, credential, userId, workspaceId, "no_use_grant");
        }
        throw new CpApiException(HttpStatus.FORBIDDEN, "CREDENTIAL_USE_DENIED",
                "The current principal cannot use this credential");
    }

    /**
     * task-1659: denial-to-JSONL audit. The durable audit rule (security/audit.md §3) keeps 403
     * denials out of audit_logs, so this goes to the AUDIT stream only; ids and a closed reason
     * vocabulary are recorded, never plaintext.
     */
    private void auditDenied(String agentPrincipalId, Credential credential, String userId,
                             String workspaceId, String reason) {
        String actor = agentPrincipalId == null || agentPrincipalId.isBlank()
                ? (userId == null || userId.isBlank() ? "unknown" : "user:" + userId)
                : "agent:" + agentPrincipalId;
        audit.record(null, "credential_use", "credential_use_denied",
                "credential=" + credential.getId()
                        + " workspace=" + (workspaceId == null || workspaceId.isBlank() ? "-" : workspaceId)
                        + " reason=" + reason,
                workspaceId, actor);
    }

    /** K4: never borrow another account's personal key, nor another workspace's shared key. */
    private boolean borrowingRefused(Credential credential, String userId, String workspaceId) {
        if (Credential.OWNER_USER.equals(credential.getOwnerType())) {
            return userId == null || !userId.equalsIgnoreCase(credential.getOwnerId());
        }
        if (Credential.OWNER_WORKSPACE.equals(credential.getOwnerType())) {
            return workspaceId == null || !workspaceId.equalsIgnoreCase(credential.getOwnerId());
        }
        return false;
    }

    /** Verify/use path: authorize the actor, then decrypt the token. */
    @Transactional(readOnly = true)
    public String decryptForUse(UUID credentialId, String userId, String workspaceId) {
        return decryptToken(requireUsable(credentialId, userId, workspaceId));
    }

    /** Export/delivery path: caller has already passed the export/lease gate. */
    @Transactional(readOnly = true)
    public String decryptForDelivery(UUID credentialId) {
        return decryptToken(requireUsableShape(credentialId));
    }

    /**
     * D-922: an INSTANCE connection leases the credential owned by an instance administrator. The
     * consumer already passed the connection gate (it may not own the credential), so only the
     * lease-tier shape is validated here — never the consumer's ownership.
     */
    public void requireUsableForSharedConnection(UUID credentialId) {
        requireUsableShape(credentialId);
    }

    /** Connection view/audit helper; never returns a secret. */
    public boolean isUsable(UUID credentialId) {
        if (credentialId == null) {
            return false;
        }
        return credentials.findByIdAndDeletedAtIsNull(credentialId)
                .filter(this::hasUsableShape)
                .isPresent();
    }

    public Optional<Credential> findUsable(UUID credentialId) {
        if (credentialId == null) {
            return Optional.empty();
        }
        return credentials.findByIdAndDeletedAtIsNull(credentialId).filter(this::hasUsableShape);
    }

    private Credential requireUsableShape(UUID credentialId) {
        Credential credential = credentialId == null ? null
                : credentials.findByIdAndDeletedAtIsNull(credentialId).orElse(null);
        if (credential == null) {
            throw new CredentialNotFoundException(credentialId);
        }
        if (!hasUsableShape(credential)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "CREDENTIAL_NOT_USABLE",
                    "Only active lease-tier token credentials can back a provider connection");
        }
        return credential;
    }

    private boolean hasUsableShape(Credential credential) {
        return Credential.KIND_TOKEN.equals(credential.getKind())
                && Credential.TIER_LEASE.equals(credential.getDeliveryTier())
                && Credential.STATUS_ACTIVE.equals(credential.getStatus());
    }

    private boolean canUse(Credential credential, String userId, String workspaceId) {
        if (userId != null && Credential.OWNER_USER.equals(credential.getOwnerType())
                && userId.equalsIgnoreCase(credential.getOwnerId())) {
            return true;
        }
        if (workspaceId != null && Credential.OWNER_WORKSPACE.equals(credential.getOwnerType())
                && workspaceId.equalsIgnoreCase(credential.getOwnerId())) {
            return true;
        }
        if (userId == null || userId.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            return false;
        }
        return grants.allowsUserOnly(new PolicyRequest(
                "provider_connection",
                List.of(ToolFaceRegistry.ACTION_CREDENTIAL_USE),
                List.of("credential:" + credential.getId()),
                ToolShape.STRUCTURED,
                userId, workspaceId, null, null, null));
    }

    private String decryptToken(Credential credential) {
        String plaintext = credentialEnvelope.decrypt(credential);
        try {
            String token = objectMapper.readTree(plaintext).path("token").asText(null);
            if (token == null || token.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "CREDENTIAL_NOT_USABLE",
                        "Credential does not contain a token");
            }
            return token;
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("Stored credential payload is invalid", e);
        }
    }
}
