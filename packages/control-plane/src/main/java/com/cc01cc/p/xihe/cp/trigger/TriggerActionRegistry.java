package com.cc01cc.p.xihe.cp.trigger;

import org.springframework.stereotype.Component;

/** Fixed action dispatch. There is no class-name, script or plugin lookup in this switch. */
@Component
public class TriggerActionRegistry implements TriggerActionExecutor {

    private final TriggerNotifyHumanAction notifyHuman;

    public TriggerActionRegistry(TriggerNotifyHumanAction notifyHuman) {
        this.notifyHuman = notifyHuman;
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        return switch (context.subscription().actionKind()) {
            case NOTIFY_HUMAN -> notifyHuman.execute(context);
            case ADVISE -> deadLetter("advice_channel_not_in_processor",
                    "advice is evaluated in the approval path, not automation worker");
            case WAKE_AGENT, START_AGENT_RUN, START_WORKSPACE_JOB -> deadLetter(
                    "action_not_implemented",
                    context.subscription().actionKind().wireName()
                            + " is not executable by the P0 foundation");
        };
    }

    private static ActionOutcome deadLetter(String code, String detail) {
        return ActionOutcome.deadLetter(code, detail);
    }
}
