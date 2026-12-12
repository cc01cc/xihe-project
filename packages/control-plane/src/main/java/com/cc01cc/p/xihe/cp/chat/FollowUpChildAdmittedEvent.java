package com.cc01cc.p.xihe.cp.chat;

import java.util.UUID;
import java.util.Map;

record FollowUpChildAdmittedEvent(String sessionId, UUID queueItemId, String childRunId,
                                  Map<String, Integer> toolTimeouts) {
    FollowUpChildAdmittedEvent {
        toolTimeouts = toolTimeouts == null ? Map.of() : Map.copyOf(toolTimeouts);
    }
}
