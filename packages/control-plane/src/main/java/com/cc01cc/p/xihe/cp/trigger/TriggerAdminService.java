package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Internal read surface for operators and targeted tests. It is not a user event source: every
 * action still reloads its authoritative domain object before it runs.
 */
@Service
@Transactional(readOnly = true)
public class TriggerAdminService {

    private final TriggerEventStore events;
    private final TriggerDeliveryStore deliveries;
    private final HumanNotificationStore notifications;

    public TriggerAdminService(TriggerEventStore events, TriggerDeliveryStore deliveries,
                               HumanNotificationStore notifications) {
        this.events = events;
        this.deliveries = deliveries;
        this.notifications = notifications;
    }

    public List<TriggerRecords.EventView> events(UUID workspaceId, int limit) {
        return events.recent(workspaceId, bounded(limit));
    }

    public List<TriggerRecords.DeliveryView> deliveries(UUID workspaceId, int limit) {
        return deliveries.recentDeliveries(workspaceId, bounded(limit));
    }

    public List<TriggerRecords.SubscriptionView> subscriptions(UUID workspaceId, int limit) {
        return deliveries.recentSubscriptions(workspaceId, bounded(limit));
    }

    public List<TriggerRecords.HumanNotificationView> humanNotifications(UUID workspaceId,
                                                                         int limit) {
        return notifications.recent(workspaceId, bounded(limit));
    }

    private static int bounded(int limit) {
        return Math.max(1, Math.min(limit, 500));
    }
}
