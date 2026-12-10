package com.cc01cc.p.xihe.cp.chat;

import java.util.LinkedHashMap;
import java.util.Map;

/** task-1265/task-2279: the continuation envelope sent to the Agent. */
final class ChatRunAgentContinuation {

    private ChatRunAgentContinuation() {
    }

    static Map<String, Object> build(ChatRunExecContext ctx) {
        if (ctx.continuationContext == null) {
            return null;
        }
        boolean spawnJoinResume = !ctx.continuationContext.childResults().isEmpty();
        if (!spawnJoinResume
                && !ctx.continuationContext.checkpoint().equals(ctx.persistedRun.continuation())) {
            throw new IllegalStateException("Continuation dispatch event does not match ChatRun provenance");
        }
        Map<String, Object> continuation = new LinkedHashMap<>();
        ChatRunReadService.ContinuationDescriptor checkpoint = ctx.continuationContext.checkpoint();
        continuation.put("mode", checkpoint.mode());
        continuation.put("sourceRunId", checkpoint.sourceRunId());
        continuation.put("continuationRunId", ctx.runId);
        continuation.put("lineageId", checkpoint.lineageId());
        continuation.put("threadId", checkpoint.threadId());
        continuation.put("checkpointId", checkpoint.checkpointId());
        continuation.put("eventSequence", checkpoint.eventSequence());
        continuation.put("branchId", checkpoint.branchId());
        continuation.put("completedToolCallIds", ctx.continuationContext.completedToolCallIds());
        if (spawnJoinResume) {
            continuation.put("childResults", ctx.continuationContext.childResults().stream()
                    .map(SpawnJoinChildResult::toWire)
                    .toList());
        }
        return continuation;
    }
}
