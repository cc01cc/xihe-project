package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.llm.LlmDispatchResolver.LeaseIdentity;

/**
 * Recording port for one actual provider attempt.
 *
 * <p>LLM transport owns when an attempt is recorded; the business layer owns where the run-keyed
 * audit row and usage event are persisted. Keeping the sink behind this interface prevents the
 * transport slice from loading ChatRun entities or repositories.</p>
 */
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
