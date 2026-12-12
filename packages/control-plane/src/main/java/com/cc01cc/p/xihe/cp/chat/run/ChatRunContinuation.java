package com.cc01cc.p.xihe.cp.chat;

import java.util.List;

record ChatRunContinuation(ChatRunReadService.ContinuationDescriptor checkpoint,
                           List<String> completedToolCallIds,
                           List<SpawnJoinChildResult> childResults) {
    ChatRunContinuation {
        completedToolCallIds = completedToolCallIds == null ? List.of() : List.copyOf(completedToolCallIds);
        childResults = childResults == null ? List.of() : List.copyOf(childResults);
    }
    ChatRunContinuation(ChatRunReadService.ContinuationDescriptor checkpoint,
                        List<String> completedToolCallIds) {
        this(checkpoint, completedToolCallIds, List.of());
    }
}
