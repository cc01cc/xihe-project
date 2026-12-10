package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * task-1917: the one memory-internal ordering and truncation rule.
 *
 * <p>{@link MemoryReadService} owns which rows may be read (active, live, injectable); this service
 * owns the order they enter the memory slot in and the budget cut. Keeping the two apart means a
 * future lifecycle state cannot change the scoring formula, and a weight change cannot accidentally
 * widen the read face.</p>
 *
 * <p>Score: {@code w1*relevance + w2*importance + w3*recency + w4*confidence}. Pinned rows are
 * ranked ahead of every unpinned row, regardless of the weighted score, because the operator's pin
 * is an explicit "must survive" statement. Within each pinned group the weighted score decides.
 * Ties fall back to id so the order is deterministic across runs.</p>
 *
 * <p>Why relevance is supplied by the caller: the current store is PostgreSQL without a vector
 * index (the card explicitly forbids one). A run that has no query-specific signal passes a
 * neutral value; the remaining three terms still order memory. When a caller does have a signal, it
 * is a 0..1 number and participates without this service inventing a second retrieval system.</p>
 */
public class MemoryRetrievalService {

    /** D29-33 keeps content bounded; the token estimate must stay char/2 to match the Agent budget pool. */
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

    /**
     * One admitted row plus the readings the caller can assert without recomputing the score.
     *
     * <p>{@code injected} is the exact bounded text this admission was priced with. Carrying it
     * here is what stops the budget estimate and the system slot from drifting apart: the caller
     * must emit {@code injected.content()}, never {@code memory.getContent()}.</p>
     */
    public record Admission(AgentMemory memory, double score, int tokens,
                            AgentMemoryInjectionService.InjectedContent injected) {}

    /** Result of one ordered, budgeted selection. */
    public record Selection(List<Admission> admitted, boolean truncated, int usedTokens,
                            int omittedEntries) {}

    /** A caller-supplied relevance function; absent means "no query-specific signal". */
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

    /**
     * Resolves the non-destructive part of task-1917's write vocabulary against an explicit
     * predecessor.
     *
     * <p>{@code ADD} and {@code NOOP} are already decided by the content dedupe in
     * {@link MemoryWriteService}; this method only exists for the two cases the content hash cannot
     * decide. The caller must name the row (or conflict group) it is acting on: V267 has no semantic
     * key column, so guessing "same key" from content would be the exact false merge task-1927's
     * review warned about.</p>
     *
     * <p>No state is mutated here. The method returns the transition the caller is allowed to apply,
     * keeping this service a pure scoring/decision layer and leaving the transaction and audit to
     * {@link AgentMemoryService}.</p>
     */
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

    /**
     * @param predecessorId the row this write updates or conflicts with; null for ADD
     * @param conflictGroupId shared by all members of one conflict; null unless mode is CONFLICT
     * @param noOp true when the caller must not write a second row
     */
    public record Resolution(WriteMode mode, UUID predecessorId, UUID conflictGroupId, boolean noOp) {}

    /**
     * Orders the already-filtered rows and applies both caps.
     *
     * <p>A pinned row that does not fit the remaining token budget is still admitted: dropping the
     * operator's explicit pin to satisfy a soft component cap would make the pin meaningless. The
     * Agent's budget pool remains the hard ceiling and its floor/cap invariant stays unchanged.</p>
     */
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
            // task-1931: summarize once here, price that text, and hand the same text to entry().
            // Doing the cut in entry() instead would report a token count for text nobody receives.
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

    /**
     * Exponential half-life: {@code 2^(-age/halfLife)}. A missing/updated-at-in-the-future row is
     * treated as fresh (1.0) rather than producing a value outside 0..1; the DB clock skew that can
     * put a row a few seconds ahead of the application clock is not evidence of staleness.
     */
    private double recency(Instant updatedAt, Instant now) {
        if (updatedAt == null || !updatedAt.isBefore(now)) {
            return 1.0;
        }
        double ageSeconds = Duration.between(updatedAt, now).toSeconds();
        double halfLifeSeconds = weights.halfLife().toSeconds();
        return Math.pow(2.0, -ageSeconds / halfLifeSeconds);
    }

    /**
     * Importance/confidence are 0..1 in the schema, but an older caller or a misconfigured fixture
     * must not create a score that outranks a genuinely important row. Missing values fall back to
     * the conservative 0.5 default; out-of-range values are clamped instead of thrown, because a
     * defective stored row should not make the whole run fail.
     */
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

    /** Pinned first, then score descending, then id — the order is stable for equal scores. */
    private static final Comparator<Scored> ORDER = Comparator
            .comparingInt((Scored scored) -> scored.memory().isPinned() ? 0 : 1)
            .thenComparing(Comparator.comparingDouble(Scored::score).reversed())
            .thenComparing(scored -> idOf(scored.memory()));

    private static String idOf(AgentMemory memory) {
        UUID id = memory.getId();
        return id == null ? "" : id.toString();
    }
}
