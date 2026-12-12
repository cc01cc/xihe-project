package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class DerivedStateHintPublisher {
    private static final Logger logger = LoggerFactory.getLogger(DerivedStateHintPublisher.class);
    private final SseEmitterManager sseEmitters;
    @Autowired
    public DerivedStateHintPublisher(SseEmitterManager sseEmitters) {
        this.sseEmitters = sseEmitters;
    }
    public void publishSpawned(String parentSessionId, String childSessionId, String childRunId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("sessionId", childSessionId);
        payload.put("runId", childRunId);
        payload.put("state", "active");
        payload.put("at", Instant.now().toString());
        sendAfterCommit(parentSessionId, "derived_state_spawn_hint", childRunId, payload);
    }
    void sendAfterCommit(String parentSessionId, String event, String childRunId,
                         Map<String, String> payload) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send(parentSessionId, event, childRunId, payload);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send(parentSessionId, event, childRunId, payload);
            }
        });
    }
    private void send(String parentSessionId, String event, String childRunId,
                      Map<String, String> payload) {
        try {
            boolean delivered = sseEmitters.send(parentSessionId, "derived_state_changed", payload);
            logger.info("[LIFECYCLE] service=cp event={} parentSessionId={} childRunId={} delivered={}",
                    event, parentSessionId, childRunId, delivered);
        } catch (RuntimeException error) {
            logger.warn("[LIFECYCLE] service=cp event={}_failed parentSessionId={} childRunId={} error={}",
                    event, parentSessionId, childRunId, error.getMessage());
        }
    }
}
