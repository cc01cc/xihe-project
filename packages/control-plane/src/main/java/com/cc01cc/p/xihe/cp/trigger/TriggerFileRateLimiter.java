package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Per-subscription, per-path fixed-window limiter for file-event deliveries.
 *
 * <p>The limiter is in-memory and bounded by key count; it protects the action boundary, not the
 * durable event fact. A rejected delivery is settled as {@code cancelled} with
 * {@code skipped_rate_limited}, so the reading is never a silent drop.</p>
 */
@Component
public class TriggerFileRateLimiter {

    private static final int MAX_TRACKED_KEYS = 8_192;

    private final int maxEvents;
    private final long windowMillis;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong rejected = new AtomicLong();

    @Autowired
    public TriggerFileRateLimiter(
            @Value("${cp.trigger.file-rate-limit-max-events:60}") int maxEvents,
            @Value("${cp.trigger.file-rate-limit-window-ms:60000}") long windowMillis) {
        this(maxEvents, windowMillis, System::currentTimeMillis);
    }

    TriggerFileRateLimiter(int maxEvents, long windowMillis, LongSupplier clock) {
        if (maxEvents <= 0) {
            throw new IllegalArgumentException("maxEvents must be positive");
        }
        if (windowMillis <= 0) {
            throw new IllegalArgumentException("windowMillis must be positive");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock is required");
        }
        this.maxEvents = maxEvents;
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    /** Returns false when this subscription+path already used its window budget. */
    public boolean tryAcquire(UUID subscriptionId, String path) {
        long now = clock.getAsLong();
        if (windows.size() > MAX_TRACKED_KEYS) {
            prune(now);
        }
        String key = subscriptionId + ":" + (path == null ? "" : path);
        Window window = windows.computeIfAbsent(key, ignored -> new Window(now));
        synchronized (window) {
            if (now - window.startMillis >= windowMillis) {
                window.startMillis = now;
                window.count = 0;
            }
            if (window.count >= maxEvents) {
                rejected.incrementAndGet();
                return false;
            }
            window.count++;
            return true;
        }
    }

    public int maxEvents() {
        return maxEvents;
    }

    public long windowMillis() {
        return windowMillis;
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

    /**
     * Primary delivery action service: file-event deliveries pass through the limiter before any
     * fixed Action executes. Non-file events keep the task-1704/1708 behavior unchanged.
     */
    @Primary
    @Component
    public static class FileDeliveryGate extends TriggerDeliveryActionService {

        private static final Logger logger =
                LoggerFactory.getLogger(TriggerFileRateLimiter.FileDeliveryGate.class);

        private final TriggerDeliveryStore deliveries;
        private final TriggerFileRateLimiter limiter;
        private final AuditLogger audit;

        @Autowired
        public FileDeliveryGate(TriggerDeliveryStore deliveries,
                                TriggerActionExecutor actions,
                                TriggerNotificationHintPort hints,
                                AuditLogger audit,
                                TriggerFileRateLimiter limiter) {
            super(deliveries, actions, hints, audit);
            this.deliveries = deliveries;
            this.limiter = limiter;
            this.audit = audit;
        }

        @Override
        @Transactional
        public void executeClaimed(TriggerRecords.DeliveryClaim claim) {
            TriggerRecords.DeliveryContext context = deliveries.loadContext(claim.id())
                    .orElseThrow(() -> new IllegalStateException(
                            "TRIGGER_DELIVERY_NOT_FOUND"));
            if (context.event().type() != TriggerTypes.EventType.WORKSPACE_FILE_CHANGED
                    || !context.subscription().enabled()) {
                super.executeClaimed(claim);
                return;
            }
            requireActiveLease(claim, context);
            String path = context.event().payload().path("path").asText("");
            if (limiter.tryAcquire(context.subscription().id(), path)) {
                super.executeClaimed(claim);
                return;
            }
            requireActiveLease(claim, context);
            if (!deliveries.markCancelled(claim.id(), claim.leaseOwner(),
                    "skipped_rate_limited", Instant.now())) {
                throw new IllegalStateException("TRIGGER_LEASE_LOST");
            }
            String readablePath = abbreviate(path);
            logger.info("[TRIGGER] event=file_subscription_rate_limited deliveryId={} "
                            + "subscriptionId={} path={}", claim.id(),
                    context.subscription().id(), readablePath);
            audit.recordDurableChange(null, context.event().workspaceId().toString(),
                    "trigger_delivery_rate_limited", "trigger", claim.id().toString(),
                    "subscriptionId=" + context.subscription().id()
                            + " path=" + readablePath);
        }

        private static void requireActiveLease(TriggerRecords.DeliveryClaim claim,
                                               TriggerRecords.DeliveryContext context) {
            if (!claim.leaseOwner().equals(context.claim().leaseOwner())
                    || context.leaseExpiresAt() == null
                    || !context.leaseExpiresAt().isAfter(Instant.now())) {
                throw new IllegalStateException("TRIGGER_LEASE_LOST");
            }
        }

        private static String abbreviate(String path) {
            return path.length() <= 200 ? path : path.substring(0, 200) + "...";
        }
    }
}
