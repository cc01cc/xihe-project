package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;

/** Fixed action dispatch. There is no class-name, script or plugin lookup in this switch. */
@Primary
@Component
public class TriggerActionRegistry implements TriggerActionExecutor {

    private final TriggerNotifyHumanAction notifyHuman;
    private final TriggerWakeAgentAction wakeAgent;
    private final TriggerStartAgentRunAction startAgentRun;
    private final TriggerStartWorkspaceJobAction startWorkspaceJob;
    private final TriggerDecisionExecutor decision;

    @Autowired
    public TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman,
                                 TriggerWakeAgentAction wakeAgent,
                                 TriggerStartAgentRunAction startAgentRun,
                                 TriggerStartWorkspaceJobAction startWorkspaceJob,
                                 List<TriggerDecisionExecutor> decisions) {
        this.notifyHuman = notifyHuman;
        this.wakeAgent = wakeAgent;
        this.startAgentRun = startAgentRun;
        this.startWorkspaceJob = startWorkspaceJob;
        this.decision = decisions == null || decisions.isEmpty() ? null : decisions.getFirst();
    }

    TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman,
                          TriggerWakeAgentAction wakeAgent,
                          TriggerStartAgentRunAction startAgentRun,
                          TriggerStartWorkspaceJobAction startWorkspaceJob) {
        this(notifyHuman, wakeAgent, startAgentRun, startWorkspaceJob, List.of());
    }

    /** Keeps the P0 notification-only test fixture constructible without a Spring context. */
    TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman) {
        this(notifyHuman, null, null, null, List.of());
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        // D-1980: only actions that create a new run/job consume depth. Refuse
        // the fifth hop before any domain command is issued; advice/decision/notify stay
        // lightweight and do not extend the chain.
        boolean createsAutomation = switch (context.subscription().actionKind()) {
            case NOTIFY_HUMAN, ADVISE, DECIDE_ON_BEHALF -> false;
            case WAKE_AGENT, START_AGENT_RUN, START_WORKSPACE_JOB -> true;
        };
        if (createsAutomation && context.event().automationDepth() >= 4) {
            return deadLetter("automation_depth_exceeded",
                    "an automation action at depth 4 must not create a fifth level");
        }
        return switch (context.subscription().actionKind()) {
            case NOTIFY_HUMAN -> notifyHuman.execute(context);
            case ADVISE -> deadLetter("advice_channel_not_in_processor",
                    "advice is evaluated in the approval path, not automation worker");
            case DECIDE_ON_BEHALF -> decision == null
                    ? decisionAsk()
                    : decision.execute(context);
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

    private static ActionOutcome decisionAsk() {
        return ActionOutcome.succeeded("decision:ask", List.of());
    }
}
