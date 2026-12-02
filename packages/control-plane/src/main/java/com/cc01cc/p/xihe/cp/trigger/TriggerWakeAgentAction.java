package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.stereotype.Component;

/** The fixed wake_agent action; participant admission stays in the consumer-owned port. */
@Component
public class TriggerWakeAgentAction implements TriggerActionExecutor {

    private final TriggerAgentActionPort agentActions;
    private final TriggerRecipientResolver recipients;

    public TriggerWakeAgentAction(TriggerAgentActionPort agentActions,
                                  TriggerRecipientResolver recipients) {
        this.agentActions = agentActions;
        this.recipients = recipients;
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        TriggerActionSpec.WakeAgent spec;
        try {
            spec = TriggerActionSpec.wakeAgent(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return deadLetter("invalid_action_spec", invalid.getMessage());
        }
        if (!recipients.ownerCanRead(context)) {
            return deadLetter("forbidden", "subscription owner can no longer read the event");
        }
        TriggerActionPortResult result = agentActions.wake(
                new TriggerAgentActionPort.WakeRequest(
                        context.subscription().ownerPrincipalKind(),
                        context.subscription().ownerPrincipalId(), context.event(),
                        spec.participantId(), "automation:" + context.claim().id()));
        return switch (result.status()) {
            case SUCCEEDED -> ActionOutcome.succeeded(result.resultRef(), java.util.List.of());
            case TARGET_GONE -> ActionOutcome.targetGone(result.detail());
            case RETRYABLE -> ActionOutcome.retryable(result.code(), result.detail());
            case DEAD_LETTER -> deadLetter(result.code(), result.detail());
        };
    }

    private static ActionOutcome deadLetter(String code, String detail) {
        return ActionOutcome.deadLetter(code, detail);
    }
}
