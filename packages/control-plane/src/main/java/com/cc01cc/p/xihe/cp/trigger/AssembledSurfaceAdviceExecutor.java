package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.GuardSurfaceWire;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1912: the assembled-surface half of {@link TriggerAdviceService}.
 *
 * <p>Extracted (not copied) from the service when the file crossed the 500-line Checkstyle
 * ceiling: the approval-advice path and the assembled path share only the delivery store and the
 * lease owner, and keeping them in one class made two independent settlement policies read as one.
 * Both still run under the same bounded-attempt worker; this class owns evaluation, presentation
 * and the apply record, and the caller owns leasing and sweep.</p>
 *
 * <p>Settlement is exactly once. A presented allow may apply only when
 * {@link GuardApplyPort#prepare} answers yes (central-group configure grant + a narrowing that
 * cannot widen authority); an ask, a deny, a missing grant, a widening recommendation or an
 * exception all settle as advice and never touch the run.</p>
 */
final class AssembledSurfaceAdviceExecutor {

    private static final Logger logger =
            LoggerFactory.getLogger(AssembledSurfaceAdviceExecutor.class);

    /** Callback into the owner's single settlement path for {@code advice:ask:*}. */
    interface Asker {
        void finishAsk(UUID deliveryId, String resultRef, String detail);
    }

    private final JdbcTemplate jdbc;
    private final TriggerDeliveryStore deliveries;
    private final TriggerAdvicePort advice;
    private final GuardApplyPort apply;
    private final GuardSurfaceApplyStore applyStore;
    private final TransactionTemplate transaction;
    private final String leaseOwner;

    AssembledSurfaceAdviceExecutor(JdbcTemplate jdbc, TriggerDeliveryStore deliveries,
                                   TriggerAdvicePort advice, GuardApplyPort apply,
                                   GuardSurfaceApplyStore applyStore,
                                   PlatformTransactionManager transactionManager,
                                   String leaseOwner) {
        this.jdbc = jdbc;
        this.deliveries = deliveries;
        this.advice = advice;
        this.apply = apply == null ? GuardApplyPort.unavailable() : apply;
        this.applyStore = applyStore;
        this.transaction = new TransactionTemplate(transactionManager);
        this.leaseOwner = leaseOwner;
    }

    /** Evaluates one assembled delivery; settles ask / presented / apply on the delivery row. */
    void execute(UUID deliveryId, TriggerRecords.DeliveryContext context, String advisorKind,
                 Asker asker) {
        TriggerRecords.EventFact event = context.event();
        String eventType = event.type().wireName();
        if (!isAssembledEvent(event.type())) {
            asker.finishAsk(deliveryId, "advice:ask:event_not_advice",
                    "event type is not an assembled guard fact");
            return;
        }
        if (event.payload() == null || !event.payload().isObject()
                || event.payload().path("runId").asText("").isBlank()) {
            asker.finishAsk(deliveryId, "advice:ask:payload_invalid",
                    "assembled fact has no run id");
            return;
        }
        UUID sessionId = parseUuid(event.payload().path("sessionId").asText(""));
        UUID runId = parseUuid(event.payload().path("runId").asText(""));
        if (sessionId == null || runId == null || event.workspaceId() == null) {
            asker.finishAsk(deliveryId, "advice:ask:identity_invalid",
                    "assembled fact identity is not a UUID");
            return;
        }
        TriggerAdvicePort.AdviceEvaluation evaluation;
        try {
            evaluation = advice.evaluateAssembled(
                    eventType, event.payload(), sessionId, runId,
                    context.subscription().ownerPrincipalId(), event.workspaceId(), advisorKind);
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=assembled_advice_failed deliveryId={}"
                            + " failureType={}", deliveryId,
                    failure.getClass().getSimpleName());
            asker.finishAsk(deliveryId, "advice:ask:error",
                    "advice failed: " + failure.getClass().getSimpleName());
            return;
        }
        if (!evaluation.presented() || evaluation.decision() == null) {
            asker.finishAsk(deliveryId, "advice:ask:" + advisorKind, "advisor returned ask");
            return;
        }
        String verdict = evaluation.decision().verdict();
        String recommendation = recommendationOf(evaluation.decision().reason());
        GuardApplyPort.Prepared prepared = apply.prepare(
                context, advisorKind, recommendation, (ObjectNode) event.payload());
        if (!prepared.apply() || prepared.after() == null || prepared.before() == null) {
            finishPresented(deliveryId, eventType, verdict, advisorKind, prepared.reason());
            return;
        }
        recordApply(deliveryId, context, advisorKind, eventType, sessionId, runId, prepared);
    }

    private void recordApply(UUID deliveryId, TriggerRecords.DeliveryContext context,
                             String advisorKind, String eventType, UUID sessionId, UUID runId,
                             GuardApplyPort.Prepared prepared) {
        String surface = GuardSurfaceWire.surfaceOf(eventType);
        transaction.executeWithoutResult(status -> {
            if (!leaseStillOwned(deliveryId)) {
                return;
            }
            Optional<GuardSurfaceApplyRecord> row = applyStore.insert(new GuardSurfaceApplyRecord(
                    null,
                    context.event().workspaceId(),
                    runId,
                    sessionId,
                    deliveryId,
                    context.subscription().ownerPrincipalId(),
                    advisorKind,
                    surface,
                    eventType,
                    prepared.grantRefs(),
                    prepared.before(),
                    prepared.after(),
                    GuardSurfaceApplyRecord.STATUS_APPLIED,
                    prepared.reason(),
                    null,
                    null));
            String resultRef = row.isPresent()
                    ? "advice:apply:" + surface
                    : "advice:apply:duplicate:" + surface;
            deliveries.markSucceeded(deliveryId, leaseOwner, resultRef, Instant.now());
        });
    }

    private void finishPresented(UUID deliveryId, String eventType, String verdict,
                                 String advisorKind, String reason) {
        String token = "deny".equals(verdict) ? "deny" : "presented";
        String resultRef = "advice:" + token + ":" + advisorKind;
        jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'succeeded',
                    result_ref = ?,
                    last_error = ?,
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    finished_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                  AND status = 'leased'
                  AND lease_owner = ?
                """, resultRef, truncate("surface=" + eventType + " reason=" + reason),
                deliveryId, leaseOwner);
    }

    private boolean leaseStillOwned(UUID deliveryId) {
        return !jdbc.query("""
                        SELECT 1
                        FROM trigger_deliveries
                        WHERE id = ?
                          AND status = 'leased'
                          AND lease_owner = ?
                          AND lease_expires_at >= CURRENT_TIMESTAMP
                        FOR UPDATE
                        """, (rs, rowNum) -> Boolean.TRUE, deliveryId, leaseOwner).isEmpty();
    }

    /** The advisors prefix their reason with the recommendation ("narrow: ..."). */
    static String recommendationOf(String reason) {
        if (reason == null) {
            return "";
        }
        int colon = reason.indexOf(':');
        return (colon < 0 ? reason : reason.substring(0, colon)).strip()
                .toLowerCase(Locale.ROOT);
    }

    static boolean isAssembledEvent(TriggerTypes.EventType type) {
        return type == TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED
                || type == TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED
                || type == TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED;
    }

    private static UUID parseUuid(String value) {
        try {
            return value == null || value.isBlank() ? null : UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= 1000) {
            return value;
        }
        return value.substring(0, 1000);
    }
}
