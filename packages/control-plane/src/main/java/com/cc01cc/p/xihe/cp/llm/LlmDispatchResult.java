package com.cc01cc.p.xihe.cp.llm;

/**
 * Outcome of one passthrough dispatch (task-1201). {@code ttftMs} is time to first response byte off
 * the provider stream — the number the "no buffering" criterion is measured against.
 */
public record LlmDispatchResult(
        int httpStatus,
        boolean streamed,
        long ttftMs,
        long totalMs,
        LlmUsage usage) {}
