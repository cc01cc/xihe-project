package com.cc01cc.p.xihe.cp.llm;

public record LlmUsage(
        Long inputTokens,
        Long outputTokens,
        Long cacheReadInputTokens,
        Long cacheWriteInputTokens) {
    public static final LlmUsage EMPTY = new LlmUsage(null, null, null, null);
    public boolean isEmpty() {
        return inputTokens == null && outputTokens == null
                && cacheReadInputTokens == null && cacheWriteInputTokens == null;
    }
    public Long totalTokens() {
        if (inputTokens == null && outputTokens == null) {
            return null;
        }
        long in = inputTokens == null ? 0L : inputTokens;
        long out = outputTokens == null ? 0L : outputTokens;
        return in + out;
    }
}
