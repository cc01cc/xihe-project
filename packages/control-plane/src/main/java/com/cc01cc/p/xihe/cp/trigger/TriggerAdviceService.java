package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Executes durable {@code advice} deliveries for the five guard input events.
 *
 * <p>The automation worker deliberately ignores this handler kind. An advice delivery has exactly
 * one bounded attempt: success, timeout, exception and an empty/ask result all settle durably,
 * and only a presented allow/deny patches the approval summary. No retry, ChatRun, Session or
 * Workspace Job is created here.</p>
 *
 * <p>task-1912 adds the three assembled-surface facts ({@code run.context.assembled},
 * {@code tool.surface.assembled}, {@code skill.surface.assembled}). Their advice is evaluated from
 * the event payload itself, and a presented allow may <b>apply</b> a narrowing when the guard holds
 * a central-group configure grant: the before/after pair is persisted once in
 * {@code guard_surface_applications} (revertible, unique per delivery) and the delivery settles as
 * {@code advice:apply:<surface>}. Anything else — ask, deny, no grant, a widening recommendation or
 * an exception — settles as advice only and leaves the run untouched.</p>
 */
@Component
public class TriggerAdviceService {

    private static final Logger logger = LoggerFactory.getLogger(TriggerAdviceService.class);

    private final JdbcTemplate jdbc;
    private final TriggerDeliveryStore deliveries;
    private final TriggerAdvicePort advice;
    private final AssembledSurfaceAdviceExecutor assembled;
    private final TransactionTemplate transaction;
    private final long timeoutMillis;
    private final int batchSize;
    /** H2 is the Java-lifecycle lane: the delivery claim SQL is PostgreSQL-only. */
    private final boolean h2;
    private final String leaseOwner = "advice-" + UUID.randomUUID();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public TriggerAdviceService(
            JdbcTemplate jdbc,
            TriggerDeliveryStore deliveries,
            TriggerAdvicePort advice,
            GuardApplyPort apply,
            GuardSurfaceApplyStore applyStore,
            PlatformTransactionManager transactionManager,
            @Value("${cp.trigger.advice-timeout-ms:2000}") long timeoutMillis,
            @Value("${cp.trigger.advice-batch-size:20}") int batchSize) {
        this.jdbc = jdbc;
        this.deliveries = deliveries;
        this.advice = advice;
        this.h2 = isH2(jdbc);
        this.transaction = new TransactionTemplate(transactionManager);
        this.assembled = new AssembledSurfaceAdviceExecutor(jdbc, deliveries, advice, apply,
                applyStore, transactionManager, leaseOwner);
        this.timeoutMillis = Math.max(1L, timeoutMillis);
        this.batchSize = Math.max(1, batchSize);
    }

    /**
     * Approval-only fixture form (task-1709/1911 tests construct it directly). The assembled path
     * is present but has no guard side wired, so every assembled delivery settles as advice.
     */
    public TriggerAdviceService(JdbcTemplate jdbc, TriggerDeliveryStore deliveries,
                                TriggerAdvicePort advice,
                                PlatformTransactionManager transactionManager,
                                long timeoutMillis, int batchSize) {
        this(jdbc, deliveries, advice, GuardApplyPort.unavailable(), null, transactionManager,
                timeoutMillis, batchSize);
    }

    @Scheduled(fixedDelayString = "${cp.trigger.advice-interval-ms:250}",
            initialDelayString = "${cp.trigger.advice-initial-delay-ms:1000}")
    public void sweep() {
        // V224's lease claim uses FOR UPDATE SKIP LOCKED / UPDATE ... FROM ... RETURNING, which H2
        // does not parse. The H2 lane has no production advice deliveries to drain; keep the
        // schedule quiet instead of logging a repeating BadSqlGrammarException that can surface as
        // an unrelated 500 on the MCP path.
        if (h2) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException failure) {
            logger.error("[TRIGGER] event=advice_sweep_failed failureType={}",
                    failure.getClass().getSimpleName(), failure);
        }
    }

    /** Visible for targeted tests and the future admin drain entry. */
    public int runOnce() {
        recoverExpiredLeases();
        List<UUID> claimed = claimDue();
        if (claimed.isEmpty()) {
            return 0;
        }

        List<Future<String>> futures = new ArrayList<>(claimed.size());
        for (UUID deliveryId : claimed) {
            futures.add(executor.submit(() -> execute(deliveryId)));
        }
        int completed = 0;
        for (int index = 0; index < futures.size(); index++) {
            Future<String> future = futures.get(index);
            UUID deliveryId = claimed.get(index);
            try {
                future.get(timeoutMillis, TimeUnit.MILLISECONDS);
                completed++;
            } catch (TimeoutException timeout) {
                future.cancel(true);
                finishAsk(deliveryId, "advice:ask:timeout", "advice deadline exceeded");
                completed++;
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                finishAsk(deliveryId, "advice:ask:error",
                        "advice failed: " + cause.getClass().getSimpleName());
                completed++;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                finishAsk(deliveryId, "advice:ask:interrupted", "advice executor interrupted");
                for (int remaining = index + 1; remaining < futures.size(); remaining++) {
                    futures.get(remaining).cancel(true);
                    finishAsk(claimed.get(remaining), "advice:ask:interrupted",
                            "advice executor interrupted");
                }
                return completed;
            }
        }
        return completed;
    }

    private void recoverExpiredLeases() {
        jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'succeeded',
                    result_ref = 'advice:ask:lease_expired',
                    last_error = 'advice lease expired; default ask',
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    finished_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP
                WHERE handler_kind = 'advice'
                  AND status = 'leased'
                  AND lease_expires_at < CURRENT_TIMESTAMP
                """);
    }

    private List<UUID> claimDue() {
        return jdbc.query("""
                WITH picked AS (
                    SELECT id
                    FROM trigger_deliveries
                    WHERE handler_kind = 'advice'
                      AND action_kind = 'advise'
                      AND status = 'pending'
                      AND attempts < 1
                      AND next_attempt_at <= CURRENT_TIMESTAMP
                    ORDER BY next_attempt_at, created_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE trigger_deliveries d
                SET status = 'leased',
                    attempts = d.attempts + 1,
                    lease_owner = ?,
                    lease_expires_at =
                        CURRENT_TIMESTAMP + (?::double precision * INTERVAL '1 millisecond'),
                    started_at = COALESCE(d.started_at, CURRENT_TIMESTAMP),
                    updated_at = CURRENT_TIMESTAMP
                FROM picked
                WHERE d.id = picked.id
                RETURNING d.id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                batchSize, leaseOwner, timeoutMillis);
    }

    private String execute(UUID deliveryId) {
        Optional<TriggerRecords.DeliveryContext> loaded = deliveries.loadContext(deliveryId);
        if (loaded.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:context_missing", "delivery context missing");
            return null;
        }
        TriggerRecords.DeliveryContext context = loaded.get();
        TriggerRecords.Subscription subscription = context.subscription();
        TriggerRecords.EventFact event = context.event();
        if (!subscription.enabled()) {
            finishCancelled(deliveryId, "subscription_disabled");
            return null;
        }
        if (subscription.handlerKind() != TriggerTypes.HandlerKind.ADVICE
                || subscription.actionKind() != TriggerTypes.ActionKind.ADVISE) {
            finishAsk(deliveryId, "advice:ask:invalid_subscription",
                    "delivery is not an advice subscription");
            return null;
        }
        String advisorKind = subscription.actionSpec().path("advisorKind").asText("");
        if (advisorKind.isBlank()) {
            finishAsk(deliveryId, "advice:ask:advisor_kind_missing",
                    "advice subscription has no advisorKind");
            return null;
        }
        if (!advice.hasAdvisor(advisorKind)) {
            finishAsk(deliveryId, "advice:ask:advisor_unregistered",
                    "advisor kind is not registered");
            return null;
        }
        UUID principalId = subscription.ownerPrincipalId();
        UUID workspaceId = event.workspaceId();
        if (!"agent".equals(subscription.ownerPrincipalKind())
                || !principalActive(principalId)
                || !workspaceBound(principalId, workspaceId)) {
            finishAsk(deliveryId, "advice:ask:owner_unavailable",
                    "advice owner has no active workspace binding");
            return null;
        }
        if (subscription.eventType() != TriggerTypes.EventType.APPROVAL_REQUESTED) {
            assembled.execute(deliveryId, context, advisorKind, this::finishAsk);
            return null;
        }
        JsonNode payload = event.payload();
        String requestId = payload.path("requestId").asText("");
        String sessionId = payload.path("sessionId").asText("");
        Optional<UUID> participantId = participant(sessionId, principalId);
        if (participantId.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:not_participant",
                    "advice owner is not an active session participant");
            return null;
        }
        Optional<TriggerAdvicePort.ApprovalView> approval = advice.findApproval(requestId);
        if (approval.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:approval_missing",
                    "approval row no longer exists");
            return null;
        }
        TriggerAdvicePort.AdviceEvaluation evaluation;
        try {
            evaluation = advice.evaluate(approval.get(), participantId.get(), workspaceId,
                    advisorKind);
        } catch (RuntimeException failure) {
            finishAsk(deliveryId, "advice:ask:error",
                    "advice failed: " + failure.getClass().getSimpleName());
            return null;
        }
        if (!evaluation.presented()) {
            finishAsk(deliveryId, "advice:ask:" + advisorKind, "advisor returned ask");
            return null;
        }
        return applyAdvice(deliveryId, requestId, advisorKind, evaluation);
    }

    /**
     * task-1911: patches the approval summary with presented verdicts. Kept separate from the
     * assembled path because only an approval row has a {@code policy_summary} to merge into.
     */
    private String applyAdvice(UUID deliveryId, String requestId, String advisorKind,
                               TriggerAdvicePort.AdviceEvaluation evaluation) {
        String result = transaction.execute(status -> {
            if (!leaseStillOwned(deliveryId)) {
                return null;
            }
            List<ApprovalState> rows = jdbc.query("""
                    SELECT state, policy_summary
                    FROM approval_requests
                    WHERE request_id = ?
                    FOR UPDATE
                    """, (rs, rowNum) -> new ApprovalState(
                    rs.getString("state"), rs.getString("policy_summary")),
                    UUID.fromString(requestId));
            if (rows.isEmpty()) {
                deliveries.markSucceeded(deliveryId, leaseOwner,
                        "advice:ask:approval_missing", Instant.now());
                return "advice:ask:approval_missing";
            }
            ApprovalState approval = rows.getFirst();
            if (!"pending".equals(approval.state())) {
                deliveries.markSucceeded(deliveryId, leaseOwner,
                        "advice:ask:approval_not_pending", Instant.now());
                return "advice:ask:approval_not_pending";
            }
            String merged = evaluation.mergePolicySummary(
                    approval.policySummary(), Instant.now());
            boolean changed = merged != null && !merged.equals(approval.policySummary());
            if (changed) {
                jdbc.update("""
                        UPDATE approval_requests
                        SET policy_summary = ?, updated_at = CURRENT_TIMESTAMP
                        WHERE request_id = ?
                        """, merged, UUID.fromString(requestId));
            }
            String resultRef = changed
                    ? "advice:patch:" + advisorKind
                    : "advice:presented:" + advisorKind;
            deliveries.markSucceeded(deliveryId, leaseOwner, resultRef, Instant.now());
            return resultRef;
        });
        return result;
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

    private boolean principalActive(UUID principalId) {
        return !jdbc.query("""
                        SELECT 1
                        FROM agent_principals
                        WHERE id = ? AND disabled_at IS NULL
                        """, (rs, rowNum) -> Boolean.TRUE, principalId).isEmpty();
    }

    private boolean workspaceBound(UUID principalId, UUID workspaceId) {
        return !jdbc.query("""
                        SELECT 1
                        FROM workspace_agents
                        WHERE principal_id = ? AND workspace_id = ?
                        """, (rs, rowNum) -> Boolean.TRUE, principalId, workspaceId).isEmpty();
    }

    private Optional<UUID> participant(String sessionId, UUID principalId) {
        try {
            return jdbc.query("""
                            SELECT id
                            FROM session_participants
                            WHERE session_id = ?
                              AND principal_kind = 'AGENT'
                              AND principal_id = ?
                              AND disabled_at IS NULL
                            """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                    UUID.fromString(sessionId), principalId).stream().findFirst();
        } catch (IllegalArgumentException invalidSession) {
            return Optional.empty();
        }
    }

    private void finishAsk(UUID deliveryId, String resultRef, String detail) {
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
                """, resultRef, truncate(detail), deliveryId, leaseOwner);
    }

    private void finishCancelled(UUID deliveryId, String reason) {
        deliveries.markCancelled(deliveryId, leaseOwner, reason, Instant.now());
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= 1000) {
            return value;
        }
        return value.substring(0, 1000);
    }

    private static boolean isH2(JdbcTemplate jdbc) {
        try (var connection = jdbc.getDataSource().getConnection()) {
            return "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        } catch (SQLException unavailable) {
            return false;
        }
    }

    private record ApprovalState(String state, String policySummary) {
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

}
