package com.cc01cc.p.xihe.cp.context;

import java.util.Set;

public final class EventTypeTaxonomy {
    private static final Set<String> SESSION_GLOBAL = Set.of(
            "session.created",
            "context.source_changed",
            "context.env_updated",
            "epoch.started",
            "epoch.replaced",
            "session.forked",
            "wake_dispatch");
    private static final Set<String> RUN_SCOPED = Set.of(
            "prompt.admitted",
            "llm.token",
            "assistant.responded",
            "tool.called",
            "tool.result",
            "context.prune",
            "compaction.applied",
            "context.compaction_ineffective",
            "context.compaction_circuit",
            "context.overflow_retry",
            "llm.usage",
            "runtime.state_cleared");
    private static final Set<String> BRANCH_TARGETED = Set.of(
            "compaction.manual_applied");
    private static final String TASKPLAN_PREFIX = "taskplan.";
    private static final String QUESTION_PREFIX = "question.";
    private EventTypeTaxonomy() {
    }
    public static boolean isSessionGlobal(String eventType) {
        return eventType != null && SESSION_GLOBAL.contains(eventType);
    }
    public static boolean isRunScoped(String eventType) {
        if (eventType == null) {
            return false;
        }
        return RUN_SCOPED.contains(eventType)
                || eventType.startsWith(TASKPLAN_PREFIX)
                || eventType.startsWith(QUESTION_PREFIX);
    }
    public static boolean isBranchTargeted(String eventType) {
        return eventType != null && BRANCH_TARGETED.contains(eventType);
    }
    public static boolean isRegistered(String eventType) {
        return isSessionGlobal(eventType) || isRunScoped(eventType)
                || isBranchTargeted(eventType);
    }
}
