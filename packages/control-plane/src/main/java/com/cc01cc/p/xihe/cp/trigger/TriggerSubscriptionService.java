package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Management operations for subscriptions and deliveries; callers provide their own auth gate. */
@Service
public class TriggerSubscriptionService {

    public record SubscriptionView(
            UUID id,
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            String eventType,
            ObjectNode filter,
            String handlerKind,
            String actionKind,
            ObjectNode actionSpec,
            boolean enabled,
            Instant enabledSince,
            int revision,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {

        static SubscriptionView of(TriggerRecords.Subscription row) {
            return new SubscriptionView(row.id(), row.workspaceId(), row.ownerPrincipalKind(),
                    row.ownerPrincipalId(), row.eventType().wireName(),
                    TriggerJson.objectNode(row.filter()), row.handlerKind().wireName(),
                    row.actionKind().wireName(), TriggerJson.objectNode(row.actionSpec()),
                    row.enabled(), row.enabledSince(), row.revision(),
                    row.createdByPrincipalKind(), row.createdByPrincipalId());
        }
    }

    private final TriggerDeliveryStore deliveries;
    private final TriggerEventStore events;
    private final AuditLogger audit;
    private final WorkspaceService workspaces;
    private final RequesterAuthority requesterAuthority;
    private final HumanNotificationStore notifications;
    private final JdbcTemplate jdbc;

    @Autowired
    public TriggerSubscriptionService(TriggerDeliveryStore deliveries, TriggerEventStore events,
                                      AuditLogger audit, WorkspaceService workspaces,
                                      RequesterAuthority requesterAuthority,
                                      HumanNotificationStore notifications, JdbcTemplate jdbc) {
        this.deliveries = deliveries;
        this.events = events;
        this.audit = audit;
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    /** Retained for the P0 notification-only fixture and service-level tests. */
    TriggerSubscriptionService(TriggerDeliveryStore deliveries, TriggerEventStore events,
                               AuditLogger audit) {
        this(deliveries, events, audit, null, null, null, null);
    }

    @Transactional
    public SubscriptionView createForCaller(
            UUID workspaceId,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec) {
        String ownerKind = normalizeOwnerKind(ownerPrincipalKind);
        UUID ownerId = ownerPrincipalId == null ? callerId : ownerPrincipalId;
        requireOwnerAuthority(workspaceId, callerId, ownerKind, ownerId);
        requireAutomationAction(actionKind);
        TriggerRecords.Subscription row = create(workspaceId, ownerKind, ownerId, eventType,
                TriggerJson.objectNode(filter), TriggerTypes.requiredHandler(actionKind),
                actionKind, actionSpec, "user", callerId);
        return SubscriptionView.of(row);
    }

    @Transactional(readOnly = true)
    public List<SubscriptionView> listForCaller(UUID workspaceId, UUID callerId) {
        requireWorkspace(workspaceId, callerId);
        boolean manage = holds(callerId, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE, workspaceId);
        if (!manage && !holds(callerId, ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE, workspaceId)) {
            throw forbidden("AUTOMATION_SELF_MANAGE or AUTOMATION_MANAGE is required");
        }
        if (jdbc == null) {
            List<SubscriptionView> views = new ArrayList<>();
            deliveries.recentSubscriptions(workspaceId, 500).stream()
                    .filter(view -> TriggerTypes.requiredHandler(view.actionKind())
                            == TriggerTypes.HandlerKind.AUTOMATION)
                    .filter(view -> manage || (callerId.equals(view.ownerPrincipalId())
                            && "user".equals(view.ownerPrincipalKind())))
                    .forEach(view -> deliveries.findSubscription(view.id())
                            .ifPresent(row -> views.add(SubscriptionView.of(row))));
            return List.copyOf(views);
        }
        String sql = manage
                ? "SELECT * FROM trigger_subscriptions WHERE workspace_id = ? "
                + "AND handler_kind = 'automation' "
                + "ORDER BY created_at DESC LIMIT 500"
                : "SELECT * FROM trigger_subscriptions WHERE workspace_id = ? "
                + "AND handler_kind = 'automation' "
                + "AND owner_principal_kind = 'user' AND owner_principal_id = ? "
                + "ORDER BY created_at DESC LIMIT 500";
        Object[] args = manage
                ? new Object[]{workspaceId}
                : new Object[]{workspaceId, callerId};
        return jdbc.query(sql, (rs, rowNum) -> SubscriptionView.of(mapSubscription(rs)), args)
                .stream().toList();
    }

    @Transactional
    public SubscriptionView updateForCaller(
            UUID workspaceId,
            UUID id,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            Boolean enabled,
            int expectedRevision) {
        TriggerRecords.Subscription existing = deliveries.findSubscription(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TRIGGER_SUBSCRIPTION_NOT_FOUND", "Trigger subscription not found"));
        if (!workspaceId.equals(existing.workspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TRIGGER_SUBSCRIPTION_NOT_FOUND",
                    "Trigger subscription not found");
        }
        requireAutomationSubscription(existing);

        String ownerKind = ownerPrincipalKind == null
                ? existing.ownerPrincipalKind() : normalizeOwnerKind(ownerPrincipalKind);
        UUID ownerId = ownerPrincipalId == null ? existing.ownerPrincipalId() : ownerPrincipalId;
        TriggerTypes.EventType chosenEvent = eventType == null ? existing.eventType() : eventType;
        TriggerTypes.ActionKind chosenAction = actionKind == null
                ? existing.actionKind() : actionKind;
        requireAutomationAction(chosenAction);
        ObjectNode chosenFilter = filter == null
                ? existing.filter() : TriggerJson.objectNode(filter);
        ObjectNode chosenSpec = actionSpec == null
                ? existing.actionSpec() : actionSpec;
        boolean chosenEnabled = enabled == null ? existing.enabled() : enabled;

        requireOwnerAuthority(workspaceId, callerId, ownerKind, ownerId);
        if (!ownerKind.equals(existing.ownerPrincipalKind())
                || !ownerId.equals(existing.ownerPrincipalId())) {
            requireManage(workspaceId, callerId);
        }

        TriggerRecords.Subscription validated = TriggerValidation.requireValidSubscription(
                workspaceId, ownerKind, ownerId, chosenEvent, chosenFilter,
                TriggerTypes.requiredHandler(chosenAction), chosenAction, chosenSpec,
                existing.createdByPrincipalKind(), existing.createdByPrincipalId());
        Instant now = Instant.now();
        int changed = jdbc.update("""
                UPDATE trigger_subscriptions
                SET owner_principal_kind = ?,
                    owner_principal_id = ?,
                    event_type = ?,
                    filter_json = ?::jsonb,
                    handler_kind = ?,
                    action_kind = ?,
                    action_spec = ?::jsonb,
                    enabled = ?,
                    enabled_since = CASE WHEN ? AND NOT enabled THEN ? ELSE enabled_since END,
                    revision = revision + 1,
                    updated_at = ?
                WHERE id = ? AND workspace_id = ? AND revision = ?
                """, ownerKind, ownerId, chosenEvent.wireName(),
                TriggerJson.write(validated.filter()), validated.handlerKind().wireName(),
                chosenAction.wireName(), TriggerJson.write(validated.actionSpec()),
                chosenEnabled, chosenEnabled, TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), id, workspaceId, expectedRevision);
        if (changed != 1) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "TRIGGER_SUBSCRIPTION_REVISION_CONFLICT",
                    "Trigger subscription revision is stale");
        }
        if (!chosenEnabled) {
            deliveries.cancelPendingForSubscription(id, "subscription_disabled");
        }
        TriggerRecords.Subscription updated = deliveries.findSubscription(id).orElseThrow();
        audit("trigger_subscription_updated", workspaceId, callerId, id,
                "revision=" + updated.revision() + " eventType=" + chosenEvent.wireName()
                        + " action=" + chosenAction.wireName() + " enabled=" + chosenEnabled);
        return SubscriptionView.of(updated);
    }

    @Transactional
    public SubscriptionView disableForCaller(UUID workspaceId, UUID id, UUID callerId,
                                             int expectedRevision) {
        TriggerRecords.Subscription existing = deliveries.findSubscription(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TRIGGER_SUBSCRIPTION_NOT_FOUND", "Trigger subscription not found"));
        if (!workspaceId.equals(existing.workspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TRIGGER_SUBSCRIPTION_NOT_FOUND",
                    "Trigger subscription not found");
        }
        requireAutomationSubscription(existing);
        requireOwnerAuthority(workspaceId, callerId, existing.ownerPrincipalKind(),
                existing.ownerPrincipalId());
        TriggerRecords.Subscription updated = setEnabled(id, expectedRevision, false, callerId);
        return SubscriptionView.of(updated);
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

    private void requireOwnerAuthority(UUID workspaceId, UUID callerId, String ownerKind,
                                       UUID ownerId) {
        requireWorkspace(workspaceId, callerId);
        boolean self = "user".equals(ownerKind) && callerId.equals(ownerId);
        String atom = self
                ? ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE
                : ToolFaceRegistry.ACTION_AUTOMATION_MANAGE;
        if (!holds(callerId, atom, workspaceId)) {
            throw forbidden(atom + " is required");
        }
        if ("agent".equals(ownerKind)
                && (notifications == null || !notifications.activeAgent(workspaceId, ownerId))) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    "Agent principal is not active in this workspace");
        }
    }

    private void requireWorkspace(UUID workspaceId, UUID callerId) {
        if (workspaces == null) {
            return;
        }
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
    }

    private void requireManage(UUID workspaceId, UUID callerId) {
        if (!holds(callerId, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE, workspaceId)) {
            throw forbidden("AUTOMATION_MANAGE is required to change the owner");
        }
    }

    private boolean holds(UUID callerId, String atom, UUID workspaceId) {
        return requesterAuthority != null
                && requesterAuthority.holdsActionAtom(callerId, atom, workspaceId);
    }

    private static void requireAutomationAction(TriggerTypes.ActionKind actionKind) {
        if (actionKind == null || actionKind == TriggerTypes.ActionKind.ADVISE) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "advice subscriptions are managed by the approval face, not automation");
        }
    }

    private static void requireAutomationSubscription(TriggerRecords.Subscription row) {
        if (row.handlerKind() != TriggerTypes.HandlerKind.AUTOMATION) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TRIGGER_SUBSCRIPTION_NOT_FOUND",
                    "Trigger subscription not found");
        }
    }

    private static String normalizeOwnerKind(String ownerPrincipalKind) {
        String kind = ownerPrincipalKind == null || ownerPrincipalKind.isBlank()
                ? "user" : ownerPrincipalKind.trim();
        if (!"user".equals(kind) && !"agent".equals(kind)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "ownerPrincipalKind must be user or agent");
        }
        return kind;
    }

    private static CpApiException forbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
    }

    private void audit(String action, UUID workspaceId, UUID actorId, UUID resourceId,
                       String detail) {
        audit.recordDurableChange(actorId == null ? null : actorId.toString(),
                workspaceId == null ? null : workspaceId.toString(), action,
                "trigger", resourceId.toString(), detail);
    }

    private static TriggerRecords.Subscription mapSubscription(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new TriggerRecords.Subscription(
                rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("owner_principal_kind"),
                rs.getObject("owner_principal_id", UUID.class),
                TriggerTypes.EventType.fromWire(rs.getString("event_type")),
                TriggerJson.readObject(rs.getString("filter_json")),
                TriggerTypes.HandlerKind.fromWire(rs.getString("handler_kind")),
                TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                TriggerJson.readObject(rs.getString("action_spec")),
                rs.getBoolean("enabled"),
                TriggerEventStore.instant(rs, "enabled_since"),
                rs.getInt("revision"),
                rs.getString("created_by_principal_kind"),
                rs.getObject("created_by_principal_id", UUID.class));
    }
}
