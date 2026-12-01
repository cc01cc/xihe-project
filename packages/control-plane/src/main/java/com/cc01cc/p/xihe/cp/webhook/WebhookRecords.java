package com.cc01cc.p.xihe.cp.webhook;

import java.time.Instant;
import java.util.UUID;

/** Persistence-facing rows for the webhook ingress. */
public final class WebhookRecords {

    private WebhookRecords() {
    }

    public record Endpoint(
            UUID id,
            UUID subscriptionId,
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            String secretCiphertext,
            String keyVersion,
            boolean enabled,
            UUID createdBy,
            Instant createdAt) {
    }

}
