package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.MemoryDecayPolicy;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1917 phase B rule tests that do not need a Spring context.
 *
 * <p>The real-PostgreSQL sweeper test exists separately; this class keeps the expiry predicate and
 * the policy vocabulary verifiable while a parallel lane's unfinished bean blocks application startup.
 * It does not replace the persistence/idempotency evidence.</p>
 */
class MemoryDecayPolicyTest {

    private static final MemoryDecayPolicy POLICY = new MemoryDecayPolicy(Map.of(
            AgentMemory.DECAY_SLOW, Duration.ofDays(180),
            AgentMemory.DECAY_NORMAL, Duration.ofDays(30),
            AgentMemory.DECAY_FAST, Duration.ofDays(7)));

    @Test
    void declaredExpiryWinsEvenWithoutADecayClass() {
        AgentMemory memory = memory(AgentMemory.DECAY_NONE);
        memory.setExpiresAt(Instant.parse("2026-12-06T23:59:59Z"));

        assertTrue(MemoryDecaySweeper.isExpired(memory, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
    }

    @Test
    void declaredValidToIsAnExpiryToo() {
        AgentMemory memory = memory(null);
        memory.setValidTo(Instant.parse("2026-12-06T00:00:00Z"));

        assertTrue(MemoryDecaySweeper.isExpired(memory, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
    }

    @Test
    void decayClassUsesItsDeclaredHalfLife() {
        AgentMemory fast = memory(AgentMemory.DECAY_FAST);
        fast.setUpdatedAt(Instant.parse("2026-11-29T00:00:00Z"));
        AgentMemory slow = memory(AgentMemory.DECAY_SLOW);
        slow.setUpdatedAt(Instant.parse("2026-11-29T00:00:00Z"));

        assertTrue(MemoryDecaySweeper.isExpired(fast, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
        assertFalse(MemoryDecaySweeper.isExpired(slow, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
    }

    @Test
    void noneAndUncDeclaredDoNotAgeByAGuess() {
        AgentMemory none = memory(AgentMemory.DECAY_NONE);
        none.setUpdatedAt(Instant.parse("1970-01-02T00:00:00Z"));
        AgentMemory undeclared = memory(null);
        undeclared.setUpdatedAt(Instant.parse("1970-01-02T00:00:00Z"));

        assertFalse(MemoryDecaySweeper.isExpired(none, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
        assertFalse(MemoryDecaySweeper.isExpired(undeclared, Instant.parse("2026-12-07T00:00:00Z"),
                POLICY));
    }

    @Test
    void policyRejectsNoneAndOutOfRangeHalfLives() {
        assertThrows(IllegalArgumentException.class, () -> new MemoryDecayPolicy(
                Map.of(AgentMemory.DECAY_NONE, Duration.ofDays(1))));
        assertThrows(IllegalArgumentException.class, () -> new MemoryDecayPolicy(
                Map.of(AgentMemory.DECAY_FAST, Duration.ZERO)));
        assertThrows(IllegalArgumentException.class, () -> new MemoryDecayPolicy(
                Map.of("decades", Duration.ofDays(1))));
    }

    private static AgentMemory memory(String decayClass) {
        AgentMemory memory = new AgentMemory();
        memory.setContent("x");
        memory.setContentSha256("0".repeat(64));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test");
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setDecayClass(decayClass);
        memory.setUpdatedAt(Instant.parse("2026-12-01T00:00:00Z"));
        return memory;
    }
}
