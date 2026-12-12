package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

public record MemoryDecayPolicy(Map<String, Duration> halfLives) {
    public MemoryDecayPolicy {
        Map<String, Duration> copy = new LinkedHashMap<>();
        if (halfLives != null) {
            halfLives.forEach((decayClass, duration) -> {
                if (!AgentMemory.DECAY_CLASSES.contains(decayClass)
                        || AgentMemory.DECAY_NONE.equals(decayClass)) {
                    throw new IllegalArgumentException("unknown decaying memory class: " + decayClass);
                }
                if (duration == null || duration.isZero() || duration.isNegative()) {
                    throw new IllegalArgumentException(
                            "memory decay half-life must be positive: " + decayClass);
                }
                copy.put(decayClass, duration);
            });
        }
        halfLives = Map.copyOf(copy);
    }
    public Optional<Duration> halfLife(String decayClass) {
        if (decayClass == null || AgentMemory.DECAY_NONE.equals(decayClass)) {
            return Optional.empty();
        }
        return Optional.ofNullable(halfLives.get(decayClass));
    }
}
