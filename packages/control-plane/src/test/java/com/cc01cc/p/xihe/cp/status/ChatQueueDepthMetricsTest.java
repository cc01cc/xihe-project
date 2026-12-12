package com.cc01cc.p.xihe.cp.status;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatQueueDepthMetricsTest {
    @Test
    void gaugeReportsHowManyRequestsAreParked() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RequestQueue queue = new RequestQueue();
        new ChatQueueDepthMetrics(registry, queue);
        assertEquals(0.0, registry.get(ChatQueueDepthMetrics.GAUGE).gauge().value());
        queue.enqueue("s1", "hello", null, "user1", "ws1");
        assertEquals(1.0, registry.get(ChatQueueDepthMetrics.GAUGE).gauge().value());
    }
}
