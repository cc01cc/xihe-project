package com.cc01cc.p.xihe.cp.context.summary;

import tools.jackson.databind.node.ObjectNode;
import java.util.Map;

public interface SummaryProvider {
    SummaryResult summarize(SummaryRequest request);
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
    record RunSummaryConfig(
            String provider,
            String model,
            String providerConnectionId,
            Long connectionRevision,
            Map<String, Object> payload) {
    }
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
