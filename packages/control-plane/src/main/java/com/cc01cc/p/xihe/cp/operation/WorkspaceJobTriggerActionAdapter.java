package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.trigger.TriggerActionPortResult;
import com.cc01cc.p.xihe.cp.trigger.TriggerWorkspaceJobActionPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Operation-owned implementation of start_workspace_job admission and dispatch. */
@Component
public class WorkspaceJobTriggerActionAdapter implements TriggerWorkspaceJobActionPort {

    private final WorkspaceJobStartService jobs;
    private final WorkspaceService workspaces;
    private final WorkspaceBackendPolicy backendPolicy;
    private final GrantAuthorizationService grants;

    public WorkspaceJobTriggerActionAdapter(WorkspaceJobStartService jobs,
                                            WorkspaceService workspaces,
                                            WorkspaceBackendPolicy backendPolicy,
                                            GrantAuthorizationService grants) {
        this.jobs = jobs;
        this.workspaces = workspaces;
        this.backendPolicy = backendPolicy;
        this.grants = grants;
    }

    @Override
    public TriggerActionPortResult start(StartRequest request) {
        try {
            Workspace workspace = workspaces.requireAccessibleWorkspace(
                    request.workspaceId(), request.ownerPrincipalId());
            if (!grants.allowsUserOnly(new PolicyRequest(
                    "trigger.start_workspace_job",
                    List.of(ToolFaceRegistry.ACTION_EXEC,
                            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                    List.of("*"), ToolShape.OPAQUE, request.ownerPrincipalId(),
                    request.workspaceId(), textOrNull(request, "sessionId"), null, null))) {
                return TriggerActionPortResult.deadLetter("forbidden",
                        "subscription owner no longer holds EXEC and USE_WORKSPACE_RUNTIME");
            }
            backendPolicy.requireOperationAllowed(workspace);
            WorkspaceJobStartService.StartOutcome outcome = jobs.startForWorkspace(
                    request.workspaceId(), request.ownerPrincipalId(),
                    new WorkspaceJobStartService.StartRequest(
                            request.command(), request.args(), request.cwd(),
                            request.timeoutSecs(), request.scope(),
                            textOrNull(request, "sessionId"), textOrNull(request, "runId"),
                            "automation", Map.of()),
                    request.idempotencyKey(), workspace,
                    com.cc01cc.p.xihe.cp.event.TriggerRecords.Origin.fromEvent(request.event()));
            return TriggerActionPortResult.succeeded("job:" + outcome.job().get("jobId"));
        } catch (CpApiException refused) {
            int status = refused.getStatus().value();
            if (status == 409 || status == 429
                    || (status >= 500 && !"BACKEND_DISABLED".equals(refused.getCode()))) {
                return TriggerActionPortResult.retryable(
                        refused.getCode(), refused.getMessage());
            }
            return TriggerActionPortResult.deadLetter(
                    refused.getCode(), refused.getMessage());
        }
    }

    private static String textOrNull(StartRequest request, String key) {
        String value = request.event().payload().path(key).asText(null);
        return value == null || value.isBlank() ? null : value;
    }
}
