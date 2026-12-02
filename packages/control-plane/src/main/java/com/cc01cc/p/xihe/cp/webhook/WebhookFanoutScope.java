package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.event.TriggerWebhookScope;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Resolves the endpoint/subscription pair from the event's subject id.
 *
 * <p>The subject is the endpoint id, so the fan-out does not need a new filter key. Keeping this
 * lookup in the webhook capability slice leaves {@code TriggerFilterMatcher}'s closed vocabulary
 * untouched.</p>
 */
@Component
public class WebhookFanoutScope implements TriggerWebhookScope {

    private final WebhookEndpointRepository endpoints;

    public WebhookFanoutScope(WebhookEndpointRepository endpoints) {
        this.endpoints = endpoints;
    }

    @Override
    public boolean matches(TriggerRecords.EventFact event, TriggerRecords.Subscription subscription) {
        if (event.type() != TriggerTypes.EventType.WEBHOOK_RECEIVED) {
            return true;
        }
        UUID endpointId;
        try {
            endpointId = UUID.fromString(event.subjectId());
        } catch (RuntimeException invalid) {
            return false;
        }
        return endpoints.subscriptionForEndpoint(endpointId)
                .map(subscription.id()::equals)
                .orElse(false);
    }
}
