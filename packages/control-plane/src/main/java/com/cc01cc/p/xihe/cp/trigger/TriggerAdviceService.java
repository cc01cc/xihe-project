package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.chat.GuardAdviceService;
import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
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
 * Executes durable {@code advice} deliveries for {@code approval.requested}.
 *
 * <p>The automation worker deliberately ignores this handler kind. An advice delivery has exactly
 * one bounded attempt: success, timeout, exception and an empty/ask result all settle durably,
 * and only a presented allow/deny patches the approval summary. No retry, ChatRun, Session or
 * Workspace Job is created here.</p>
 */
@Component
public class TriggerAdviceService {

    private static final Logger logger = LoggerFactory.getLogger(TriggerAdviceService.class);

    private final JdbcTemplate jdbc;
    private final TriggerDeliveryStore deliveries;
    private final GuardAdviceService advice;
    private final HookAdvisorRegistry advisors;
    private final TransactionTemplate transaction;
    private final long timeoutMillis;
    private final int batchSize;
    private final String leaseOwner = "advice-" + UUID.randomUUID();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public TriggerAdviceService(
            JdbcTemplate jdbc,
            TriggerDeliveryStore deliveries,
            GuardAdviceService advice,
            HookAdvisorRegistry advisors,
            PlatformTransactionManager transactionManager,
            @Value("${cp.trigger.advice-timeout-ms:2000}") long timeoutMillis,
            @Value("${cp.trigger.advice-batch-size:20}") int batchSize) {
        this.jdbc = jdbc;
        this.deliveries = deliveries;
        this.advice = advice;
        this.advisors = advisors;
        this.transaction = new TransactionTemplate(transactionManager);
        this.timeoutMillis = Math.max(1L, timeoutMillis);
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(fixedDelayString = "${cp.trigger.advice-interval-ms:250}",
            initialDelayString = "${cp.trigger.advice-initial-delay-ms:1000}")
    public void sweep() {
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
                || subscription.actionKind() != TriggerTypes.ActionKind.ADVISE
                || subscription.eventType() != TriggerTypes.EventType.APPROVAL_REQUESTED) {
            finishAsk(deliveryId, "advice:ask:invalid_subscription",
                    "delivery is not an approval advice subscription");
            return null;
        }
        String advisorKind = subscription.actionSpec().path("advisorKind").asText("");
        if (advisorKind.isBlank()) {
            finishAsk(deliveryId, "advice:ask:advisor_kind_missing",
                    "advice subscription has no advisorKind");
            return null;
        }
        List<HookAdvisor> selected = advisors.byKind(advisorKind);
        if (selected.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:advisor_unregistered",
                    "advisor kind is not registered");
            return null;
        }
        JsonNode payload = event.payload();
        String requestId = payload.path("requestId").asText("");
        String sessionId = payload.path("sessionId").asText("");
        UUID principalId = subscription.ownerPrincipalId();
        UUID workspaceId = event.workspaceId();
        if (!"agent".equals(subscription.ownerPrincipalKind())
                || !principalActive(principalId)
                || !workspaceBound(principalId, workspaceId)) {
            finishAsk(deliveryId, "advice:ask:owner_unavailable",
                    "advice owner has no active workspace binding");
            return null;
        }
        Optional<UUID> participantId = participant(sessionId, principalId);
        if (participantId.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:not_participant",
                    "advice owner is not an active session participant");
            return null;
        }
        Optional<ChatApproval> approval = approval(requestId);
        if (approval.isEmpty()) {
            finishAsk(deliveryId, "advice:ask:approval_missing",
                    "approval row no longer exists");
            return null;
        }
        List<GuardAdviceService.Advice> verdicts;
        try {
            verdicts = advice.advise(approval.get(), participantId.get(), workspaceId, selected);
        } catch (RuntimeException failure) {
            finishAsk(deliveryId, "advice:ask:error",
                    "advice failed: " + failure.getClass().getSimpleName());
            return null;
        }
        if (verdicts.stream().noneMatch(this::presented)) {
            finishAsk(deliveryId, "advice:ask:" + advisorKind, "advisor returned ask");
            return null;
        }
        return applyAdvice(deliveryId, requestId, advisorKind, verdicts);
    }

    private String applyAdvice(UUID deliveryId, String requestId, String advisorKind,
                               List<GuardAdviceService.Advice> verdicts) {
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
            String merged = advice.mergePolicySummary(
                    approval.policySummary(), verdicts, Instant.now());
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

    private Optional<ChatApproval> approval(String requestId) {
        try {
            return jdbc.query("""
                            SELECT request_id, run_id, session_id, user_id, workspace_id, tool,
                                   action, details, state, expires_at, policy_summary
                            FROM approval_requests
                            WHERE request_id = ?
                            """, (rs, rowNum) -> {
                        ChatApproval row = new ChatApproval(
                                rs.getObject("request_id", UUID.class).toString(),
                                rs.getString("run_id"),
                                rs.getString("session_id"),
                                rs.getString("user_id"),
                                rs.getString("workspace_id"),
                                rs.getString("tool"),
                                rs.getString("action"),
                                rs.getString("details"),
                                rs.getString("state"),
                                timestamp(rs.getTimestamp("expires_at")));
                        row.setPolicySummary(rs.getString("policy_summary"));
                        return row;
                    }, UUID.fromString(requestId)).stream().findFirst();
        } catch (IllegalArgumentException invalidRequest) {
            return Optional.empty();
        }
    }

    private boolean presented(GuardAdviceService.Advice value) {
        return value != null && value.verdict() != null
                && !com.cc01cc.p.xihe.cp.policy.HookVerdict.ASK
                .equals(value.verdict().decision());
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

    private static Instant timestamp(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= 1000) {
            return value;
        }
        return value.substring(0, 1000);
    }

    private record ApprovalState(String state, String policySummary) {
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

}
