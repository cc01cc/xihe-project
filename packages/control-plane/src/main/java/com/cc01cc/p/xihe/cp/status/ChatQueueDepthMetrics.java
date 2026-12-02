package com.cc01cc.p.xihe.cp.status;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * task-134 A3: the parked-request queue had no reader anywhere in {@code src/main} — a request that
 * got wedged there was invisible (no gauge, no log). This exposes its depth.
 *
 * <p>Reading it does not change behaviour; it only makes "something is sitting in the queue" a
 * number instead of a guess. The field keeps a strong reference so the gauge cannot be collected
 * away by Micrometer's weak-reference registry.</p>
 *
 * <p>task-1744 (D-1997 §6): this class moved from {@code cp.observability} to the queue's own
 * package. The old placement made observability depend on the business {@code status} slice;
 * the metric owner is the object that knows the number, the same pattern as
 * {@code SseEmitterManager}'s SSE gauge in chat. The meter name and semantics are unchanged.</p>
 */
@Component
public class ChatQueueDepthMetrics {

    public static final String GAUGE = "xihe.chat.queue.depth";

    private final Gauge depth;

    @Autowired
    public ChatQueueDepthMetrics(MeterRegistry registry, RequestQueue requestQueue) {
        this.depth = Gauge.builder(GAUGE, requestQueue, RequestQueue::size)
                .description("Chat requests parked waiting for the agent transport to recover")
                .register(registry);
    }

    Gauge depth() {
        return depth;
    }
}
