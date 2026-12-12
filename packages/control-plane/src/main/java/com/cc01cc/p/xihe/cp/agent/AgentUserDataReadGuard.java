package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class AgentUserDataReadGuard {
    private static final String OWNER_ACCESS_ACTION = "agent_owner_data_access";
    private static final String OWNER_ACCESS_RESOURCE_TYPE = "user_data";
    private static final String OWNER_ACCESS_NOTIFICATION = "agent_owner_access";
    private final JdbcTemplate jdbc;
    private final AgentUserDataConsentStore consents;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final OwnerAccessNoticePort notifications;
    public AgentUserDataReadGuard(JdbcTemplate jdbc, AgentUserDataConsentStore consents,
                                  RequesterAuthority requesterAuthority, AuditLogger audit,
                                  OwnerAccessNoticePort notifications) {
        this.jdbc = jdbc;
        this.consents = consents;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.notifications = notifications;
    }
    @Transactional
    public <T> T read(ReadRequest request, Supplier<T> contentRead) {
        validate(request, contentRead);
        requireActiveTargetUser(request.targetUserId());
        String effectivePolicy = requireOwnedAgent(
                request.ownerActorUserId(), request.agentPrincipalId());
        if (!effectivePolicy.equals(request.contentVisibilityPolicy())) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_CONTENT_POLICY_CHANGED",
                    "The Agent content visibility policy changed; retry the read");
        }
        authorizeContent(request, effectivePolicy);
        T content = contentRead.get();
        if (content == null) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "USER_DATA_RESOURCE_NOT_FOUND",
                    "Resource not found");
        }
        String reason = effectiveReason(request);
        String auditDetail = "targetUserId=" + request.targetUserId()
                + " agentPrincipalId=" + request.agentPrincipalId()
                + " resourceType=" + request.resourceType()
                + " resourceId=" + request.resourceId()
                + " policy=" + request.contentVisibilityPolicy()
                + " reason=" + reason
                + " result=allowed";
        UUID auditId = audit.recordDurableChange(request.ownerActorUserId().toString(), null,
                OWNER_ACCESS_ACTION, OWNER_ACCESS_RESOURCE_TYPE, null, auditDetail);
        notifications.recordOwnerAccess(auditId, request.targetUserId(),
                OWNER_ACCESS_NOTIFICATION, request.ownerActorUserId(), request.agentPrincipalId(),
                request.resourceType(), request.resourceId(), reason, Instant.now());
        return content;
    }
    @Transactional(readOnly = true)
    public void authorize(ReadRequest request) {
        validate(request, () -> null);
        requireActiveTargetUser(request.targetUserId());
        String effectivePolicy = requireOwnedAgent(
                request.ownerActorUserId(), request.agentPrincipalId());
        if (!effectivePolicy.equals(request.contentVisibilityPolicy())) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_CONTENT_POLICY_CHANGED",
                    "The Agent content visibility policy changed; retry the read");
        }
        authorizeContent(request, effectivePolicy);
    }
    @Transactional(readOnly = true)
    public void authorizeMetadata(ReadRequest request) {
        validate(request, () -> null);
        requireActiveTargetUser(request.targetUserId());
        requireOwnedAgent(request.ownerActorUserId(), request.agentPrincipalId());
    }
    private void authorizeContent(ReadRequest request, String effectivePolicy) {
        String resource = ResourceNamespaces.AGENT_PREFIX + request.agentPrincipalId();
        if (!requesterAuthority.holdsActionAtom(request.ownerActorUserId(),
                ToolFaceRegistry.ACTION_AGENT_OWNER_READ, resource, null)) {
            throw forbidden("AGENT_OWNER_READ_REQUIRED",
                    "Only the Agent Owner may read this user's protected content");
        }
        switch (effectivePolicy) {
            case "owner_metadata_only" -> throw forbidden("AGENT_OWNER_CONTENT_FORBIDDEN",
                    "This Agent exposes metadata only to its Owner");
            case "owner_content_always" -> {
            }
            case "owner_content_with_consent" -> {
                if (!consents.hasValidConsent(request.targetUserId(), request.agentPrincipalId(),
                        request.resourceType(), request.resourceId())) {
                    throw forbidden("AGENT_USER_DATA_CONSENT_REQUIRED",
                            "A current consent for this resource is required");
                }
            }
            case "break_glass_only" -> {
                requireReason(request.reason());
                if (!requesterAuthority.holdsActionAtom(request.ownerActorUserId(),
                        ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS, resource, null)) {
                    throw forbidden("AGENT_OWNER_BREAK_GLASS_FORBIDDEN",
                            "The Agent Owner lacks break-glass authority");
                }
            }
            default -> throw forbidden("AGENT_OWNER_CONTENT_FORBIDDEN",
                    "The Agent content visibility policy does not permit this read");
        }
    }
    private void requireActiveTargetUser(UUID targetUserId) {
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM users
                    WHERE id = ? AND status = 'ACTIVE' AND deleted_at IS NULL
                )
                """, Boolean.class, targetUserId);
        if (!Boolean.TRUE.equals(active)) {
            throw forbidden("AGENT_OWNER_CONTENT_FORBIDDEN",
                    "The target user's protected content is unavailable");
        }
    }
    private String requireOwnedAgent(UUID actorUserId, UUID agentPrincipalId) {
        List<String> policies = jdbc.query("""
                SELECT content_visibility_policy
                FROM agent_principals
                WHERE id = ?
                  AND agent_owner_user_id = ?
                  AND disabled_at IS NULL
                """, (rs, rowNum) -> rs.getString("content_visibility_policy"),
                agentPrincipalId, actorUserId);
        if (policies.isEmpty()) {
            throw forbidden("AGENT_OWNER_READ_REQUIRED",
                    "Only the active Agent Owner may read protected content");
        }
        return policies.getFirst();
    }
    private static String effectiveReason(ReadRequest request) {
        if (request.reason() != null && !request.reason().isBlank()) {
            return LogRedactor.redact(request.reason().strip());
        }
        return switch (request.contentVisibilityPolicy()) {
            case "owner_content_with_consent" -> "user consent";
            case "owner_content_always" -> "Agent content policy";
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED",
                    "A reason is required for break-glass access");
        };
    }
    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED",
                    "A non-empty reason of at most 500 characters is required");
        }
    }
    private static void validate(ReadRequest request, Supplier<?> contentRead) {
        if (request == null || contentRead == null || request.ownerActorUserId() == null
                || request.targetUserId() == null || request.agentPrincipalId() == null
                || request.resourceType() == null || request.resourceId() == null
                || request.contentVisibilityPolicy() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Server-derived user-data read facts are required");
        }
        if (!AgentUserDataConsentService.RESOURCE_TYPES.contains(request.resourceType())
                || request.resourceId().isBlank() || request.resourceId().length() > 200
                || (request.reason() != null && request.reason().strip().length() > 500)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "The protected resource identity is invalid");
        }
    }
    private static CpApiException forbidden(String code, String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, code, detail);
    }
    public record ReadRequest(UUID targetUserId, UUID agentPrincipalId, String resourceType,
                              String resourceId, UUID ownerActorUserId,
                              String contentVisibilityPolicy, String reason) {
    }
}
