package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.event.TriggerWebhookScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * Commits event fan-out as one transaction per bounded batch.
 *
 * <p>The event row is locked with {@code SKIP LOCKED}; delivery inserts and {@code fanout_at}
 * commit together. A crash rolls the whole batch back, so no event can be silently lost between
 * "marked fan-out" and "deliveries written".</p>
 */
@Component
public class TriggerFanoutService {

    private static final Logger logger = LoggerFactory.getLogger(TriggerFanoutService.class);

    private final TriggerEventStore events;
    private final TriggerDeliveryStore deliveries;
    private final TriggerWebhookScope webhookScope;
    private final TransactionTemplate transaction;
    private final int batchSize;

    @org.springframework.beans.factory.annotation.Autowired
    public TriggerFanoutService(TriggerEventStore events,
                                TriggerDeliveryStore deliveries,
                                PlatformTransactionManager transactionManager,
                                @Value("${cp.trigger.fanout-batch-size:100}") int batchSize,
                                TriggerWebhookScope webhookScope) {
        this.events = events;
        this.deliveries = deliveries;
        this.webhookScope = webhookScope;
        this.transaction = new TransactionTemplate(transactionManager);
        this.batchSize = batchSize;
    }

    /** Keeps legacy tests and the notification-only fixture constructible without the webhook slice. */
    public TriggerFanoutService(TriggerEventStore events,
                                TriggerDeliveryStore deliveries,
                                PlatformTransactionManager transactionManager,
                                int batchSize) {
        this(events, deliveries, transactionManager, batchSize, null);
    }

    @Scheduled(fixedDelayString = "${cp.trigger.fanout-interval-ms:1000}",
            initialDelayString = "${cp.trigger.fanout-initial-delay-ms:30000}")
    public void fanOut() {
        try {
            int count = fanOutOnce();
            if (count > 0) {
                logger.debug("[TRIGGER] event=fanout_batch events={}", count);
            }
        } catch (RuntimeException failure) {
            logger.error("[TRIGGER] event=fanout_failed failureType={}",
                    failure.getClass().getSimpleName(), failure);
        }
    }

    /** Visible for targeted tests and the future admin replay path. */
    public int fanOutOnce() {
        Integer count = transaction.execute(status -> {
            List<TriggerRecords.EventFact> batch = events.lockUnfanned(batchSize);
            for (TriggerRecords.EventFact event : batch) {
                List<TriggerRecords.Subscription> subscriptions =
                        deliveries.findEnabledFor(event.workspaceId(), event.type(),
                                event.occurredAt());
                for (TriggerRecords.Subscription subscription : subscriptions) {
                    if ((event.type() != TriggerTypes.EventType.WEBHOOK_RECEIVED
                            || webhookScope != null && webhookScope.matches(event, subscription))
                            && TriggerFilterMatcher.matches(subscription, event)) {
                        deliveries.insertDelivery(event.id(), subscription);
                    }
                }
                events.markFanout(event.id(), Instant.now());
            }
            return batch.size();
        });
        return count == null ? 0 : count;
    }
}
