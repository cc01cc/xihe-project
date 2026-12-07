package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Lease + CAS automation worker. A lease is only a right to execute; every final write rechecks the
 * owner, so an expired worker cannot overwrite a newer attempt.
 */
@Component
public class TriggerDeliveryWorker {

    private static final Logger logger = LoggerFactory.getLogger(TriggerDeliveryWorker.class);

    private final TriggerDeliveryStore deliveries;
    private final TriggerDeliveryActionService actionService;
    private final long leaseMillis;
    private final int batchSize;
    private final String leaseOwner;

    @Autowired
    public TriggerDeliveryWorker(TriggerDeliveryStore deliveries,
                                 TriggerDeliveryActionService actionService,
                                 @Value("${cp.trigger.worker-lease-ms:30000}") long leaseMillis,
                                 @Value("${cp.trigger.worker-batch-size:20}") int batchSize) {
        this(deliveries, actionService, leaseMillis, batchSize,
                "trigger-" + UUID.randomUUID());
    }

    TriggerDeliveryWorker(TriggerDeliveryStore deliveries,
                          TriggerDeliveryActionService actionService,
                          long leaseMillis, int batchSize, String leaseOwner) {
        this.deliveries = deliveries;
        this.actionService = actionService;
        this.leaseMillis = leaseMillis;
        this.batchSize = batchSize;
        this.leaseOwner = leaseOwner;
    }

    @Scheduled(fixedDelayString = "${cp.trigger.worker-interval-ms:1000}",
            initialDelayString = "${cp.trigger.worker-initial-delay-ms:30000}")
    public void poll() {
        try {
            runOnce();
            runDecisionOnce();
        } catch (RuntimeException failure) {
            logger.error("[TRIGGER] event=worker_poll_failed failureType={}",
                    failure.getClass().getSimpleName(), failure);
        }
    }

    /** Visible for targeted tests; returns the number of claimed deliveries. */
    public int runOnce() {
        List<TriggerRecords.DeliveryClaim> claimed =
                deliveries.claimDue(leaseOwner, leaseMillis, batchSize);
        for (TriggerRecords.DeliveryClaim claim : claimed) {
            try {
                actionService.executeClaimed(claim);
            } catch (RuntimeException failure) {
                try {
                    actionService.recordFailure(claim, failure);
                } catch (RuntimeException settleFailure) {
                    logger.error("[TRIGGER] event=delivery_settle_failed deliveryId={} "
                                    + "failureType={}", claim.id(),
                            settleFailure.getClass().getSimpleName(), settleFailure);
                }
            }
        }
        return claimed.size();
    }

    /**
     * task-1913: the decision channel has its own claim predicate. The two worker methods
     * deliberately stay separate: a decision must not be executed by the automation round
     * (different handler/action matrix) and the union query would blur that boundary.
     */
    public int runDecisionOnce() {
        List<TriggerRecords.DeliveryClaim> claimed =
                deliveries.claimDecisionDue(leaseOwner, leaseMillis, batchSize);
        for (TriggerRecords.DeliveryClaim claim : claimed) {
            try {
                actionService.executeClaimed(claim);
            } catch (RuntimeException failure) {
                try {
                    actionService.recordFailure(claim, failure);
                } catch (RuntimeException settleFailure) {
                    logger.error("[TRIGGER] event=decision_settle_failed deliveryId={} "
                                    + "failureType={}", claim.id(),
                            settleFailure.getClass().getSimpleName(), settleFailure);
                }
            }
        }
        return claimed.size();
    }
}
