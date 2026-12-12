package com.cc01cc.p.xihe.cp.plugin.kv;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PluginKvLimits {
    static final int HARD_MAX_KEYS = 20_000;
    static final int HARD_MAX_VALUE_BYTES = 262_144;
    static final int HARD_TTL_SECONDS_MAX = 7_776_000;
    static final int HARD_RATE_PER_MINUTE = 600;
    static final int HARD_RATE_BURST = HARD_RATE_PER_MINUTE;
    static final int HARD_RATE_CONCURRENCY = 32;
    private final int maxKeys;
    private final int maxValueBytes;
    private final int ttlSecondsMax;
    private final int ratePerMinute;
    private final int rateBurst;
    private final int rateConcurrency;
    public PluginKvLimits(
            @Value("${cp.plugin.kv.max-keys:${XIHE_CP_PLUGIN_KV_MAX_KEYS:10000}}") int maxKeys,
            @Value("${cp.plugin.kv.max-value-bytes:${XIHE_CP_PLUGIN_KV_MAX_VALUE_BYTES:65536}}") int maxValueBytes,
            @Value("${cp.plugin.kv.ttl-seconds-max:${XIHE_CP_PLUGIN_KV_TTL_SECONDS_MAX:2592000}}") int ttlSecondsMax,
            @Value("${cp.plugin.rate.per-min:${XIHE_CP_PLUGIN_RATE_PER_MIN:120}}") int ratePerMinute,
            @Value("${cp.plugin.rate.burst:${XIHE_CP_PLUGIN_RATE_BURST:20}}") int rateBurst,
            @Value("${cp.plugin.rate.concurrency:${XIHE_CP_PLUGIN_RATE_CONCURRENCY:8}}") int rateConcurrency) {
        this.maxKeys = requireWithin("cp.plugin.kv.max-keys", maxKeys, HARD_MAX_KEYS);
        this.maxValueBytes = requireWithin("cp.plugin.kv.max-value-bytes", maxValueBytes, HARD_MAX_VALUE_BYTES);
        this.ttlSecondsMax = requireWithin("cp.plugin.kv.ttl-seconds-max", ttlSecondsMax, HARD_TTL_SECONDS_MAX);
        this.ratePerMinute = requireWithin("cp.plugin.rate.per-min", ratePerMinute, HARD_RATE_PER_MINUTE);
        this.rateBurst = requireWithin("cp.plugin.rate.burst", rateBurst, HARD_RATE_BURST);
        this.rateConcurrency = requireWithin("cp.plugin.rate.concurrency", rateConcurrency, HARD_RATE_CONCURRENCY);
    }
    private static int requireWithin(String name, int value, int hardCap) {
        if (value < 1 || value > hardCap) {
            throw new IllegalStateException(
                    "PLAN-0691: " + name + "=" + value + " is outside 1.." + hardCap
                            + " (spec/data-plane.md §2 hard cap); fix the deployment env, "
                            + "the hard cap is frozen until M2 review");
        }
        return value;
    }
    public int maxKeys() {
        return maxKeys;
    }
    public int maxValueBytes() {
        return maxValueBytes;
    }
    public int ttlSecondsMax() {
        return ttlSecondsMax;
    }
    public int ratePerMinute() {
        return ratePerMinute;
    }
    public int rateBurst() {
        return rateBurst;
    }
    public int rateConcurrency() {
        return rateConcurrency;
    }
}
