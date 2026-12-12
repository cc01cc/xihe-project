package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SessionReadMemoryGuard {
    private static final Logger logger = LoggerFactory.getLogger(SessionReadMemoryGuard.class);
    static final long DEFAULT_THRESHOLD_BYTES = 8L * 1024 * 1024;
    private final boolean enabled;
    private final long thresholdBytes;
    public SessionReadMemoryGuard(
            @Value("${cp.read-memory-guard.enabled:false}") boolean enabled,
            @Value("${cp.read-memory-guard.threshold-bytes:" + DEFAULT_THRESHOLD_BYTES + "}") long thresholdBytes) {
        this.enabled = enabled;
        this.thresholdBytes = thresholdBytes <= 0 ? DEFAULT_THRESHOLD_BYTES : thresholdBytes;
    }
    public static SessionReadMemoryGuard disabled() {
        return new SessionReadMemoryGuard(false, DEFAULT_THRESHOLD_BYTES);
    }
    boolean isEnabled() {
        return enabled;
    }
    public void observe(String endpoint, long messages, long estimatedBytes) {
        if (!shouldEmit(estimatedBytes)) {
            return;
        }
        logger.warn("[LIFECYCLE] service=cp {}", describe(endpoint, messages, estimatedBytes));
    }
    boolean shouldEmit(long estimatedBytes) {
        return enabled && estimatedBytes >= thresholdBytes;
    }
    String describe(String endpoint, long messages, long estimatedBytes) {
        return "event=session_read_memory_guard endpoint=" + endpoint
                + " messages=" + messages
                + " estBytes=" + estimatedBytes
                + " thresholdBytes=" + thresholdBytes;
    }
}
