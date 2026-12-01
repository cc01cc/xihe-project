package com.cc01cc.p.xihe.cp.trigger;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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

    /**
     * D-1980: the causal context carried by an automation-created run/job.
     * {@code automationDepth} is the depth of the object itself (root event = 1).
     */
    public record Origin(UUID rootEventId, UUID causationEventId, int automationDepth) {

        public static Origin fromEvent(EventFact event) {
            UUID root = event.rootEventId() != null ? event.rootEventId() : event.id();
            return new Origin(root, event.id(), event.automationDepth() + 1);
        }

        public static Origin fromJson(com.fasterxml.jackson.databind.JsonNode node) {
            if (node == null || node.isNull() || node.isMissingNode()) {
                return new Origin(null, null, 0);
            }
            try {
                return new Origin(
                        parseUuid(node.path("rootEventId").asText(null)),
                        parseUuid(node.path("causationEventId").asText(null)),
                        Math.max(0, node.path("automationDepth").asInt(0)));
            } catch (RuntimeException malformed) {
                throw new IllegalArgumentException("stored triggerContext is invalid", malformed);
            }
        }

        public ObjectNode toJson() {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            if (rootEventId != null) {
                node.put("rootEventId", rootEventId.toString());
            }
            if (causationEventId != null) {
                node.put("causationEventId", causationEventId.toString());
            }
            node.put("automationDepth", automationDepth);
            return node;
        }

        private static UUID parseUuid(String value) {
            return value == null || value.isBlank() ? null : UUID.fromString(value);
        }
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
