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

/**
 * PLAN-0622 M1.5 (design §3.1): one governor for every finite resource, instead of a per-feature
 * limiter per resource class.
 *
 * <p><b>In-memory by design.</b> The counters are a runtime admission decision, not durable state:
 * a restart resets them, and no table/cleanup path is introduced for them (膨胀门). Slots are
 * released on the terminal path of the work that borrowed them; a slot whose borrower never reports
 * a terminal state is reclaimed when its lease expires, so a crash degrades to "the limit heals
 * after the lease TTL" instead of "the limit is permanently exhausted".</p>
 *
 * <p>Admission never blocks and never queues: a refusal is a {@code 429 RESOURCE_EXHAUSTED} with a
 * {@code Retry-After} hint (checklist R1/R2/R6/R7). {@link #release} is idempotent — releasing an
 * unknown or already released lease is a no-op, so a success callback and a cancel callback that
 * both fire can never drive the outstanding count negative (R3).</p>
 */
@Component
public class ResourceGovernor {

    private static final Logger logger = LoggerFactory.getLogger(ResourceGovernor.class);

    /** One borrowed slot. {@code expiresAt} is the crash-safety net, not the normal release path. */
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

    /** task-1200: the run ceiling and slot TTL; both are configuration, not constants. */
    private final LimitSpec runLimit;
    /**
     * task-1239: the per-principal run ceiling. Deliberately a <b>second</b> LimitSpec rather than a
     * tightening of {@link #runLimit}: the workspace and principal layers answer different questions
     * ("how many streams is this tenant driving" vs "how many is this subject driving") and both must
     * hold. {@link LimitSpec#UNLIMITED} is used here only by the test seam — see
     * {@link #DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT} for why configuration can never produce it.
     */
    private final LimitSpec principalRunLimit;
    private final Duration runLeaseTtl;

    /**
     * PLAN-0622 D28: run-scoped bookkeeping for chat admission. Slots are borrowed on the request
     * thread (before the 202) but released by whichever thread commits the terminal state (stream
     * end, cancellation, reconciliation, restart recovery), so the lease objects cannot travel with
     * the work — they are indexed by run id instead. Nothing here is durable: a restart drops the
     * map and the counters together, which is the documented degradation (the limit heals when the
     * slot TTL elapses, R5).
     */
    private final Map<String, RunSlots> runSlots = new ConcurrentHashMap<>();
    private final java.time.Clock clock;

    /** One run's borrowed slots plus the moment they can be forgotten (the last slot's expiry). */
    private record RunSlots(Instant expiresAt, List<Lease> leases) {
    }

    /** Defaults used by tests and by any non-Spring construction: 16 runs per workspace, 6 h TTL. */
    static final int DEFAULT_RUN_MAX_INFLIGHT = 16;
    /**
     * task-1239: the default per-principal run ceiling.
     *
     * <p>Derivation (not a guess, and not user-owned like {@code maxConcurrentRunsPerSession}):
     * {@link #DEFAULT_RUN_MAX_INFLIGHT} is 16 and {@code SessionRunConcurrencyGate}
     * ({@code MAX_CONCURRENT_RUNS_CEILING}) caps one session at 4. A principal may legitimately drive
     * several sessions, so the principal ceiling must sit above the per-session ceiling (otherwise
     * two ordinary sessions would be refused) and below the workspace ceiling (otherwise it could
     * never refuse first and would be dead configuration). 8 = half of the workspace budget: one
     * principal may use at most half of a workspace's runs, so a second subject always has room.</p>
     *
     * <p>Configuration cannot disable this layer: an absent / non-positive value falls back to this
     * number (task-1239 requirement 5 — {@code null} must not mean "never refuse"). The workspace
     * layer keeps its pre-existing {@code <=0 ⇒ no ceiling} escape hatch untouched.</p>
     */
    static final int DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT = 8;
    static final Duration DEFAULT_RUN_LEASE_TTL = Duration.ofHours(6);

    public ResourceGovernor() {
        this(java.time.Clock.systemUTC(), DEFAULT_RUN_MAX_INFLIGHT, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT,
                DEFAULT_RUN_LEASE_TTL);
    }

    /**
     * Spring wiring (task-1200): the run ceiling is configurable so the deployment (and the HTTP
     * admission test) can tighten it without a code change. {@code <= 0} means "no ceiling", which is
     * the documented escape hatch; the default is deliberately finite.
     */
    @Autowired
    public ResourceGovernor(
            @Value("${cp.chat.run.max-inflight:16}") int maxInflight,
            @Value("${cp.chat.run.principal.max-inflight:8}") int principalMaxInflight,
            @Value("${cp.chat.run.lease-ttl-seconds:21600}") long leaseTtlSeconds) {
        this(java.time.Clock.systemUTC(), maxInflight, principalMaxInflight,
                Duration.ofSeconds(Math.max(60, leaseTtlSeconds)));
    }

    /** Test seam: lets the suite advance time instead of sleeping. */
    ResourceGovernor(java.time.Clock clock) {
        this(clock, DEFAULT_RUN_MAX_INFLIGHT, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT, DEFAULT_RUN_LEASE_TTL);
    }

    /** Test seam: a deterministic clock plus an explicit workspace run ceiling/TTL. */
    ResourceGovernor(java.time.Clock clock, int maxInflight, Duration runLeaseTtl) {
        this(clock, maxInflight, DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT, runLeaseTtl);
    }

    /**
     * Test seam: both layers explicit. {@code principalMaxInflight == null} is the <b>only</b> way to
     * obtain an unlimited principal layer, and it is unreachable from configuration — the counter-proof
     * "second run is no longer refused once this layer is off" needs exactly that seam, otherwise the
     * reading could not distinguish this layer from the workspace layer refusing.
     */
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

    /**
     * The two leases one admitted run holds: the outer workspace slot and the inner principal slot.
     * Both are bound to the run id together, so the terminal path frees both (never half of them).
     */
    public record RunAdmission(Lease workspace, Lease principal) {

        public RunAdmission {
            if (workspace == null || principal == null) {
                throw new IllegalArgumentException("A run admission needs both layer leases");
            }
        }

        /** Both leases in the order they were borrowed; convenience for {@link #bindToRun}. */
        public List<Lease> leases() {
            return List.of(workspace, principal);
        }
    }

    /**
     * task-1200: the <b>workspace layer alone</b>. Package-private on purpose (task-1239): production
     * admission must go through {@link #acquireRun(String, String)} so the principal layer cannot be
     * bypassed; only the workspace-layer unit tests (same package) call this.
     */
    Lease acquireRun(String workspaceId) {
        return tryAcquire(ResourceKey.run(workspaceId), runLimit, runLeaseTtl);
    }

    /**
     * task-1239: admit one chat run of {@code workspaceId} driven by {@code principalRef}, judging
     * <b>both</b> layers with a fixed order: <b>workspace first, then principal</b>. A refusal from
     * either layer is a {@code 429 RESOURCE_EXHAUSTED} whose {@code scope} names the layer
     * ({@code run:<workspaceId>} / {@code run:principal:<ref>}).
     *
     * <p>Atomic: if the principal layer refuses, the already-borrowed workspace lease is released
     * before rethrowing, so a refused request never leaves half a lease behind (checklist R2/R3).</p>
     */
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

    /** The configured run ceiling; exposed for diagnostics/tests only. */
    public LimitSpec runLimit() {
        return runLimit;
    }

    /** The configured per-principal run ceiling; exposed for diagnostics/tests only. */
    public LimitSpec principalRunLimit() {
        return principalRunLimit;
    }

    /**
     * Admit one unit of work, or refuse with {@code 429 RESOURCE_EXHAUSTED}.
     *
     * <p>Callers must invoke this <b>before</b> persisting anything for the work (checklist R2:
     * a refused request must not leave a row behind).</p>
     *
     * @param ttl how long the slot may stay borrowed without a {@link #release}; pass the lifetime
     *            of the thing that borrowed it (for a credential lease, the lease TTL)
     */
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

    /**
     * Associates the slots borrowed for one unit of work (currently a chat run) with its id, so a
     * terminal path far away from the admission thread can release them by id alone.
     *
     * <p>The entry is bounded: it expires together with the last slot it holds (same TTL as the
     * governor lease), so a run that never reaches a terminal state — process kill, hung worker —
     * leaves an entry that is purged on the next touch instead of growing the map forever.</p>
     */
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

    /**
     * Releases every slot borrowed for one run and <b>removes</b> its bookkeeping entry. Idempotent:
     * an unknown or already released run is a no-op, so a cancellation callback racing the stream
     * terminal can never double-release.
     */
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

    /** Slots still bound to one run; used by tests and diagnostics. */
    public int inflightForRun(String runId) {
        purgeExpiredRunSlots(clock.instant());
        RunSlots slots = runId == null ? null : runSlots.get(runId);
        return slots == null ? 0 : slots.leases().size();
    }

    /** Drops bookkeeping whose slots are already past their TTL (crash/hang safety net). */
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

    /** Idempotent: an unknown or already released lease is a no-op, never a negative counter. */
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

    /** Records consumed tokens against the key's current window (no-op without a configured window). */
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

    /** Outstanding (non-expired) borrows for one key; used by tests and diagnostics. */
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
