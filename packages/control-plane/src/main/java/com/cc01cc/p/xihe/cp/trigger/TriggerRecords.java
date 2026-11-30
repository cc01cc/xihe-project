package com.cc01cc.p.xihe.cp.trigger;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Persistence-facing records for the closed trigger model. */
public final class TriggerRecords {

    private TriggerRecords() {
    }

    public record EventDraft(
            String eventKey,
            TriggerTypes.EventType type,
            UUID workspaceId,
            TriggerTypes.SourceKind sourceKind,
            String sourceId,
            TriggerTypes.ActorKind actorKind,
            String actorId,
            String subjectType,
            String subjectId,
            Long subjectRevision,
            TriggerTypes.Visibility visibility,
            Instant occurredAt,
            ObjectNode payload,
            String correlationId,
            UUID causationEventId,
            UUID rootEventId,
            int automationDepth) {
    }

    public record EventFact(
            UUID id,
            String eventKey,
            TriggerTypes.EventType type,
            UUID workspaceId,
            TriggerTypes.SourceKind sourceKind,
            String sourceId,
            TriggerTypes.ActorKind actorKind,
            String actorId,
            String subjectType,
            String subjectId,
            Long subjectRevision,
            TriggerTypes.Visibility visibility,
            Instant occurredAt,
            Instant recordedAt,
            ObjectNode payload,
            String correlationId,
            UUID causationEventId,
            UUID rootEventId,
            int automationDepth) {
    }

    public record Subscription(
            UUID id,
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.HandlerKind handlerKind,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            boolean enabled,
            Instant enabledSince,
            int revision,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
    }

    public record DeliveryClaim(
            UUID id,
            UUID eventId,
            UUID subscriptionId,
            int attempts,
            String leaseOwner) {
    }

    public record DeliveryContext(
            DeliveryClaim claim,
            EventFact event,
            Subscription subscription,
            Instant leaseExpiresAt) {
    }

    public record NotifyHumanSpec(
            TriggerTypes.RecipientSelector selector,
            String title,
            String body) {
    }

    public record HumanNotification(
            UUID id,
            UUID workspaceId,
            UUID recipientUserId,
            UUID sourceEventId,
            UUID deliveryId,
            String title,
            String body,
            Instant createdAt) {
    }

    public record NotificationHint(
            String userId,
            String notificationId,
            String workspaceId) {
    }

    public record DeliveryView(
            UUID id,
            UUID eventId,
            UUID subscriptionId,
            TriggerTypes.ActionKind actionKind,
            TriggerTypes.DeliveryStatus status,
            int attempts,
            Instant nextAttemptAt,
            String lastError,
            Instant deadLetterAt,
            String leaseOwner,
            Instant leaseExpiresAt,
            String resultRef) {
    }

    public record EventView(
            UUID id,
            String eventKey,
            TriggerTypes.EventType type,
            UUID workspaceId,
            Instant occurredAt,
            Instant fanoutAt,
            int automationDepth) {
    }

    public record SubscriptionView(
            UUID id,
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            TriggerTypes.ActionKind actionKind,
            boolean enabled,
            int revision,
            List<String> filterKeys) {
    }

    public record HumanNotificationView(
            UUID id,
            UUID recipientUserId,
            UUID deliveryId,
            String title,
            Instant createdAt,
            Instant readAt) {
    }
}
