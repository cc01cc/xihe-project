package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.stereotype.Component;

/** The fixed start_workspace_job action; admission stays in the operation-owned port. */
@Component
public class TriggerStartWorkspaceJobAction implements TriggerActionExecutor {

    private final TriggerWorkspaceJobActionPort jobs;
    private final TriggerRecipientResolver recipients;

    public TriggerStartWorkspaceJobAction(TriggerWorkspaceJobActionPort jobs,
                                          TriggerRecipientResolver recipients) {
        this.jobs = jobs;
        this.recipients = recipients;
    }

    @Override
    public ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        TriggerActionSpec.StartWorkspaceJob spec;
        try {
            spec = TriggerActionSpec.startWorkspaceJob(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return deadLetter("invalid_action_spec", invalid.getMessage());
        }
        if (!"user".equals(context.subscription().ownerPrincipalKind())) {
            return deadLetter("unsupported_owner_kind",
                    "start_workspace_job requires a human-owned subscription");
        }
        if (!recipients.ownerCanRead(context)) {
            return deadLetter("forbidden", "subscription owner can no longer read the event");
        }
        TriggerActionPortResult result = jobs.start(
                new TriggerWorkspaceJobActionPort.StartRequest(
                        context.subscription().ownerPrincipalId().toString(),
                        context.event().workspaceId().toString(), context.event(),
                        spec.command(), spec.args(), spec.cwd(), spec.timeoutSecs(),
                        spec.scope(), "automation:" + context.claim().id()));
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
