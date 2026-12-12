package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.llm.LlmDispatchResolver.LeaseIdentity;

public interface LlmDispatchRecorder {
    void recordAttempt(LlmRunSnapshot run,
                       String apiTypeId,
                       int apiTypeVersion,
                       String model,
                       byte[] payload,
                       int httpStatus,
                       boolean streamed,
                       long ttftMs,
                       long totalMs,
                       LlmUsage usage,
                       String authSchemeToken,
                       int attempt,
                       String outcome);
    void recordLeaseAttempt(LeaseIdentity identity,
                            String apiTypeId,
                            int apiTypeVersion,
                            String model,
                            byte[] payload,
                            int httpStatus,
                            boolean streamed,
                            long ttftMs,
                            long totalMs,
                            LlmUsage usage,
                            String authSchemeToken,
                            int attempt,
                            String outcome);
}
