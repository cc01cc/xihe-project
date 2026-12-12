package com.cc01cc.p.xihe.cp.runtime;

import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class RuntimeHeartbeatState {
    private volatile RuntimeHeartbeatRequest latestHeartbeat;
    public void record(RuntimeHeartbeatRequest request) {
        this.latestHeartbeat = request;
    }
    public RuntimeHeartbeatRequest latest() {
        return latestHeartbeat;
    }
    public record RuntimeHeartbeatRequest(String deviceId, String status, Instant observedAt) {
    }
}
