package com.cc01cc.p.xihe.cp.chat;

import java.util.List;

public record FollowUpQueueSnapshot(
        String sessionId,
        String queueState,
        long outstandingCount,
        int capacityLimit,
        String pauseReason,
        List<FollowUpItemView> items) {
}
