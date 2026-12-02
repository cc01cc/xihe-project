package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Executes one claimed delivery and finalizes its state in the same transaction as its effect. */
@Service
public class TriggerDeliveryActionService {

    private static final Logger logger =
            LoggerFactory.getLogger(TriggerDeliveryActionService.class);

    private final TriggerDeliveryStore deliveries;
    private final TriggerActionExecutor actions;
    private final TriggerNotificationHintPort hints;
    private final AuditLogger audit;

    public TriggerDeliveryActionService(TriggerDeliveryStore deliveries,
                                        TriggerActionExecutor actions,
                                        TriggerNotificationHintPort hints,
                                        AuditLogger audit) {
        this.deliveries = deliveries;
        this.actions = actions;
        this.hints = hints;
        this.audit = audit;
    }

    @Transactional
    public void executeClaimed(TriggerRecords.DeliveryClaim claim) {
        TriggerRecords.DeliveryContext context = deliveries.loadContext(claim.id())
                .orElseThrow(() -> new IllegalStateException("TRIGGER_DELIVERY_NOT_FOUND"));
        if (!claim.leaseOwner().equals(context.claim().leaseOwner())
                || context.leaseExpiresAt() == null
                || !context.leaseExpiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("TRIGGER_LEASE_LOST");
        }
        if (!context.subscription().enabled()) {
            deliveries.markCancelled(claim.id(), claim.leaseOwner(), "subscription_disabled",
                    Instant.now());
            return;
        }
        if (context.event().automationDepth() > 4) {
            finalizeTerminal(claim, context, TriggerActionExecutor.ActionOutcome.deadLetter(
                    "automation_depth_exceeded", "automationDepth must be at most 4"));
            return;
        }
        TriggerActionExecutor.ActionOutcome outcome = actions.execute(context);
        finalizeTerminal(claim, context, outcome);
    }

    /** Called by the worker when the action/service throws before it could settle the row. */
    @Transactional
    public void recordFailure(TriggerRecords.DeliveryClaim claim, Throwable failure) {
        String code = failure == null ? "unknown_error" : failure.getClass().getSimpleName();
        String detail = failure == null || failure.getMessage() == null
                ? code : failure.getMessage();
        Instant now = Instant.now();
        UUID workspaceId = deliveries.loadContext(claim.id())
                .map(context -> context.event().workspaceId())
                .orElse(null);
        if (claim.attempts() >= TriggerDeliveryStore.MAX_ATTEMPTS) {
            markDeadLetter(claim, workspaceId, code, detail, now);
        } else {
            deliveries.markRetry(claim.id(), claim.leaseOwner(), code + ": " + detail,
                    nextAttempt(now, claim.attempts()));
        }
    }

    private void finalizeTerminal(TriggerRecords.DeliveryClaim claim,
                                  TriggerRecords.DeliveryContext context,
                                  TriggerActionExecutor.ActionOutcome outcome) {
        Instant now = Instant.now();
        switch (outcome.outcome()) {
            case SUCCEEDED -> {
                if (!deliveries.markSucceeded(claim.id(), claim.leaseOwner(),
                        outcome.resultRef(), now)) {
                    throw new IllegalStateException("TRIGGER_LEASE_LOST");
                }
                registerHints(outcome.hints());
            }
            case RETRYABLE -> {
                if (claim.attempts() >= TriggerDeliveryStore.MAX_ATTEMPTS) {
                    markDeadLetter(claim, context.event().workspaceId(), outcome.failureCode(),
                            outcome.failureDetail(), now);
                } else {
                    deliveries.markRetry(claim.id(), claim.leaseOwner(),
                            failure(outcome), nextAttempt(now, claim.attempts()));
                }
            }
            case DEAD_LETTER -> markDeadLetter(claim, context.event().workspaceId(),
                    outcome.failureCode(), outcome.failureDetail(), now);
            case TARGET_GONE -> {
                deliveries.markCancelled(claim.id(), claim.leaseOwner(),
                        failure(outcome), now);
            }
        }
    }

    private void markDeadLetter(TriggerRecords.DeliveryClaim claim, UUID workspaceId,
                                String code, String detail, Instant now) {
        if (!deliveries.markDeadLetter(claim.id(), claim.leaseOwner(), code + ": " + detail, now)) {
            logger.debug("[TRIGGER] event=delivery_dead_letter_lost deliveryId={}", claim.id());
            return;
        }
        audit.recordDurableChange(null, workspaceId == null ? null : workspaceId.toString(),
                "trigger_delivery_dead_letter", "trigger",
                claim.id().toString(), "code=" + code);
    }

    private void registerHints(List<TriggerRecords.NotificationHint> notificationHints) {
        if (notificationHints.isEmpty()) {
            return;
        }
        List<TriggerRecords.NotificationHint> safe = List.copyOf(notificationHints);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            publishHints(safe);
                        }
                    });
            return;
        }
        publishHints(safe);
    }

    private void publishHints(List<TriggerRecords.NotificationHint> notificationHints) {
        for (TriggerRecords.NotificationHint hint : notificationHints) {
            try {
                hints.publish(hint);
            } catch (RuntimeException failure) {
                logger.warn("[TRIGGER] event=notification_hint_failed notificationId={} "
                                + "failureType={}", hint.notificationId(),
                        failure.getClass().getSimpleName());
            }
        }
    }

    private static String failure(TriggerActionExecutor.ActionOutcome outcome) {
        String code = outcome.failureCode() == null ? "action_failed" : outcome.failureCode();
        String detail = outcome.failureDetail() == null ? "" : outcome.failureDetail();
        return code + ": " + detail;
    }

    static Instant nextAttempt(Instant now, int attempts) {
        int exponent = Math.max(0, Math.min(8, attempts - 1));
        long seconds = Math.min(300L, 2L << exponent);
        return now.plus(Duration.ofSeconds(seconds));
    }
}
