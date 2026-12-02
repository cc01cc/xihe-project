package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * P0 action: durable human notification only. It does not create a run, job or second inbox row.
 */
@Component
public class TriggerNotifyHumanAction {

    private final HumanNotificationStore notifications;
    private final TriggerRecipientResolver recipients;

    public TriggerNotifyHumanAction(HumanNotificationStore notifications,
                                    TriggerRecipientResolver recipients) {
        this.notifications = notifications;
        this.recipients = recipients;
    }

    public TriggerActionExecutor.ActionOutcome execute(
            TriggerRecords.DeliveryContext context) {
        if (context.subscription().actionKind() != TriggerTypes.ActionKind.NOTIFY_HUMAN) {
            return TriggerActionExecutor.ActionOutcome.deadLetter("action_not_implemented",
                    context.subscription().actionKind().wireName()
                            + " is not executable by the P0 foundation");
        }
        if (!recipients.ownerCanRead(context)) {
            return TriggerActionExecutor.ActionOutcome.deadLetter("forbidden",
                    "subscription owner can no longer read the source");
        }
        TriggerRecords.NotifyHumanSpec spec;
        try {
            spec = TriggerValidation.notifyHumanSpec(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return TriggerActionExecutor.ActionOutcome.deadLetter("invalid_action_spec",
                    invalid.getMessage());
        }
        List<UUID> targets = recipients.resolve(spec.selector(), context);
        if (targets.isEmpty()) {
            return TriggerActionExecutor.ActionOutcome.targetGone(
                    "selector " + spec.selector().wireName() + " resolved no readable human");
        }
        List<TriggerRecords.NotificationHint> hints = new ArrayList<>();
        for (UUID recipient : targets) {
            UUID notificationId = notifications.insertOrGet(context.event().workspaceId(),
                    recipient, context.event().id(), context.claim().id(), spec.title(), spec.body());
            hints.add(new TriggerRecords.NotificationHint(recipient.toString(),
                    notificationId.toString(), context.event().workspaceId().toString()));
        }
        return TriggerActionExecutor.ActionOutcome.succeeded(
                "notification:" + context.claim().id(), List.copyOf(hints));
    }
}
