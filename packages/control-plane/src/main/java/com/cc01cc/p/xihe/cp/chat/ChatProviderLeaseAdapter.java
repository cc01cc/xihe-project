package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Chat-owned adapter for the provider credential lease/admission contract. */
@Component
public class ChatProviderLeaseAdapter implements ChatProviderLeasePort {

    private final ProviderCredentialLeaseService leases;

    public ChatProviderLeaseAdapter(ProviderCredentialLeaseService leases) {
        this.leases = leases;
    }

    @Override
    public Admission admit(String providerConnectionId, String providerId, String model, Duration ttl) {
        ProviderCredentialLeaseService.Admission admitted =
                leases.admit(providerConnectionId, providerId, model, ttl);
        return new Admission(admitted.connectionId(), admitted.providerId(), admitted.model(),
                admitted.leases());
    }

    @Override
    public IssuedLease issue(String userId, String workspaceId, String sessionId, String runId,
                             String providerConnectionId, String providerId, String model,
                             Long expectedRevision, String agentPrincipalId, JsonNode agentCap,
                             Admission admission) {
        ProviderCredentialLeaseService.Admission providerAdmission = admission == null
                || admission.isEmpty()
                ? null
                : new ProviderCredentialLeaseService.Admission(
                        admission.connectionId(), admission.providerId(), admission.model(),
                        admission.leases());
        ProviderCredentialLeaseService.IssuedLease issued = leases.issue(
                userId, workspaceId, sessionId, runId, providerConnectionId, providerId, model,
                expectedRevision, null, agentPrincipalId, agentCap, providerAdmission);
        return new IssuedLease(issued.token(), issued.expiresAt());
    }
}
