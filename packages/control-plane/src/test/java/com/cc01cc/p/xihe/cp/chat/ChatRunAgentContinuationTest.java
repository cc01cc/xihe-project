package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-2279: the spawn-join side channel must survive the continuation envelope. */
class ChatRunAgentContinuationTest {

    @Test
    void childResultsAreAttachedToResumePendingAndKeepTheOriginalRunIdentity() {
        String parentRun = "11111111-1111-1111-1111-111111111111";
        SpawnJoinChildResult child = new SpawnJoinChildResult(
                "22222222-2222-2222-2222-222222222222",
                "33333333-3333-3333-3333-333333333333",
                "44444444-4444-4444-4444-444444444444",
                "succeeded", "child summary", null, false);
        ChatRunReadService.ContinuationDescriptor checkpoint =
                new ChatRunReadService.ContinuationDescriptor(
                        ChatRunContinuationRequest.RESUME_PENDING, parentRun,
                        "55555555-5555-5555-5555-555555555555",
                        "66666666-6666-6666-6666-666666666666",
                        "checkpoint-1", 0L, "77777777-7777-7777-7777-777777777777");
        ChatRunContinuation continuation = new ChatRunContinuation(
                checkpoint, List.of(), List.of(child));
        ChatRunExecContext ctx = new ChatRunExecContext(
                "88888888-8888-8888-8888-888888888888", "", "provider", "model",
                "workspace", Map.of(), List.of(), "user-1", "ws-1", parentRun, parentRun,
                null, null, continuation);

        Map<String, Object> envelope = ChatRunAgentContinuation.build(ctx);

        assertEquals(ChatRunContinuationRequest.RESUME_PENDING, envelope.get("mode"));
        assertEquals(parentRun, envelope.get("sourceRunId"));
        assertEquals(parentRun, envelope.get("continuationRunId"));
        assertEquals("checkpoint-1", envelope.get("checkpointId"));
        assertEquals(List.of(child.toWire()), envelope.get("childResults"));
        assertTrue(envelope.get("completedToolCallIds") instanceof List<?>);
    }
}
