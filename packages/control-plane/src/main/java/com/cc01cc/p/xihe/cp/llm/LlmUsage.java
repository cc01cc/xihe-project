package com.cc01cc.p.xihe.cp.llm;

/**
 * Provider-reported token usage, normalized across the three wire families (task-1201).
 *
 * <p>{@code null} means "the provider did not report this counter" and is deliberately distinct from
 * {@code 0}: a zero would poison cache-hit averages. The normalized names match the Agent's
 * {@code provider_usage} map ({@code input_tokens}/{@code output_tokens}/{@code cache_read_input_tokens}/
 * {@code cache_write_input_tokens}) so the two sides compare field for field.</p>
 */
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

    /** Total tokens for the regular usage wire; {@code null} unless both sides were reported. */
    public Long totalTokens() {
        if (inputTokens == null && outputTokens == null) {
            return null;
        }
        long in = inputTokens == null ? 0L : inputTokens;
        long out = outputTokens == null ? 0L : outputTokens;
        return in + out;
    }
}
