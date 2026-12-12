package com.cc01cc.p.xihe.cp.chat;

import java.util.Map;
import java.util.Set;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class ChatActiveRunRegistry {
    private final Map<String, Set<String>> activeRuns = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Instant>> handedOffRuns = new ConcurrentHashMap<>();
    private final Map<String, String> reservations = new ConcurrentHashMap<>();
    boolean claim(String sessionId, String runId) {
        return runIds(sessionId).add(runId);
    }
    boolean release(String sessionId, String runId) {
        forgetHandedOff(sessionId, runId);
        Set<String> runIds = activeRuns.get(sessionId);
        if (runIds == null) {
            return false;
        }
        boolean removed = runIds.remove(runId);
        if (runIds.isEmpty()) {
            activeRuns.remove(sessionId, runIds);
        }
        return removed;
    }
    void restore(String sessionId, String runId) {
        runIds(sessionId).add(runId);
    }
    boolean markHandedOff(String sessionId, String runId, Instant at) {
        if (!isRunActiveLocally(runId)) {
            return false;
        }
        handedOffIds(sessionId).put(runId, at);
        return true;
    }
    boolean resumeHandedOff(String sessionId, String runId) {
        Map<String, Instant> parked = handedOffRuns.get(sessionId);
        if (parked != null && parked.remove(runId) != null) {
            forgetHandedOff(sessionId, runId);
            runIds(sessionId).add(runId);
            return true;
        }
        return claim(sessionId, runId);
    }
    boolean isHandedOff(String runId) {
        if (runId == null) {
            return false;
        }
        for (Map<String, Instant> runIds : handedOffRuns.values()) {
            if (runIds.containsKey(runId)) {
                return true;
            }
        }
        return false;
    }
    boolean isHandedOffBefore(String runId, Instant cutoff) {
        if (runId == null || cutoff == null) {
            return false;
        }
        for (Map<String, Instant> runIds : handedOffRuns.values()) {
            Instant at = runIds.get(runId);
            if (at != null && at.isBefore(cutoff)) {
                return true;
            }
        }
        return false;
    }
    private void forgetHandedOff(String sessionId, String runId) {
        Map<String, Instant> runIds = handedOffRuns.get(sessionId);
        if (runIds == null) {
            return;
        }
        runIds.remove(runId);
        if (runIds.isEmpty()) {
            handedOffRuns.remove(sessionId, runIds);
        }
    }
    private Map<String, Instant> handedOffIds(String sessionId) {
        return handedOffRuns.computeIfAbsent(sessionId, ignored -> new ConcurrentHashMap<>());
    }
    boolean hasActive(String sessionId) {
        Set<String> runIds = activeRuns.get(sessionId);
        return runIds != null && !runIds.isEmpty();
    }
    Set<String> activeRunIds(String sessionId) {
        Set<String> runIds = activeRuns.get(sessionId);
        return runIds == null ? Set.of() : Set.copyOf(runIds);
    }
    boolean isRunActiveLocally(String runId) {
        if (runId == null) {
            return false;
        }
        for (Set<String> runIds : activeRuns.values()) {
            if (runIds.contains(runId)) {
                return true;
            }
        }
        return false;
    }
    boolean tryReserve(String key, String token) {
        return reservations.putIfAbsent(key, token) == null;
    }
    boolean ownsReservation(String key, String token) {
        return token != null && token.equals(reservations.get(key));
    }
    boolean releaseReservation(String key, String token) {
        return reservations.remove(key, token);
    }
    private Set<String> runIds(String sessionId) {
        return activeRuns.computeIfAbsent(sessionId, ignored -> ConcurrentHashMap.newKeySet());
    }
}
