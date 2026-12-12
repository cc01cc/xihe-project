package com.cc01cc.p.xihe.cp.chat;

record FollowUpQueueWakeupEvent(String sessionId, int retryAttempt) {
    FollowUpQueueWakeupEvent(String sessionId) {
        this(sessionId, 0);
    }
}
