package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class AgentUserDataConsentService {

    private static final int RESOURCE_ID_LIMIT = 200;
    static final java.util.Set<String> RESOURCE_TYPES =
            java.util.Set.of("memory", "calendar_event", "scratchpad_notebook");

    private final AgentUserDataConsentStore store;
    private final AgentPrincipalRepository principals;

    public AgentUserDataConsentService(AgentUserDataConsentStore store,
                                       AgentPrincipalRepository principals) {
        this.store = store;
        this.principals = principals;
    }

    @Transactional(readOnly = true)
    public ConsentList list(UUID targetUserId, UUID agentPrincipalId) {
        requirePrincipal(agentPrincipalId);
        List<ConsentView> items = store.list(targetUserId, agentPrincipalId).stream()
                .map(AgentUserDataConsentService::toView)
                .toList();
        return new ConsentList(items);
    }

    @Transactional
    public ConsentView grant(UUID targetUserId, UUID agentPrincipalId, ConsentRequest request) {
        requirePrincipal(agentPrincipalId);
        String resourceType = request == null ? null : request.resourceType();
        String resourceId = request == null ? null : request.resourceId();
        Instant expiresAt = request == null ? null : request.expiresAt();
        if (!RESOURCE_TYPES.contains(resourceType) || resourceId == null || expiresAt == null) {
            throw invalidRequest();
        }
        String normalizedId = resourceId.strip();
        if (normalizedId.isEmpty() || normalizedId.length() > RESOURCE_ID_LIMIT) {
            throw invalidRequest();
        }
        if (!expiresAt.isAfter(Instant.now())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "expiresAt must be in the future");
        }
        return toView(store.grant(targetUserId, agentPrincipalId, resourceType,
                normalizedId, expiresAt));
    }

    @Transactional
    public void revoke(UUID targetUserId, UUID agentPrincipalId, UUID consentId) {
        requirePrincipal(agentPrincipalId);
        if (!store.revoke(consentId, targetUserId, agentPrincipalId)) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_USER_DATA_CONSENT_NOT_FOUND",
                    "Consent not found");
        }
    }

    private void requirePrincipal(UUID agentPrincipalId) {
        if (!principals.existsById(agentPrincipalId)) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    "Agent principal not found");
        }
    }

    private static ConsentView toView(AgentUserDataConsentStore.ConsentRow row) {
        return new ConsentView(row.consentId(), row.agentPrincipalId(), row.resourceType(),
                row.resourceId(), row.grantedAt(), row.expiresAt(), row.revokedAt());
    }

    private static CpApiException invalidRequest() {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "A consent must identify one supported resource and a future expiry");
    }

    public record ConsentRequest(String resourceType, String resourceId, Instant expiresAt) {
    }

    public record ConsentView(UUID consentId, UUID agentPrincipalId, String resourceType,
                              String resourceId, Instant grantedAt, Instant expiresAt,
                              Instant revokedAt) {
    }

    public record ConsentList(List<ConsentView> items) {
    }
}
