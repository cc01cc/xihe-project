package com.cc01cc.p.xihe.cp.webhook;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Per-workspace fixed-window request budget shared by every endpoint in that workspace.
 *
 * <p>The default 60 requests/minute is per endpoint but the binding is aggregated by workspace:
 * one workspace's endpoints may not multiply the configured budget. The limiter runs before any
 * event write, so a refusal never leaves a durable fact.</p>
 */
@Component
public class WebhookRateLimiter {

    private static final int MAX_TRACKED_WORKSPACES = 4_096;

    private final int maxRequests;
    private final long windowMillis;
    private final LongSupplier clock;
    private final ConcurrentHashMap<UUID, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong rejected = new AtomicLong();

    @Autowired
    public WebhookRateLimiter(
            @Value("${cp.trigger.webhook-rate-limit-per-minute:60}") int maxRequests,
            @Value("${cp.trigger.webhook-rate-limit-window-ms:60000}") long windowMillis) {
        this(maxRequests, windowMillis, System::currentTimeMillis);
    }

    /**
     * Deterministic-clock form for targeted tests. Production wiring uses the injected
     * {@link System#currentTimeMillis()} constructor above.
     */
    public WebhookRateLimiter(int maxRequests, long windowMillis, LongSupplier clock) {
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        if (windowMillis <= 0) {
            throw new IllegalArgumentException("windowMillis must be positive");
        }
        this.maxRequests = maxRequests;
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    public boolean tryAcquire(UUID workspaceId) {
        long now = clock.getAsLong();
        if (windows.size() > MAX_TRACKED_WORKSPACES) {
            prune(now);
        }
        Window window = windows.computeIfAbsent(workspaceId, ignored -> new Window(now));
        synchronized (window) {
            if (now - window.startMillis >= windowMillis) {
                window.startMillis = now;
                window.count = 0;
            }
            if (window.count >= maxRequests) {
                rejected.incrementAndGet();
                return false;
            }
            window.count++;
            return true;
        }
    }

    public long rejectedCount() {
        return rejected.get();
    }

    private void prune(long now) {
        windows.entrySet().removeIf(entry -> {
            Window window = entry.getValue();
            synchronized (window) {
                return now - window.startMillis >= windowMillis;
            }
        });
    }

    private static final class Window {
        private long startMillis;
        private int count;

        private Window(long startMillis) {
            this.startMillis = startMillis;
        }
    }
}
