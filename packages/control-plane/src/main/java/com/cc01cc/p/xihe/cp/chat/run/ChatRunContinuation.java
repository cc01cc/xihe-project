package com.cc01cc.p.xihe.cp.chat;

import java.util.List;

/** task-1265: continuation dispatch descriptor shared by the dispatcher and the run worker. */
record ChatRunContinuation(ChatRunReadService.ContinuationDescriptor checkpoint,
                           List<String> completedToolCallIds,
                           List<SpawnJoinChildResult> childResults) {
    ChatRunContinuation {
        completedToolCallIds = completedToolCallIds == null ? List.of() : List.copyOf(completedToolCallIds);
        childResults = childResults == null ? List.of() : List.copyOf(childResults);
    }

    /** Existing branch/continuation call sites carry no spawn-join side channel. */
    ChatRunContinuation(ChatRunReadService.ContinuationDescriptor checkpoint,
                        List<String> completedToolCallIds) {
        this(checkpoint, completedToolCallIds, List.of());
    }
}
