package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@Profile("e2e")
public class E2eGuidanceBarrier {
    private static final Logger logger = LoggerFactory.getLogger(E2eGuidanceBarrier.class);
    static final long MAX_HOLD_MS = 60_000;
    static final String ERROR_TIMEOUT = "E2E_GUIDANCE_BARRIER_TIMEOUT";
    private enum State {
        ARMED,
        REACHED
    }
    private static final class Barrier {
        private final String e2eRunId;
        private final long holdMs;
        private final CompletableFuture<Void> released = new CompletableFuture<>();
        private volatile State state = State.ARMED;
        private volatile Instant reachedAt;
        private Barrier(String e2eRunId, long holdMs) {
            this.e2eRunId = e2eRunId;
            this.holdMs = holdMs;
        }
    }
    private final Map<UUID, Barrier> barriers = new ConcurrentHashMap<>();
    public void arm(UUID runId, String e2eRunId, long holdMs) {
        if (e2eRunId == null || e2eRunId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "E2E_BARRIER_RUN_ID_REQUIRED",
                    "e2eRunId is required");
        }
        long bounded = Math.min(Math.max(holdMs, 1), MAX_HOLD_MS);
        Barrier barrier = new Barrier(e2eRunId, bounded);
        Barrier existing = barriers.putIfAbsent(runId, barrier);
        if (existing != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "E2E_BARRIER_ALREADY_ARMED",
                    "A guidance barrier is already armed for this run");
        }
        logger.info("[E2E] service=cp event=guidance_barrier_armed runId={} e2eRunId={} holdMs={}",
                runId, e2eRunId, bounded);
    }
    public Map<String, Object> status(UUID runId, String e2eRunId) {
        Barrier barrier = barriers.get(runId);
        if (barrier == null || !barrier.e2eRunId.equals(e2eRunId)) {
            return Map.of("runId", runId.toString(), "e2eRunId", String.valueOf(e2eRunId),
                    "state", "absent");
        }
        String state = barrier.state == State.REACHED ? "reached" : "armed";
        if (barrier.released.isDone()) {
            state = "released";
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("runId", runId.toString());
        body.put("e2eRunId", barrier.e2eRunId);
        body.put("state", state);
        if (barrier.reachedAt != null) {
            body.put("reachedAt", barrier.reachedAt.toString());
        }
        return body;
    }
    public boolean release(UUID runId, String e2eRunId) {
        Barrier barrier = barriers.get(runId);
        if (barrier == null || !barrier.e2eRunId.equals(e2eRunId)) {
            return false;
        }
        barrier.released.complete(null);
        barriers.remove(runId, barrier);
        logger.info("[E2E] service=cp event=guidance_barrier_released runId={} e2eRunId={}",
                runId, e2eRunId);
        return true;
    }
    public void passThrough(UUID runId) {
        Barrier barrier = barriers.get(runId);
        if (barrier == null) {
            return;
        }
        barrier.state = State.REACHED;
        barrier.reachedAt = Instant.now();
        logger.info("[E2E] service=cp event=guidance_barrier_reached runId={} e2eRunId={}",
                runId, barrier.e2eRunId);
        try {
            barrier.released.get(barrier.holdMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            barriers.remove(runId, barrier);
            logger.warn("[E2E] service=cp event=guidance_barrier_timeout runId={} e2eRunId={}",
                    runId, barrier.e2eRunId);
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, ERROR_TIMEOUT,
                    "Guidance barrier was not released in time");
        } catch (InterruptedException interrupted) {
            barriers.remove(runId, barrier);
            Thread.currentThread().interrupt();
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, ERROR_TIMEOUT,
                    "Guidance barrier wait was interrupted");
        } catch (ExecutionException failure) {
            barriers.remove(runId, barrier);
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, ERROR_TIMEOUT,
                    "Guidance barrier failed");
        }
    }
    public void clearAll() {
        barriers.values().forEach(barrier -> barrier.released.complete(null));
        barriers.clear();
    }
    public int activeBarriers() {
        return barriers.size();
    }
}
