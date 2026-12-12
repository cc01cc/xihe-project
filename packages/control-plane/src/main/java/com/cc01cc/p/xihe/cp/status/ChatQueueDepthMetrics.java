package com.cc01cc.p.xihe.cp.status;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The parked-request queue depth as a gauge: without a reader a request wedged in the queue is
 * invisible (no gauge, no log). This exposes its depth.
 *
 * <p>Reading it does not change behaviour; it only makes "something is sitting in the queue" a
 * number instead of a guess. The field keeps a strong reference so the gauge cannot be collected
 * away by Micrometer's weak-reference registry.</p>
 *
 * <p>The metric owner is the object that knows the number, so this class lives in the queue's own
 * package rather than {@code cp.observability}: that keeps observability free of a dependency on
 * the business {@code status} slice, the same pattern as {@code SseEmitterManager}'s SSE gauge
 * in chat.</p>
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
