package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1917 phase A: the pure ordering/budget rule, no Spring context.
 *
 * <p>The tests are deliberately identical in shape to the card's proposed phase-A cases so a later
 * wiring change can keep them as the contract. They also pin the two properties that would be easy to
 * lose in a refactor: pinned never falls behind a higher score, and equal scores have a stable id
 * tiebreak.</p>
 */
class MemoryRetrievalServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
    private static final MemoryRetrievalService.Weights WEIGHTS = new MemoryRetrievalService.Weights(
            0.35f, 0.30f, 0.20f, 0.15f, Duration.ofDays(30));

    private final MemoryRetrievalService retrieval = new MemoryRetrievalService(WEIGHTS);

    @Test
    void pinnedBeatsHigherScoreAndSurvivesTruncation() {
        AgentMemory pinned = memory("pinned, low importance", true, 0.0f, 0.0f, 400);
        AgentMemory fresh = memory("fresh, high importance", false, 1.0f, 1.0f, 1);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(fresh, pinned), 24, 1_000, NOW);

        assertEquals(List.of(pinned.getId(), fresh.getId()), ids(selection),
                "a pin is an explicit keep, not a score to be beaten");

        MemoryRetrievalService.Selection tight = retrieval.select(
                List.of(fresh, pinned), 24, 10, NOW);
        assertTrue(ids(tight).contains(pinned.getId()),
                "pinned must survive a token cap that would otherwise drop it");
        assertTrue(tight.truncated());
        assertTrue(tight.usedTokens() > 10,
                "the pinned overrun is visible in the used-token reading");
    }

    @Test
    void scoreIsStableOnTies() {
        AgentMemory a = memory("same score a", false, 0.5f, 0.5f, 1,
                UUID.fromString("00000000-0000-0000-0000-00000000000a"));
        AgentMemory b = memory("same score b", false, 0.5f, 0.5f, 1,
                UUID.fromString("00000000-0000-0000-0000-00000000000b"));

        MemoryRetrievalService.Selection first = retrieval.select(List.of(b, a), 24, 4_000, NOW);
        MemoryRetrievalService.Selection second = retrieval.select(List.of(a, b), 24, 4_000, NOW);

        assertEquals(ids(first), ids(second), "input order must not change the selection order");
        assertEquals(List.of(a.getId(), b.getId()), ids(first),
                "the id tiebreak is ascending and deterministic");
    }

    @Test
    void budgetTruncatesAtTokenCapAndReportsIt() {
        AgentMemory first = memory("x".repeat(200), false, 0.5f, 0.5f, 1);
        AgentMemory second = memory("y".repeat(200), false, 0.5f, 0.5f, 2);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(first, second), 24, 150, NOW);

        assertEquals(1, selection.admitted().size());
        assertTrue(selection.truncated());
        assertTrue(selection.usedTokens() <= 150);
        assertEquals(1, selection.omittedEntries());
    }

    @Test
    void longContentIsSummarizedBeforeTheTokenCut() {
        String longContent = "a".repeat(AgentMemoryInjectionService.MAX_INJECTED_CONTENT_CHARS + 400);
        AgentMemory oversized = memory(longContent, false, 0.5f, 0.5f, 1);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(oversized), 24, 4_000, NOW);

        MemoryRetrievalService.Admission admission = selection.admitted().getFirst();
        assertTrue(admission.injected().truncated(),
                "the row exceeds the system-slot display bound");
        assertEquals(longContent.length(), admission.injected().originalLength());
        assertTrue(admission.injected().content().length()
                <= AgentMemoryInjectionService.MAX_INJECTED_CONTENT_CHARS,
                "the summary is at most the declared display bound");
        assertEquals(AgentMemoryInjectionService.estimateTokens(admission.injected().content()),
                admission.tokens(),
                "the budget must be priced with the text that will actually be injected");
        assertTrue(admission.injected().content().endsWith("…"),
                "the cut is visible so a partial body cannot be mistaken for the whole body");
    }

    @Test
    void anOversizedRowDoesNotConsumeTheWholeBudget() {
        String longContent = "z".repeat(8_000);
        AgentMemory oversized = memory(longContent, false, 0.5f, 0.5f, 1);
        AgentMemory shortRow = memory("short assertion", false, 0.5f, 0.5f, 2);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(oversized, shortRow), 24, 300, NOW);

        assertEquals(2, selection.admitted().size(),
                "an 8k body is injected as its bounded summary, not as 4000 tokens");
        assertTrue(selection.usedTokens() <= 300);
    }

    @Test
    void shortContentIsPassedThroughUnchanged() {
        AgentMemory shortRow = memory("short assertion", false, 0.5f, 0.5f, 1);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(shortRow), 24, 4_000, NOW);

        MemoryRetrievalService.Admission admission = selection.admitted().getFirst();
        assertEquals("short assertion", admission.injected().content());
        assertFalse(admission.injected().truncated());
        assertEquals(15, admission.injected().originalLength());
        assertEquals(AgentMemoryInjectionService.estimateTokens("short assertion"),
                admission.tokens());
    }

    @Test
    void summarizeKeepsValidUtf16AndReportsTheCodePointLength() {
        String emoji = "😀";
        String oversized = "a".repeat(AgentMemoryInjectionService.MAX_INJECTED_CONTENT_CHARS - 2)
                + emoji + "tail";

        AgentMemoryInjectionService.InjectedContent injected =
                AgentMemoryInjectionService.summarize(oversized);

        assertTrue(injected.truncated());
        assertEquals(oversized.codePointCount(0, oversized.length()), injected.originalLength());
        assertTrue(injected.content().endsWith("…"));
        assertTrue(injected.content().length() <= AgentMemoryInjectionService.MAX_INJECTED_CONTENT_CHARS,
                "the summary never exceeds the declared display bound");
        char last = injected.content().charAt(injected.content().length() - 2);
        assertFalse(Character.isHighSurrogate(last),
                "a surrogate pair must never be split by the cut");
    }

    @Test
    void maxEntriesCapsWithoutClaimingATokenCut() {
        AgentMemory first = memory("one", false, 0.5f, 0.5f, 1);
        AgentMemory second = memory("two", false, 0.5f, 0.5f, 2);
        AgentMemory third = memory("three", false, 0.5f, 0.5f, 3);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(first, second, third), 2, 4_000, NOW);

        assertEquals(2, selection.admitted().size());
        assertTrue(selection.truncated());
        assertEquals(1, selection.omittedEntries());
        assertTrue(selection.usedTokens() < 4_000);
    }

    @Test
    void missingImportanceOrConfidenceFallsBackConservatively() {
        AgentMemory missing = memory("missing scores", false, null, null, 1);
        AgentMemory high = memory("explicitly high", false, 1.0f, 1.0f, 2);

        MemoryRetrievalService.Selection selection = retrieval.select(
                List.of(missing, high), 24, 4_000, NOW);

        assertEquals(List.of(high.getId(), missing.getId()), ids(selection),
                "missing values are 0.5, never an invented high score");
    }

    @Test
    void relevanceParticipatesOnlyWhenSupplied() {
        AgentMemory old = memory("old but relevant", false, 0.5f, 0.5f, 400);
        AgentMemory fresh = memory("fresh but irrelevant", false, 0.5f, 0.5f, 1);
        AgentMemory relevant = memory("relevant", false, 0.5f, 0.5f, 2);

        MemoryRetrievalService.Selection neutral = retrieval.select(
                List.of(old, fresh, relevant), 24, 4_000, NOW);
        assertEquals(fresh.getId(), ids(neutral).getFirst(),
                "without a query signal, recency is the only differentiator");

        MemoryRetrievalService.Selection scored = retrieval.select(
                List.of(old, fresh, relevant), 24, 4_000, NOW,
                memory -> memory.getId().equals(old.getId()) ? 1.0f : 0.0f);
        assertEquals(old.getId(), ids(scored).getFirst(),
                "a caller-supplied relevance signal must be able to outrank recency");
    }

    @Test
    void invalidWeightsAndRelevanceAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new MemoryRetrievalService.Weights(
                1.1f, 0.0f, 0.0f, 0.0f, Duration.ofDays(1)));
        assertThrows(IllegalArgumentException.class, () -> new MemoryRetrievalService.Weights(
                0.0f, 0.0f, 1.0f, 0.0f, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> retrieval.select(
                List.of(memory("bad relevance", false, 0.5f, 0.5f, 1)), 24, 4_000, NOW,
                ignored -> 2.0f));
    }

    @Test
    void addUpdateConflictAndNoopResolveAgainstAnExplicitPredecessor() {
        AgentMemory predecessor = memory("predecessor", false, 0.5f, 0.5f, 1);

        MemoryRetrievalService.Resolution add = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.ADD, null);
        assertEquals(MemoryRetrievalService.WriteMode.ADD, add.mode());
        assertNull(add.predecessorId());
        assertFalse(add.noOp());

        MemoryRetrievalService.Resolution noop = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.ADD, predecessor);
        assertEquals(MemoryRetrievalService.WriteMode.NOOP, noop.mode());
        assertEquals(predecessor.getId(), noop.predecessorId());
        assertTrue(noop.noOp());

        MemoryRetrievalService.Resolution update = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.UPDATE, predecessor);
        assertEquals(MemoryRetrievalService.WriteMode.UPDATE, update.mode());
        assertEquals(predecessor.getId(), update.predecessorId());
        assertNull(update.conflictGroupId());

        MemoryRetrievalService.Resolution conflict = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.CONFLICT, predecessor);
        assertEquals(MemoryRetrievalService.WriteMode.CONFLICT, conflict.mode());
        assertEquals(predecessor.getId(), conflict.predecessorId());
        assertTrue(conflict.conflictGroupId() != null,
                "a conflict needs a stable group so both members can be found later");
    }

    @Test
    void conflictMembersShareOneGroup() {
        AgentMemory first = memory("first side", false, 0.5f, 0.5f, 1);
        AgentMemory second = memory("second side", false, 0.5f, 0.5f, 2);

        MemoryRetrievalService.Resolution one = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.CONFLICT, first);
        first.setConflictGroupId(one.conflictGroupId());
        MemoryRetrievalService.Resolution two = MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.CONFLICT, first);

        assertEquals(one.conflictGroupId(), two.conflictGroupId(),
                "a later member joins the existing group instead of opening a second one");
        assertEquals(one.conflictGroupId(), first.getConflictGroupId());
    }

    @Test
    void terminalRowsCannotBeSupersededAgain() {
        AgentMemory superseded = memory("already superseded", false, 0.5f, 0.5f, 1);
        superseded.setLifecycleState(AgentMemory.STATE_SUPERSEDED);
        AgentMemory invalidated = memory("already invalidated", false, 0.5f, 0.5f, 2);
        invalidated.setLifecycleState(AgentMemory.STATE_INVALIDATED);

        assertThrows(IllegalArgumentException.class, () -> MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.UPDATE, superseded));
        assertThrows(IllegalArgumentException.class, () -> MemoryRetrievalService.resolve(
                MemoryRetrievalService.WriteMode.UPDATE, invalidated));
    }

    private static List<UUID> ids(MemoryRetrievalService.Selection selection) {
        return selection.admitted().stream().map(admission -> admission.memory().getId()).toList();
    }

    private static AgentMemory memory(String content, boolean pinned, Float importance,
                                     Float confidence, int ageMinutes) {
        return memory(content, pinned, importance, confidence, ageMinutes, UUID.randomUUID());
    }

    private static AgentMemory memory(String content, boolean pinned, Float importance,
                                     Float confidence, int ageMinutes, UUID id) {
        AgentMemory memory = new AgentMemory();
        memory.setId(id);
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setContent(content);
        memory.setContentSha256("0".repeat(64));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test");
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setPinned(pinned);
        memory.setPinnedBy(pinned ? AgentMemory.ORIGIN_UI : null);
        memory.setImportance(importance);
        memory.setConfidence(confidence);
        memory.setUpdatedAt(NOW.minus(Duration.ofMinutes(ageMinutes)));
        return memory;
    }
}
