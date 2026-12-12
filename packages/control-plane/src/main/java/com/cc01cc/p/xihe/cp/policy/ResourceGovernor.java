package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.ResourceExhaustedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ResourceGovernor {
    private static final Logger logger = LoggerFactory.getLogger(ResourceGovernor.class);
    public record Lease(ResourceKey key, UUID id, Instant expiresAt) {
        public Lease {
            if (key == null || id == null || expiresAt == null) {
                throw new IllegalArgumentException("A governor lease needs a key, an id and an expiry");
            }
        }
    }
    private static final class Slot {
        private final Map<UUID, Instant> outstanding = new java.util.LinkedHashMap<>();
        private Instant windowStart;
        private long windowTokens;
        private void purgeExpired(Instant now) {
            Iterator<Map.Entry<UUID, Instant>> iterator = outstanding.entrySet().iterator();
            while (iterator.hasNext()) {
                if (!iterator.next().getValue().isAfter(now)) {
                    iterator.remove();
                }
            }
        }
        private Instant earliestExpiry() {
            Instant earliest = null;
            for (Instant expiry : outstanding.values()) {
                if (earliest == null || expiry.isBefore(earliest)) {
                    earliest = expiry;
                }
            }
            return earliest;
        }
    }
    private final Map<ResourceKey, Slot> slots = new ConcurrentHashMap<>();
    private final LimitSpec runLimit;
    private final LimitSpec principalRunLimit;
    private final Duration runLeaseTtl;
    private final Map<String, RunSlots> runSlots = new ConcurrentHashMap<>();
    private final java.time.Clock clock;
    private record RunSlots(Instant expiresAt, List<Lease> leases) {
    }
    static final int DEFAULT_RUN_MAX_INFLIGHT = 16;
    static final int DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT = 8;
    static final Duration DEFAULT_RUN_LEASE_TTL = Duration.ofHours(6);
    public ResourceGovernor() {
        this(java.time.Clock.systemUTC(), DEFAULT_RUN_MAX_INFLIGHT, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT,
                DEFAULT_RUN_LEASE_TTL);
    }
    @Autowired
    public ResourceGovernor(
            @Value("${cp.chat.run.max-inflight:16}") int maxInflight,
            @Value("${cp.chat.run.principal.max-inflight:8}") int principalMaxInflight,
            @Value("${cp.chat.run.lease-ttl-seconds:21600}") long leaseTtlSeconds) {
        this(java.time.Clock.systemUTC(), maxInflight, principalMaxInflight,
                Duration.ofSeconds(Math.max(60, leaseTtlSeconds)));
    }
    ResourceGovernor(java.time.Clock clock) {
        this(clock, DEFAULT_RUN_MAX_INFLIGHT, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT, DEFAULT_RUN_LEASE_TTL);
    }
    ResourceGovernor(java.time.Clock clock, int maxInflight, Duration runLeaseTtl) {
        this(clock, maxInflight, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT, runLeaseTtl);
    }
    ResourceGovernor(java.time.Clock clock, int maxInflight, Integer principalMaxInflight, Duration runLeaseTtl) {
        this.clock = clock;
        this.runLimit = new LimitSpec(maxInflight > 0 ? maxInflight : null, null, null, null);
        int principalCeiling = principalMaxInflight == null
                ? 0
                : (principalMaxInflight > 0 ? principalMaxInflight : DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT);
        this.principalRunLimit = principalCeiling > 0
                ? new LimitSpec(principalCeiling, null, null, null)
                : LimitSpec.UNLIMITED;
        this.runLeaseTtl = runLeaseTtl == null || runLeaseTtl.isZero() || runLeaseTtl.isNegative()
                ? DEFAULT_RUN_LEASE_TTL
                : runLeaseTtl;
    }
    public record RunAdmission(Lease workspace, Lease principal) {
        public RunAdmission {
            if (workspace == null || principal == null) {
                throw new IllegalArgumentException("A run admission needs both layer leases");
            }
        }
        public List<Lease> leases() {
            return List.of(workspace, principal);
        }
    }
    Lease acquireRun(String workspaceId) {
        return tryAcquire(ResourceKey.run(workspaceId), runLimit, runLeaseTtl);
    }
    public RunAdmission acquireRun(String workspaceId, String principalRef) {
        Lease workspaceLease = tryAcquire(ResourceKey.run(workspaceId), runLimit, runLeaseTtl);
        try {
            Lease principalLease = tryAcquire(ResourceKey.runPrincipal(principalRef), principalRunLimit, runLeaseTtl);
            return new RunAdmission(workspaceLease, principalLease);
        } catch (RuntimeException refused) {
            release(workspaceLease);
            throw refused;
        }
    }
    public LimitSpec runLimit() {
        return runLimit;
    }
    public LimitSpec principalRunLimit() {
        return principalRunLimit;
    }
    public Lease tryAcquire(ResourceKey key, LimitSpec limit, Duration ttl) {
        if (key == null || limit == null) {
            throw new IllegalArgumentException("A resource key and a limit spec are required");
        }
        Duration effectiveTtl = ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofSeconds(1) : ttl;
        Instant now = clock.instant();
        Slot slot = slots.computeIfAbsent(key, ignored -> new Slot());
        synchronized (slot) {
            slot.purgeExpired(now);
            int outstanding = slot.outstanding.size();
            if (limit.hasInflightCeiling() && outstanding >= limit.maxInflight()) {
                throw new ResourceExhaustedException(key, retryAfter(slot, limit, now),
                        "The " + key.kind() + " resource " + key.scope() + " is at its concurrency limit ("
                                + limit.maxInflight()
                                + "); retry after the Retry-After delay");
            }
            if (limit.hasQueueCeiling() && outstanding >= limit.maxQueue()) {
                throw new ResourceExhaustedException(key, retryAfter(slot, limit, now),
                        "The " + key.kind() + " resource queue is full (" + limit.maxQueue()
                                + "); admission is refused rather than queued");
            }
            if (limit.hasTokenWindow()) {
                resetWindowIfElapsed(slot, limit, now);
                if (slot.windowTokens >= limit.windowTokenBudget()) {
                    throw new ResourceExhaustedException(key, retryAfter(slot, limit, now),
                            "The " + key.kind() + " token budget for the current window is exhausted");
                }
            }
            UUID leaseId = UUID.randomUUID();
            Instant expiresAt = now.plus(effectiveTtl);
            slot.outstanding.put(leaseId, expiresAt);
            return new Lease(key, leaseId, expiresAt);
        }
    }
    public void bindToRun(String runId, List<Lease> leases) {
        if (runId == null || leases == null) {
            return;
        }
        List<Lease> borrowed = leases.stream().filter(java.util.Objects::nonNull).toList();
        if (borrowed.isEmpty()) {
            return;
        }
        Instant expiresAt = borrowed.stream().map(Lease::expiresAt).max(Instant::compareTo).orElse(null);
        runSlots.merge(runId, new RunSlots(expiresAt, borrowed), (existing, added) -> {
            List<Lease> merged = new java.util.ArrayList<>(existing.leases());
            merged.addAll(added.leases());
            Instant later = later(existing.expiresAt(), added.expiresAt());
            return new RunSlots(later, List.copyOf(merged));
        });
        purgeExpiredRunSlots(clock.instant());
    }
    public void releaseRun(String runId) {
        if (runId == null) {
            return;
        }
        RunSlots slots = runSlots.remove(runId);
        purgeExpiredRunSlots(clock.instant());
        if (slots == null || slots.leases().isEmpty()) {
            return;
        }
        for (Lease lease : slots.leases()) {
            release(lease);
        }
        logger.debug("[GOVERNOR] event=run_slots_released runId={} slots={}", runId, slots.leases().size());
    }
    public int inflightForRun(String runId) {
        purgeExpiredRunSlots(clock.instant());
        RunSlots slots = runId == null ? null : runSlots.get(runId);
        return slots == null ? 0 : slots.leases().size();
    }
    private void purgeExpiredRunSlots(Instant now) {
        runSlots.entrySet().removeIf(entry -> {
            Instant expiresAt = entry.getValue().expiresAt();
            return expiresAt != null && !expiresAt.isAfter(now);
        });
    }
    private static Instant later(Instant left, Instant right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.isAfter(right) ? left : right;
    }
    public void release(Lease lease) {
        if (lease == null) {
            return;
        }
        Slot slot = slots.get(lease.key());
        if (slot == null) {
            return;
        }
        synchronized (slot) {
            if (slot.outstanding.remove(lease.id()) != null) {
                logger.debug("[GOVERNOR] event=lease_released key={}", lease.key());
            }
        }
    }
    public void recordTokens(ResourceKey key, long tokens) {
        if (key == null || tokens <= 0) {
            return;
        }
        Instant now = clock.instant();
        Slot slot = slots.computeIfAbsent(key, ignored -> new Slot());
        synchronized (slot) {
            if (slot.windowStart == null) {
                slot.windowStart = now;
            }
            slot.windowTokens += tokens;
        }
    }
    public int inflight(ResourceKey key) {
        if (key == null) {
            return 0;
        }
        Slot slot = slots.get(key);
        if (slot == null) {
            return 0;
        }
        synchronized (slot) {
            slot.purgeExpired(clock.instant());
            return slot.outstanding.size();
        }
    }
    private static void resetWindowIfElapsed(Slot slot, LimitSpec limit, Instant now) {
        if (slot.windowStart == null) {
            slot.windowStart = now;
            return;
        }
        if (!now.isBefore(slot.windowStart.plusSeconds(limit.windowSeconds()))) {
            slot.windowStart = now;
            slot.windowTokens = 0;
        }
    }
    private static int retryAfter(Slot slot, LimitSpec limit, Instant now) {
        Instant candidate = slot.earliestExpiry();
        if (candidate != null) {
            long seconds = Duration.between(now, candidate).toSeconds();
            return (int) Math.max(1, Math.min(seconds, 86_400));
        }
        if (limit.hasTokenWindow() && slot.windowStart != null) {
            long seconds = Duration.between(now, slot.windowStart.plusSeconds(limit.windowSeconds())).toSeconds();
            return (int) Math.max(1, Math.min(seconds, 86_400));
        }
        return 1;
    }
}
