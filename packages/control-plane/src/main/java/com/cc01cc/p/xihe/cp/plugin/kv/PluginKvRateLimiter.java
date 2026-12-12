package com.cc01cc.p.xihe.cp.plugin.kv;

import org.springframework.stereotype.Component;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Component
public class PluginKvRateLimiter {
    static final int IDLE_EVICT_THRESHOLD = 2_048;
    static final long IDLE_EVICT_NANOS = TimeUnit.MINUTES.toNanos(10);
    private final double refillPerSecond;
    private final double burst;
    private final int concurrency;
    private final ConcurrentHashMap<UUID, Bucket> buckets = new ConcurrentHashMap<>();
    public PluginKvRateLimiter(PluginKvLimits limits) {
        this.refillPerSecond = limits.ratePerMinute() / 60.0d;
        this.burst = limits.rateBurst();
        this.concurrency = limits.rateConcurrency();
    }
    public Permit acquire(UUID bindingId) {
        long now = System.nanoTime();
        if (buckets.size() > IDLE_EVICT_THRESHOLD) {
            evictIdle(now);
        }
        Bucket bucket = buckets.computeIfAbsent(bindingId, id -> new Bucket(burst, now));
        synchronized (bucket) {
            refill(bucket, now);
            if (bucket.inFlight >= concurrency) {
                throw new PluginKvRateLimitedException(1L, "plugin binding " + bindingId
                        + " already has " + concurrency + " concurrent KV requests (QUOTA-5)");
            }
            if (bucket.tokens < 1.0d) {
                long retryAfter = Math.max(1L, (long) Math.ceil((1.0d - bucket.tokens) / refillPerSecond));
                throw new PluginKvRateLimitedException(retryAfter, "plugin binding " + bindingId
                        + " exceeded its KV rate budget (QUOTA-4)");
            }
            bucket.tokens -= 1.0d;
            bucket.inFlight++;
            bucket.lastUsedNanos = now;
        }
        return new Permit(bucket);
    }
    private void refill(Bucket bucket, long now) {
        long elapsed = now - bucket.lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        bucket.tokens = Math.min(burst, bucket.tokens + (elapsed / (double) TimeUnit.SECONDS.toNanos(1))
                * refillPerSecond);
        bucket.lastRefillNanos = now;
    }
    private void evictIdle(long now) {
        Iterator<Map.Entry<UUID, Bucket>> iterator = buckets.entrySet().iterator();
        while (iterator.hasNext()) {
            Bucket bucket = iterator.next().getValue();
            synchronized (bucket) {
                if (bucket.inFlight == 0 && now - bucket.lastUsedNanos > IDLE_EVICT_NANOS) {
                    iterator.remove();
                }
            }
        }
    }
    public static final class Permit implements AutoCloseable {
        private final Bucket bucket;
        private boolean released;
        private Permit(Bucket bucket) {
            this.bucket = bucket;
        }
        @Override
        public void close() {
            synchronized (bucket) {
                if (!released) {
                    released = true;
                    bucket.inFlight--;
                }
            }
        }
    }
    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;
        private long lastUsedNanos;
        private int inFlight;
        private Bucket(double initialTokens, long now) {
            this.tokens = initialTokens;
            this.lastRefillNanos = now;
            this.lastUsedNanos = now;
        }
    }
}
