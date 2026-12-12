package com.cc01cc.p.xihe.cp.context.summary;

import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The summarizer seam: input is the pruned projection view plus the prior
 * summary, output is a sectioned summary plus token accounting.
 *
 * <p>Implementations must not throw for operational failures: the LLM
 * implementation degrades to the rule implementation and records a
 * {@code fallbackReason}. Section vocabulary lives in {@link SummarySections}.
 */
public interface SummaryProvider {

    SummaryResult summarize(SummaryRequest request);

    /**
     * @param context         pruned projection view (projectUpTo result:
     *                        messages/metadata/epoch); read-only for providers
     * @param previousSummary prior compaction.applied summary, may be null
     * @param previousCursor  prior up_to_sequence (0 = first compaction)
     * @param trigger         auto | overflow | manual (routing is decided by the
     *                        caller; providers only echo it into logs)
     * @param runId           active chat run for pre-run/overflow gates; null for
     *                        manual compaction
     */
    record SummaryRequest(
            String sessionId,
            String workspaceId,
            String userId,
            ObjectNode context,
            String previousSummary,
            long previousCursor,
            String trigger,
            String runId,
            RunSummaryConfig runConfig) {
    }

    /**
     * The Run's admission-frozen summary configuration.
     *
     * <p>{@code payload} is the projected Agent {@code runConfig} document
     * ({@code values}/{@code digest}/{@code boundsRevision}/{@code capturedAt});
     * provider/model/connection are the {@code chat_runs} columns frozen at
     * admission. A run-scoped summary must not resolve any of these live.
     */
    record RunSummaryConfig(
            String provider,
            String model,
            String providerConnectionId,
            Long connectionRevision,
            Map<String, Object> payload) {
    }

    /**
     * @param provider       "rule" | "llm" — who actually produced the summary
     * @param model          provider/model for llm, "" for rule
     * @param durationMs     provider wall time (includes the rule fallback leg)
     * @param source         real | estimated | fallback token accounting basis
     * @param fallbackReason non-null only after a fallback; one of the fallback
     *                       codes, never free text
     * @param usage          non-null only when an LLM call completed; may
     *                       coexist with a rule provider when the LLM result
     *                       failed shrink validation
     */
    record SummaryResult(
            String summary,
            String provider,
            String model,
            long durationMs,
            String source,
            String fallbackReason,
            Map<String, Object> usage) {
    }
}
