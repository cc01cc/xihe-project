package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerAutomationPort;
import com.cc01cc.p.xihe.cp.event.TriggerJson;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Implements the event-owned automation registration port with the trigger slice's own services. */
@Service
public class TriggerAutomationAdapter implements TriggerAutomationPort {

    private final TriggerSubscriptionService subscriptions;
    private final TriggerDeliveryStore deliveries;

    public TriggerAutomationAdapter(TriggerSubscriptionService subscriptions,
                                    TriggerDeliveryStore deliveries) {
        this.subscriptions = subscriptions;
        this.deliveries = deliveries;
    }

    @Override
    @Transactional
    public UUID createSystemAutomation(CreateRequest request) {
        TriggerRecords.Subscription created = subscriptions.create(
                request.workspaceId(), request.ownerPrincipalKind(), request.ownerPrincipalId(),
                request.eventType(), TriggerJson.objectNode(request.filter()),
                TriggerTypes.HandlerKind.AUTOMATION, request.actionKind(),
                TriggerJson.objectNode(request.actionSpec()),
                request.createdByPrincipalKind(), request.createdByPrincipalId());
        return created.id();
    }

    @Override
    public void cancelPending(UUID subscriptionId, String reason) {
        deliveries.cancelPendingForSubscription(subscriptionId, reason);
    }

    @Override
    @Transactional
    public void replaceActionSpec(ActionSpecReplacement request) {
        if (request == null || request.subscriptionId() == null) {
            throw new IllegalArgumentException("subscriptionId is required");
        }
        deliveries.updateActionSpec(request.subscriptionId(),
                TriggerJson.write(TriggerJson.objectNode(request.actionSpec())));
    }
}
