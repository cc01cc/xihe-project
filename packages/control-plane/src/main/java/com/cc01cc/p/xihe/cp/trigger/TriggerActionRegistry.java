package com.cc01cc.p.xihe.cp.trigger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** Fixed action dispatch. There is no class-name, script or plugin lookup in this switch. */
@Primary
@Component
public class TriggerActionRegistry implements TriggerActionExecutor {

    private final TriggerNotifyHumanAction notifyHuman;
    private final TriggerWakeAgentAction wakeAgent;
    private final TriggerStartAgentRunAction startAgentRun;
    private final TriggerStartWorkspaceJobAction startWorkspaceJob;

    @Autowired
    public TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman,
                                 TriggerWakeAgentAction wakeAgent,
                                 TriggerStartAgentRunAction startAgentRun,
                                 TriggerStartWorkspaceJobAction startWorkspaceJob) {
        this.notifyHuman = notifyHuman;
        this.wakeAgent = wakeAgent;
        this.startAgentRun = startAgentRun;
        this.startWorkspaceJob = startWorkspaceJob;
    }

    /** Keeps the P0 notification-only test fixture constructible without a Spring context. */
    TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman) {
        this(notifyHuman, null, null, null);
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        return switch (context.subscription().actionKind()) {
            case NOTIFY_HUMAN -> notifyHuman.execute(context);
            case ADVISE -> deadLetter("advice_channel_not_in_processor",
                    "advice is evaluated in the approval path, not automation worker");
            case WAKE_AGENT -> required(wakeAgent).execute(context);
            case START_AGENT_RUN -> required(startAgentRun).execute(context);
            case START_WORKSPACE_JOB -> required(startWorkspaceJob).execute(context);
        };
    }

    private static TriggerActionExecutor required(TriggerActionExecutor action) {
        if (action == null) {
            return context -> deadLetter("action_not_wired",
                    context.subscription().actionKind().wireName()
                            + " is not wired into this registry");
        }
        return action;
    }

    private static ActionOutcome deadLetter(String code, String detail) {
        return ActionOutcome.deadLetter(code, detail);
    }
}
