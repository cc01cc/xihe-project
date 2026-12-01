package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobStartService;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** The fixed start_workspace_job action; it delegates to the existing job start service. */
@Component
public class TriggerStartWorkspaceJobAction implements TriggerActionExecutor {

    private final WorkspaceJobStartService jobs;
    private final WorkspaceService workspaces;
    private final WorkspaceBackendPolicy backendPolicy;
    private final GrantAuthorizationService grants;
    private final TriggerRecipientResolver recipients;

    public TriggerStartWorkspaceJobAction(WorkspaceJobStartService jobs,
                                          WorkspaceService workspaces,
                                          WorkspaceBackendPolicy backendPolicy,
                                          GrantAuthorizationService grants,
                                          TriggerRecipientResolver recipients) {
        this.jobs = jobs;
        this.workspaces = workspaces;
        this.backendPolicy = backendPolicy;
        this.grants = grants;
        this.recipients = recipients;
    }

    @Override
    public ActionOutcome execute(
            TriggerRecords.DeliveryContext context) {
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
        String ownerId = context.subscription().ownerPrincipalId().toString();
        String workspaceId = context.event().workspaceId().toString();
        if (!recipients.ownerCanRead(context)) {
            return deadLetter("forbidden", "subscription owner can no longer read the event");
        }

        try {
            Workspace workspace = workspaces.requireAccessibleWorkspace(workspaceId, ownerId);
            if (!grants.allowsUserOnly(new PolicyRequest(
                    "trigger.start_workspace_job",
                    List.of(ToolFaceRegistry.ACTION_EXEC,
                            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                    List.of("*"), ToolShape.OPAQUE, ownerId, workspaceId,
                    textOrNull(context.event().payload(), "sessionId"), null, null))) {
                return deadLetter("forbidden",
                        "subscription owner no longer holds EXEC and USE_WORKSPACE_RUNTIME");
            }
            backendPolicy.requireOperationAllowed(workspace);

            String idempotencyKey = "automation:" + context.claim().id();
            WorkspaceJobStartService.StartOutcome outcome = jobs.startForWorkspace(
                    workspaceId, ownerId,
                    new WorkspaceJobStartService.StartRequest(
                            spec.command(), spec.args(), spec.cwd(), spec.timeoutSecs(),
                            spec.scope(), textOrNull(context.event().payload(), "sessionId"),
                            textOrNull(context.event().payload(), "runId"), "automation",
                            Map.of()),
                    idempotencyKey, workspace, TriggerRecords.Origin.fromEvent(context.event()));
            return TriggerActionExecutor.ActionOutcome.succeeded(
                    "job:" + outcome.job().get("jobId"), List.of());
        } catch (CpApiException refused) {
            int status = refused.getStatus().value();
            if (status == 409 || status == 429
                    || (status >= 500 && !"BACKEND_DISABLED".equals(refused.getCode()))) {
                return TriggerActionExecutor.ActionOutcome.retryable(
                        refused.getCode(), refused.getMessage());
            }
            return deadLetter(refused.getCode(), refused.getMessage());
        }
    }

    private static String textOrNull(com.fasterxml.jackson.databind.node.ObjectNode payload,
                                     String key) {
        String value = payload.path(key).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static TriggerActionExecutor.ActionOutcome deadLetter(String code, String detail) {
        return TriggerActionExecutor.ActionOutcome.deadLetter(code, detail);
    }
}
