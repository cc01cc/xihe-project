package com.cc01cc.p.xihe.cp.chat;

/** Synchronous in-process handoff for a committed scheduled wakeup Run. */
record ScheduledRunDispatchRequestedEvent(String sessionId, String runId) {
}
