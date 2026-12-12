package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public class MemoryRetrievalService {
    public record Weights(float relevance, float importance, float recency, float confidence,
                          Duration halfLife) {
        public Weights {
            requireUnit("relevance", relevance);
            requireUnit("importance", importance);
            requireUnit("recency", recency);
            requireUnit("confidence", confidence);
            if (halfLife == null || halfLife.isZero() || halfLife.isNegative()) {
                throw new IllegalArgumentException("memory recency half-life must be positive");
            }
        }
    }
    public record Admission(AgentMemory memory, double score, int tokens,
                            AgentMemoryInjectionService.InjectedContent injected) {}
    public record Selection(List<Admission> admitted, boolean truncated, int usedTokens,
                            int omittedEntries) {}
    @FunctionalInterface
    public interface Relevance {
        float score(AgentMemory memory);
    }
    private final Weights weights;
    public MemoryRetrievalService(Weights weights) {
        this.weights = weights;
    }
    public Weights weights() {
        return weights;
    }
    public static Resolution resolve(WriteMode mode, AgentMemory existing) {
        if (mode == null) {
            throw new IllegalArgumentException("memory resolution mode is required");
        }
        if (existing == null) {
            return mode == WriteMode.ADD
                    ? new Resolution(WriteMode.ADD, null, null, false)
                    : new Resolution(mode, null, null, true);
        }
        return switch (mode) {
            case ADD -> new Resolution(WriteMode.NOOP, existing.getId(), null, true);
            case UPDATE -> {
                if (AgentMemory.STATE_SUPERSEDED.equals(existing.getLifecycleState())
                        || AgentMemory.STATE_INVALIDATED.equals(existing.getLifecycleState())) {
                    throw new IllegalArgumentException(
                            "a terminal memory state cannot be superseded again");
                }
                yield new Resolution(WriteMode.UPDATE, existing.getId(), null, false);
            }
            case CONFLICT -> {
                UUID group = existing.getConflictGroupId();
                if (group == null) {
                    group = UUID.randomUUID();
                }
                yield new Resolution(WriteMode.CONFLICT, existing.getId(), group, false);
            }
            case NOOP -> new Resolution(WriteMode.NOOP, existing.getId(), null, true);
        };
    }
    public enum WriteMode { ADD, UPDATE, CONFLICT, NOOP }
    public record Resolution(WriteMode mode, UUID predecessorId, UUID conflictGroupId, boolean noOp) {}
    public Selection select(List<AgentMemory> rows, int maxEntries, int maxTokens, Instant now) {
        return select(rows, maxEntries, maxTokens, now, null);
    }
    public Selection select(List<AgentMemory> rows, int maxEntries, int maxTokens, Instant now,
                            Relevance relevance) {
        if (maxEntries < 0) {
            throw new IllegalArgumentException("memory maxEntries must be non-negative");
        }
        if (maxTokens < 0) {
            throw new IllegalArgumentException("memory maxTokens must be non-negative");
        }
        Instant at = now == null ? Instant.now() : now;
        List<Scored> scored = new ArrayList<>();
        for (AgentMemory row : rows) {
            if (row == null) {
                continue;
            }
            float rel = relevance == null ? 0.5f : relevance.score(row);
            requireUnit("relevance result", rel);
            scored.add(new Scored(row, score(row, rel, at)));
        }
        scored.sort(ORDER);
        List<Admission> admitted = new ArrayList<>();
        int used = 0;
        boolean truncated = false;
        for (Scored candidate : scored) {
            if (admitted.size() >= maxEntries) {
                truncated = true;
                break;
            }
            AgentMemoryInjectionService.InjectedContent injected =
                    AgentMemoryInjectionService.summarize(candidate.memory().getContent());
            int tokens = AgentMemoryInjectionService.estimateTokens(injected.content());
            boolean pinned = candidate.memory().isPinned();
            if (!pinned && used + tokens > maxTokens) {
                truncated = true;
                break;
            }
            used += tokens;
            admitted.add(new Admission(candidate.memory(), candidate.score(), tokens, injected));
        }
        return new Selection(List.copyOf(admitted), truncated, used, scored.size() - admitted.size());
    }
    private double score(AgentMemory memory, float relevance, Instant now) {
        float importance = unitOrDefault(memory.getImportance());
        float confidence = unitOrDefault(memory.getConfidence());
        double recency = recency(memory.getUpdatedAt(), now);
        return weights.relevance() * relevance
                + weights.importance() * importance
                + weights.recency() * recency
                + weights.confidence() * confidence;
    }
    private double recency(Instant updatedAt, Instant now) {
        if (updatedAt == null || !updatedAt.isBefore(now)) {
            return 1.0;
        }
        double ageSeconds = Duration.between(updatedAt, now).toSeconds();
        double halfLifeSeconds = weights.halfLife().toSeconds();
        return Math.pow(2.0, -ageSeconds / halfLifeSeconds);
    }
    private static float unitOrDefault(Float value) {
        if (value == null || Float.isNaN(value)) {
            return 0.5f;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }
    private static void requireUnit(String label, float value) {
        if (Float.isNaN(value) || value < 0.0f || value > 1.0f) {
            throw new IllegalArgumentException("memory " + label + " must be within 0..1");
        }
    }
    private record Scored(AgentMemory memory, double score) {}
    private static final Comparator<Scored> ORDER = Comparator
            .comparingInt((Scored scored) -> scored.memory().isPinned() ? 0 : 1)
            .thenComparing(Comparator.comparingDouble(Scored::score).reversed())
            .thenComparing(scored -> idOf(scored.memory()));
    private static String idOf(AgentMemory memory) {
        UUID id = memory.getId();
        return id == null ? "" : id.toString();
    }
}
