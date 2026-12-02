package com.cc01cc.p.xihe.cp.chat;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;

/**
 * Chat-owned provider lease contract.
 *
 * <p>The chat pipeline keeps its admission, governor and lease identity semantics; provider owns
 * the credential/connection implementation behind this port. {@code Admission} deliberately
 * exposes only the borrowed governor leases (no provider types), so chat never imports provider
 * implementation classes to reason about admission.</p>
 */
public interface ChatProviderLeasePort {

    Admission admit(String providerConnectionId, String providerId, String model, Duration ttl);

    IssuedLease issue(String userId, String workspaceId, String sessionId, String runId,
                      String providerConnectionId, String providerId, String model,
                      Long expectedRevision, String agentPrincipalId, JsonNode agentCap,
                      Admission admission);

    record Admission(String connectionId, String providerId, String model,
                     List<com.cc01cc.p.xihe.cp.policy.ResourceGovernor.Lease> leases) {

        private static final Admission NONE = new Admission(null, null, null, List.of());

        public static Admission none() {
            return NONE;
        }

        public boolean isEmpty() {
            return leases == null || leases.isEmpty();
        }

        public boolean covers(String connection, String provider, String wantedModel) {
            return !isEmpty()
                    && java.util.Objects.equals(connectionId, connection)
                    && java.util.Objects.equals(providerId, provider)
                    && java.util.Objects.equals(model, wantedModel);
        }
    }

    record IssuedLease(String token, java.time.Instant expiresAt) {}
}
