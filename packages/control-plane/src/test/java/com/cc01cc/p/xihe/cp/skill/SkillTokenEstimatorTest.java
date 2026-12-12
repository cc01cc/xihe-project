package com.cc01cc.p.xihe.cp.skill;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillTokenEstimatorTest {
    @Test
    void emptyAndNullAreZero() {
        assertEquals(0, SkillTokenEstimator.estimate(""));
        assertEquals(0, SkillTokenEstimator.estimate(null));
    }
    @Test
    void aSingleCharacterIsNeverFree() {
        assertEquals(1, SkillTokenEstimator.estimate("a"));
        assertEquals(1, SkillTokenEstimator.estimate("写"));
    }
    @Test
    void latinIsTwoCodePointsPerToken() {
        assertEquals(1, SkillTokenEstimator.estimate("ab"));
        assertEquals(2, SkillTokenEstimator.estimate("abcd"));
        assertEquals(5, SkillTokenEstimator.estimate("abcdefghij"));
    }
    @Test
    void cjkCountsByCodePointNotByte() {
        assertEquals(2, SkillTokenEstimator.estimate("写作规范"));
        assertEquals(4, SkillTokenEstimator.estimate("写作规范写作规范"));
    }
    @Test
    void astralCharactersAreOneCodePointEach() {
        assertEquals(3, "a😀b".codePointCount(0, "a😀b".length()));
        assertEquals(4, "a😀b".length());
        assertEquals(1, SkillTokenEstimator.estimate("a😀b"));
        assertEquals(1, SkillTokenEstimator.estimate("😀😀"));
        assertEquals(2, SkillTokenEstimator.estimate("😀😀😀😀"));
    }
    @Test
    void theOversizeThresholdIsStrictlyGreaterThanFiveThousand() {
        int atThreshold = SkillTokenEstimator.estimate("x".repeat(10_000));
        assertEquals(Skill.OVERSIZE_TOKENS, atThreshold);
        assertFalse(SkillTokenEstimator.isOversize(atThreshold));
        int justOver = SkillTokenEstimator.estimate("x".repeat(10_002));
        assertEquals(Skill.OVERSIZE_TOKENS + 1, justOver);
        assertTrue(SkillTokenEstimator.isOversize(justOver));
        assertEquals(Skill.OVERSIZE_TOKENS, SkillTokenEstimator.estimate("x".repeat(10_001)));
    }
    @Test
    void theThresholdMatchesTheMigrationCheck() {
        assertTrue(SkillTokenEstimator.isOversize(Skill.OVERSIZE_TOKENS + 1));
        assertFalse(SkillTokenEstimator.isOversize(Skill.OVERSIZE_TOKENS));
        assertFalse(SkillTokenEstimator.isOversize(0));
    }
}
