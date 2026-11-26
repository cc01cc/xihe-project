package com.cc01cc.p.xihe.cp.llm;

import io.github.resilience4j.core.IntervalFunction;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Retry budget for one dispatch (task-1233 / D-1954).
 *
 * <p>A non-positive budget, or {@code maxAttempts <= 1}, collapses to a single attempt: that is the
 * documented "retry off" switch, not a special code path.</p>
 */
public record LlmRetrySettings(
        int maxAttempts,
        long budgetMs,
        long initialBackoffMs,
        long maxBackoffMs,
        double multiplier) {

    public static LlmRetrySettings disabled() {
        return new LlmRetrySettings(1, 0L, 0L, 0L, 1.0);
    }

    /** Clamp the raw property values into a shape the loop can trust. */
    public LlmRetrySettings normalized() {
        long budget = Math.max(0L, budgetMs);
        long initial = Math.max(0L, initialBackoffMs);
        long max = Math.max(initial, maxBackoffMs);
        double factor = multiplier < 1.0 ? 1.0 : multiplier;
        int attempts = budget == 0L ? 1 : Math.max(1, maxAttempts);
        return new LlmRetrySettings(attempts, budget, initial, max, factor);
    }

    public boolean enabled() {
        return maxAttempts > 1 && budgetMs > 0L;
    }

    /**
     * Exponential backoff capped by both {@code maxBackoffMs} and the remaining budget. A provider
     * {@code Retry-After} (stashed in {@code retryAfter}) raises the wait but never above the cap.
     */
    public IntervalFunction backoff(long deadlineNanos, AtomicLong retryAfter) {
        return attempt -> {
            long backoff = (long) Math.min((double) maxBackoffMs,
                    initialBackoffMs * Math.pow(multiplier, Math.max(0, attempt - 1)));
            long requested = retryAfter.getAndSet(-1L);
            if (requested > backoff) {
                backoff = requested;
            }
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0L) {
                return 0L;
            }
            return Math.max(0L, Math.min(backoff, remainingMs));
        };
    }
}
