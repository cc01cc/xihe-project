package com.cc01cc.p.xihe.cp.chat;

import java.util.List;

/** task-1265: continuation dispatch descriptor shared by the dispatcher and the run worker. */
record ChatRunContinuation(ChatRunReadService.ContinuationDescriptor checkpoint,
                           List<String> completedToolCallIds) {
    ChatRunContinuation {
        completedToolCallIds = completedToolCallIds == null ? List.of() : List.copyOf(completedToolCallIds);
    }
}
