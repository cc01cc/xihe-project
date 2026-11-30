package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Management operations for subscriptions and deliveries; callers provide their own auth gate. */
@Service
public class TriggerSubscriptionService {

    private final TriggerDeliveryStore deliveries;
    private final TriggerEventStore events;
    private final AuditLogger audit;

    public TriggerSubscriptionService(TriggerDeliveryStore deliveries, TriggerEventStore events,
                                      AuditLogger audit) {
        this.deliveries = deliveries;
        this.events = events;
        this.audit = audit;
    }

    @Transactional
    public TriggerRecords.Subscription create(
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.HandlerKind handlerKind,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
        TriggerRecords.Subscription validated = TriggerValidation.requireValidSubscription(
                workspaceId, ownerPrincipalKind, ownerPrincipalId, eventType, filter, handlerKind,
                actionKind, actionSpec, createdByPrincipalKind, createdByPrincipalId);
        TriggerRecords.Subscription row = new TriggerRecords.Subscription(
                validated.id(), validated.workspaceId(), validated.ownerPrincipalKind(),
                validated.ownerPrincipalId(), validated.eventType(), validated.filter(),
                validated.handlerKind(), validated.actionKind(), validated.actionSpec(),
                true, Instant.now(), 0, validated.createdByPrincipalKind(),
                validated.createdByPrincipalId());
        deliveries.insertSubscription(row);
        audit("trigger_subscription_created", row.workspaceId(), createdByPrincipalId,
                row.id(), "eventType=" + eventType.wireName()
                        + " action=" + actionKind.wireName());
        return row;
    }

    @Transactional
    public TriggerRecords.Subscription setEnabled(UUID id, int expectedRevision, boolean enabled,
                                                  UUID actorId) {
        TriggerRecords.Subscription existing = deliveries.findSubscription(id)
                .orElseThrow(() -> new IllegalArgumentException("TRIGGER_SUBSCRIPTION_NOT_FOUND"));
        Instant now = Instant.now();
        if (deliveries.setEnabled(id, expectedRevision, enabled, now) != 1) {
            throw new IllegalStateException("TRIGGER_SUBSCRIPTION_REVISION_CONFLICT");
        }
        if (!enabled) {
            deliveries.cancelPendingForSubscription(id, "subscription_disabled");
        }
        TriggerRecords.Subscription updated = deliveries.findSubscription(id).orElseThrow();
        audit(enabled ? "trigger_subscription_enabled" : "trigger_subscription_disabled",
                existing.workspaceId(), actorId, id, "revision=" + updated.revision());
        return updated;
    }

    @Transactional
    public boolean cancelDelivery(UUID deliveryId, UUID actorId) {
        Optional<TriggerRecords.DeliveryContext> context = deliveries.loadContext(deliveryId);
        if (context.isEmpty()) {
            return false;
        }
        boolean changed = deliveries.cancelDelivery(deliveryId, "manual_cancel", Instant.now());
        if (changed) {
            audit("trigger_delivery_cancelled", context.get().event().workspaceId(), actorId,
                    deliveryId, "eventId=" + context.get().event().id());
        }
        return changed;
    }

    @Transactional
    public boolean replayDeadLetter(UUID deliveryId, UUID actorId) {
        Optional<TriggerRecords.DeliveryContext> context = deliveries.loadContext(deliveryId);
        if (context.isEmpty()) {
            return false;
        }
        boolean changed = deliveries.replayDeadLetter(deliveryId, Instant.now());
        if (changed) {
            audit("trigger_delivery_replayed", context.get().event().workspaceId(), actorId,
                    deliveryId, "eventId=" + context.get().event().id());
        }
        return changed;
    }

    private void audit(String action, UUID workspaceId, UUID actorId, UUID resourceId,
                       String detail) {
        audit.recordDurableChange(actorId == null ? null : actorId.toString(),
                workspaceId == null ? null : workspaceId.toString(), action,
                "trigger", resourceId.toString(), detail);
    }
}
