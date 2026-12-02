package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.stereotype.Component;

/** The fixed start_agent_run action; admission stays in the consumer-owned port. */
@Component
public class TriggerStartAgentRunAction implements TriggerActionExecutor {

    private final TriggerAgentActionPort agentActions;
    private final TriggerRecipientResolver recipients;

    public TriggerStartAgentRunAction(TriggerAgentActionPort agentActions,
                                      TriggerRecipientResolver recipients) {
        this.agentActions = agentActions;
        this.recipients = recipients;
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        TriggerActionSpec.StartAgentRun spec;
        try {
            spec = TriggerActionSpec.startAgentRun(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return deadLetter("invalid_action_spec", invalid.getMessage());
        }

        TriggerAgentActionPort.SessionView session = agentActions.findSession(spec.sessionId())
                .orElse(null);
        if (session == null) {
            return ActionOutcome.targetGone("start_agent_run target session is gone");
        }
        if (session.workspaceId() != null
                && !session.workspaceId().equals(context.event().workspaceId().toString())) {
            return deadLetter("target_gone", "target session is outside the event workspace");
        }
        if (!recipients.ownerCanRead(context)) {
            return deadLetter("forbidden", "subscription owner can no longer read the event");
        }

        TriggerActionPortResult result = agentActions.startRun(
                new TriggerAgentActionPort.StartRunRequest(
                        context.subscription().ownerPrincipalKind(),
                        context.subscription().ownerPrincipalId(), context.event(), session,
                        spec.prompt(), "automation:" + context.claim().id()));
        return outcome(result);
    }

    private static ActionOutcome outcome(TriggerActionPortResult result) {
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
