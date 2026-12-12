package com.cc01cc.p.xihe.cp.llm;

public record LlmDispatchResult(
        int httpStatus,
        boolean streamed,
        long ttftMs,
        long totalMs,
        LlmUsage usage) {}
