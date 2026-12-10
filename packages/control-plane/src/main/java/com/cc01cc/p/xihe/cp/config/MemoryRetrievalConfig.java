package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.principal.service.MemoryRetrievalService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

/**
 * task-1917: the only place the memory scoring constants are declared.
 *
 * <p>These are execution-policy constants, not tenant business configuration: a run must not
 * silently rank memory differently because a workspace happened to override a default. The values
 * are still deploy-time overridable ({@code cp.memory.*} / {@code XIHE_CP_MEMORY_*}), which keeps
 * the defaults in one readable place instead of scattered through services and tests.</p>
 */
@Configuration
public class MemoryRetrievalConfig {

    @Bean
    public MemoryRetrievalService memoryRetrievalService(
            @Value("${cp.memory.retrieval.relevance-weight:0.35}") float relevanceWeight,
            @Value("${cp.memory.retrieval.importance-weight:0.30}") float importanceWeight,
            @Value("${cp.memory.retrieval.recency-weight:0.20}") float recencyWeight,
            @Value("${cp.memory.retrieval.confidence-weight:0.15}") float confidenceWeight,
            @Value("${cp.memory.retrieval.half-life-days:30}") long halfLifeDays) {
        if (halfLifeDays < 1) {
            throw new IllegalArgumentException("cp.memory.retrieval.half-life-days must be >= 1");
        }
        return new MemoryRetrievalService(new MemoryRetrievalService.Weights(
                relevanceWeight, importanceWeight, recencyWeight, confidenceWeight,
                Duration.ofDays(halfLifeDays)));
    }

    @Bean
    public MemoryDecayPolicy memoryDecayPolicy(
            @Value("${cp.memory.decay.slow-half-life-days:180}") long slowDays,
            @Value("${cp.memory.decay.normal-half-life-days:30}") long normalDays,
            @Value("${cp.memory.decay.fast-half-life-days:7}") long fastDays) {
        return new MemoryDecayPolicy(Map.of(
                com.cc01cc.p.xihe.cp.principal.entity.AgentMemory.DECAY_SLOW, Duration.ofDays(slowDays),
                com.cc01cc.p.xihe.cp.principal.entity.AgentMemory.DECAY_NORMAL, Duration.ofDays(normalDays),
                com.cc01cc.p.xihe.cp.principal.entity.AgentMemory.DECAY_FAST, Duration.ofDays(fastDays)));
    }
}
