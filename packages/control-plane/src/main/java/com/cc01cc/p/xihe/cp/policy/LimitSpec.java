package com.cc01cc.p.xihe.cp.policy;

public record LimitSpec(Integer maxInflight, Integer maxQueue, Long windowTokenBudget, Integer windowSeconds) {
    public static final LimitSpec UNLIMITED = new LimitSpec(null, null, null, null);
    public LimitSpec {
        if (maxInflight != null && maxInflight < 1) {
            throw new IllegalArgumentException("maxInflight must be positive");
        }
        if (maxQueue != null && maxQueue < 0) {
            throw new IllegalArgumentException("maxQueue must not be negative");
        }
        if (windowTokenBudget != null && windowTokenBudget < 1) {
            throw new IllegalArgumentException("windowTokenBudget must be positive");
        }
        if (windowSeconds != null && windowSeconds < 1) {
            throw new IllegalArgumentException("windowSeconds must be positive");
        }
    }
    public boolean hasInflightCeiling() {
        return maxInflight != null;
    }
    public boolean hasQueueCeiling() {
        return maxQueue != null;
    }
    public boolean hasTokenWindow() {
        return windowTokenBudget != null && windowSeconds != null;
    }
}
