package com.cc01cc.p.xihe.cp.skill;

public final class SkillTokenEstimator {
    private SkillTokenEstimator() {}
    public static int estimate(String body) {
        if (body == null || body.isEmpty()) {
            return 0;
        }
        return Math.max(1, body.codePointCount(0, body.length()) / 2);
    }
    public static boolean isOversize(int estimatedTokens) {
        return estimatedTokens > Skill.OVERSIZE_TOKENS;
    }
}
