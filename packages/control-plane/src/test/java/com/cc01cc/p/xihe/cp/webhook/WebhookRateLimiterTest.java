package com.cc01cc.p.xihe.cp.webhook;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookRateLimiterTest {

    @Test
    void windowIsPerWorkspaceAndRefillsAfterItsPeriod() {
        AtomicLong clock = new AtomicLong(1_000L);
        WebhookRateLimiter limiter = new WebhookRateLimiter(2, 60_000L, clock::get);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        assertTrue(limiter.tryAcquire(first));
        assertTrue(limiter.tryAcquire(first));
        assertFalse(limiter.tryAcquire(first), "third request in the same window is refused");
        assertTrue(limiter.tryAcquire(second), "the budget is aggregated per workspace");

        clock.addAndGet(60_001L);
        assertTrue(limiter.tryAcquire(first));
    }

    @Test
    void rejectedCountIsVisible() {
        WebhookRateLimiter limiter = new WebhookRateLimiter(1, 60_000L, () -> 1_000L);
        UUID workspace = UUID.randomUUID();
        assertTrue(limiter.tryAcquire(workspace));
        assertFalse(limiter.tryAcquire(workspace));
        assertTrue(limiter.rejectedCount() >= 1);
    }
}
