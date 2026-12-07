package com.cc01cc.p.xihe.cp.status;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitBreakerTest {

    private static final String STATE_METRIC = "resilience4j.circuitbreaker.state";
    private static final String CALLS_METRIC = "resilience4j.circuitbreaker.calls";
    private static final String NOT_PERMITTED_METRIC = "resilience4j.circuitbreaker.not.permitted.calls";

    @Test
    void closedStateAllowsRequests() {
        CircuitBreaker cb = isolatedBreaker("test", 3, Duration.ofSeconds(30));
        assertTrue(cb.allowRequest());
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
    }

    @Test
    void opensAfterThresholdFailures() {
        CircuitBreaker cb = isolatedBreaker("test", 3, Duration.ofSeconds(30));
        cb.recordFailure();
        cb.recordFailure();
        assertTrue(cb.allowRequest()); // still closed, 2 failures
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

        cb.recordFailure(); // 3rd failure → open
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        assertFalse(cb.allowRequest());
    }

    @Test
    void resetOnSuccess() {
        CircuitBreaker cb = isolatedBreaker("test", 3, Duration.ofSeconds(30));
        cb.recordFailure();
        cb.recordFailure();
        cb.recordSuccess(); // resets failure count
        assertEquals(0, cb.failureCount());
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

        cb.recordFailure();
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        assertEquals(2, cb.failureCount());

        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
    }

    @Test
    void halfOpenAfterTimeoutWithSingleProbe() {
        MutableClock clock = new MutableClock();
        CircuitBreaker cb = new CircuitBreaker("test", 2, Duration.ofSeconds(30), 1,
                new SimpleMeterRegistry(), clock);
        cb.recordFailure();
        cb.recordFailure(); // opens
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        assertFalse(cb.allowRequest());

        clock.advance(Duration.ofSeconds(31));
        assertTrue(cb.allowRequest()); // transitions to half-open
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
        assertFalse(cb.allowRequest());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
    }

    @Test
    void halfOpenClosesOnProbeSuccess() {
        MutableClock clock = new MutableClock();
        CircuitBreaker cb = new CircuitBreaker("test", 2, Duration.ofSeconds(30), 1,
                new SimpleMeterRegistry(), clock);
        cb.recordFailure();
        cb.recordFailure();
        clock.advance(Duration.ofSeconds(31));
        cb.allowRequest(); // half-open
        cb.recordSuccess(); // probe success → close
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        assertEquals(0, cb.failureCount());
    }

    @Test
    void halfOpenReopensOnProbeFailure() {
        MutableClock clock = new MutableClock();
        CircuitBreaker cb = new CircuitBreaker("test", 2, Duration.ofSeconds(30), 1,
                new SimpleMeterRegistry(), clock);
        cb.recordFailure();
        cb.recordFailure();
        clock.advance(Duration.ofSeconds(31));
        cb.allowRequest(); // half-open
        cb.recordFailure(); // probe failure → reopen
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
    }

    @Test
    void concurrentHalfOpenPermitsExactlyOneProbe() throws Exception {
        int contenders = 8;
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock();
        CircuitBreaker cb = new CircuitBreaker("concurrent", 1, Duration.ofSeconds(30), 1, registry, clock);
        cb.recordFailure();
        clock.advance(Duration.ofSeconds(31));

        ExecutorService executor = Executors.newFixedThreadPool(contenders);
        CountDownLatch ready = new CountDownLatch(contenders);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < contenders; i++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return cb.allowRequest();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int permitted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(5, TimeUnit.SECONDS)) {
                    permitted++;
                }
            }
            assertEquals(1, permitted);
            assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
            assertEquals(contenders - 1, registry.get(NOT_PERMITTED_METRIC)
                    .tag("name", "concurrent")
                    .tag("kind", "not_permitted")
                    .counter()
                    .count());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void resetReturnsToClosedAndClearsFailureCount() {
        CircuitBreaker cb = isolatedBreaker("test", 2, Duration.ofSeconds(30));
        cb.recordFailure();
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());

        cb.reset();

        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        assertEquals(0, cb.failureCount());
        assertTrue(cb.allowRequest());
    }

    @Test
    void exposesCanonicalMicrometerMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CircuitBreaker cb = new CircuitBreaker("metrics", 1, Duration.ofSeconds(30), 1,
                registry, new MutableClock());

        cb.recordSuccess();
        cb.recordFailure();
        assertFalse(cb.allowRequest());

        assertEquals(1.0, registry.get(STATE_METRIC)
                .tag("name", "metrics")
                .tag("state", "open")
                .gauge()
                .value());
        assertEquals(1.0, registry.get(CALLS_METRIC)
                .tag("name", "metrics")
                .tag("kind", "successful")
                .timer()
                .count());
        assertEquals(1.0, registry.get(CALLS_METRIC)
                .tag("name", "metrics")
                .tag("kind", "failed")
                .timer()
                .count());
        assertEquals(1.0, registry.get(NOT_PERMITTED_METRIC)
                .tag("name", "metrics")
                .tag("kind", "not_permitted")
                .counter()
                .count());
    }

    private static CircuitBreaker isolatedBreaker(String serviceName, int failureThreshold, Duration openTimeout) {
        return new CircuitBreaker(serviceName, failureThreshold, openTimeout, 1,
                new SimpleMeterRegistry(), new MutableClock());
    }

    private static final class MutableClock extends Clock {

        private volatile Instant current = Instant.parse("2026-12-07T00:00:00Z");

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(current, zone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
