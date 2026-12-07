package com.cc01cc.p.xihe.cp.status;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class CircuitBreaker {

    private static final Logger logger = LoggerFactory.getLogger(CircuitBreaker.class);
    private static final String STATE_METRIC = "resilience4j.circuitbreaker.state";
    private static final String CALLS_METRIC = "resilience4j.circuitbreaker.calls";
    private static final String NOT_PERMITTED_METRIC = "resilience4j.circuitbreaker.not.permitted.calls";
    private static final RuntimeException RECORDED_FAILURE = new RecordedFailure();

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final String serviceName;
    private final Duration openTimeout;
    private final io.github.resilience4j.circuitbreaker.CircuitBreaker delegate;
    private final AtomicInteger failureCount = new AtomicInteger();
    private final Timer successfulCalls;
    private final Timer failedCalls;
    private final Counter notPermittedCalls;

    public CircuitBreaker(String serviceName, int failureThreshold, Duration openTimeout) {
        this(serviceName, failureThreshold, openTimeout, 1);
    }

    public CircuitBreaker(String serviceName, int failureThreshold, Duration openTimeout, int halfOpenMaxProbes) {
        this(serviceName, failureThreshold, openTimeout, halfOpenMaxProbes, Metrics.globalRegistry, Clock.systemUTC());
    }

    CircuitBreaker(String serviceName, int failureThreshold, Duration openTimeout, int halfOpenMaxProbes,
            MeterRegistry meterRegistry, Clock clock) {
        this.serviceName = serviceName;
        this.openTimeout = openTimeout;

        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(failureThreshold)
                .minimumNumberOfCalls(failureThreshold)
                .failureRateThreshold(100.0f)
                .permittedNumberOfCallsInHalfOpenState(halfOpenMaxProbes)
                .waitDurationInOpenState(openTimeout)
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .clock(clock)
                .build();
        this.delegate = io.github.resilience4j.circuitbreaker.CircuitBreaker.of(serviceName, config);
        this.delegate.getEventPublisher().onStateTransition(event -> logTransition(event.getStateTransition()));

        this.successfulCalls = Timer.builder(CALLS_METRIC)
                .description("Total number of successful calls")
                .tag("name", serviceName)
                .tag("kind", "successful")
                .register(meterRegistry);
        this.failedCalls = Timer.builder(CALLS_METRIC)
                .description("Total number of failed calls")
                .tag("name", serviceName)
                .tag("kind", "failed")
                .register(meterRegistry);
        this.notPermittedCalls = Counter.builder(NOT_PERMITTED_METRIC)
                .description("Total number of not permitted calls")
                .tag("name", serviceName)
                .tag("kind", "not_permitted")
                .register(meterRegistry);
        for (State state : State.values()) {
            Gauge.builder(STATE_METRIC, delegate, breaker -> mapState(breaker.getState()) == state ? 1 : 0)
                    .description("The states of the circuit breaker")
                    .tag("name", serviceName)
                    .tag("state", state.name().toLowerCase(Locale.ROOT))
                    .register(meterRegistry);
        }
    }

    public boolean allowRequest() {
        boolean permitted = delegate.tryAcquirePermission();
        if (!permitted) {
            notPermittedCalls.increment();
        }
        return permitted;
    }

    public synchronized void recordSuccess() {
        State stateBefore = getState();
        successfulCalls.record(Duration.ZERO);
        if (stateBefore == State.CLOSED) {
            int failuresBefore = failureCount.getAndSet(0);
            delegate.onSuccess(0, TimeUnit.NANOSECONDS);
            if (failuresBefore > 0 && getState() == State.CLOSED) {
                delegate.reset();
            }
            return;
        }
        if (stateBefore == State.HALF_OPEN) {
            failureCount.set(0);
        }
        delegate.onSuccess(0, TimeUnit.NANOSECONDS);
    }

    public synchronized void recordFailure() {
        failedCalls.record(Duration.ZERO);
        failureCount.incrementAndGet();
        delegate.onError(0, TimeUnit.NANOSECONDS, RECORDED_FAILURE);
    }

    public synchronized void reset() {
        failureCount.set(0);
        delegate.reset();
    }

    private void logTransition(io.github.resilience4j.circuitbreaker.CircuitBreaker.StateTransition transition) {
        if (transition.getToState() == io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN) {
            logger.info("[LIFECYCLE] service=cp event=circuitBreakerOpen service={} failureCount={} timeoutSeconds={}",
                    serviceName, delegate.getMetrics().getNumberOfFailedCalls(), openTimeout.getSeconds());
        } else if (transition.getToState() == io.github.resilience4j.circuitbreaker.CircuitBreaker.State.HALF_OPEN) {
            logger.info("[LIFECYCLE] service=cp event=circuitBreakerHalfOpen service={}", serviceName);
        } else if (transition.getToState() == io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED) {
            logger.info("[LIFECYCLE] service=cp event=circuitBreakerClose service={}", serviceName);
        }
    }

    private static State mapState(io.github.resilience4j.circuitbreaker.CircuitBreaker.State state) {
        return switch (state) {
            case CLOSED, DISABLED, METRICS_ONLY -> State.CLOSED;
            case OPEN, FORCED_OPEN -> State.OPEN;
            case HALF_OPEN -> State.HALF_OPEN;
        };
    }

    private static final class RecordedFailure extends RuntimeException {
        private RecordedFailure() {
            super("circuit breaker failure", null, false, false);
        }
    }

    public State getState() { return mapState(delegate.getState()); }
    public int failureCount() { return failureCount.get(); }
    public String getServiceName() { return serviceName; }
}
