package com.cc01cc.p.xihe.cp.status;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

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
