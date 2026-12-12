package com.cc01cc.p.xihe.cp.mcp.proxy;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.JobTimeoutConfig;
import com.cc01cc.p.xihe.cp.chat.ToolRefusalCodes;
import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.ForwardWait;
import java.util.Optional;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RebuildOutcome;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.SystemToolSurface;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.CP_MCP_SERVER_ID;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SPAWN_AGENT_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.ACQUIRE_CREDENTIAL_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SKILL_READ_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.CP_OWNED_TEAM_TASK_TOOLS;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import java.util.List;
import java.util.Map;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpBudgetChargeService;
import com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.mcp.RequestRewriter;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
public class McpProxyInvoke {
    private static final Logger logger = LoggerFactory.getLogger(McpProxyInvoke.class);
    private final McpToolTimeoutService toolTimeoutService;
    final RequestRewriter rewriter;
    final PolicyEngine policy;
    final AuditLogger audit;
    private final ApprovalService approvalService;
    final ObjectMapper objectMapper;
    private final SseEmitterManager sse;
    final ToolTimeoutPolicy toolTimeoutPolicy;
    final AgentSpawnExecutionService agentSpawnExecutionService;
    private final com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService;
    final McpInvocationService mcpInvocationService;
    final LineageInvocationService lineageInvocationService;
    final McpBudgetChargeService budgetChargeService;
    final McpProxySupport support;
    final McpProxyAuth auth;
    McpProxyTransport transport;
    McpProxyAttempt attempt;
    McpProxyCatalog catalog;
    McpProxyDispatch dispatch;
    McpProxyApproval approval;
    private final McpProxyController host;
    private final McpProxyDispatchOwned owned;
    private McpProxyResponderResolver responderResolver;
    private CredentialTokenSubstitutionService credentialTokenSubstitution;
    public McpProxyInvoke(
            McpToolTimeoutService toolTimeoutService,
            RequestRewriter rewriter,
            PolicyEngine policy,
            AuditLogger audit,
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            SseEmitterManager sse,
            ToolTimeoutPolicy toolTimeoutPolicy,
            AgentSpawnExecutionService agentSpawnExecutionService,
            com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService,
            McpInvocationService mcpInvocationService,
            LineageInvocationService lineageInvocationService, McpBudgetChargeService budgetChargeService,
            McpProxySupport support,
            McpProxyAuth auth,
            McpProxyController host) {
        this.toolTimeoutService = toolTimeoutService;
        this.rewriter = rewriter;
        this.policy = policy;
        this.audit = audit;
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
        this.sse = sse;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
        this.agentSpawnExecutionService = agentSpawnExecutionService;
        this.delegationBudgetService = delegationBudgetService;
        this.mcpInvocationService = mcpInvocationService;
        this.lineageInvocationService = lineageInvocationService;
        this.budgetChargeService = budgetChargeService;
        this.owned = new McpProxyDispatchOwned(this);
        this.support = support;
        this.auth = auth;
        this.host = host;
    }
    public void wireResponder(com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService runStatusRead) {
        this.responderResolver = new McpProxyResponderResolver(runStatusRead);
    }
    public void wire(McpProxyTransport transport) {
        this.transport = transport;
    }
    public void wire(McpProxyAttempt attempt) {
        this.attempt = attempt;
    }
    public void wire(McpProxyCatalog catalog) {
        this.catalog = catalog;
    }
    public void wire(McpProxyDispatch dispatch) {
        this.dispatch = dispatch;
    }
    public void wire(McpProxyApproval approval) {
        this.approval = approval;
    }
    public void wireCredentialTokenSubstitution(CredentialTokenSubstitutionService service) {
        this.credentialTokenSubstitution = service;
    }
    public ResponseEntity<String> handleToolsCall(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        Route route = routeToolCall(wsId, body, headers, sessionId, access);
        if (route.error() != null) {
            return route.error();
        }
        try {
            return applyPolicy(wsId, route.toolName(), route.serverId(), body, headers, sessionId, access);
        } catch (CpApiException e) {
            audit.record(sessionId, route.toolName(), "tool_error", e.getCode());
            return dispatch.cpToolErrorResponse(body, e.getCode());
        }
    }
    private Route routeToolCall(String wsId, String body, HttpHeaders headers, String sessionId,
            AccessContext access) {
        String toolName = auth.extractToolName(body);
        String earlyServerId = null;
        if (toolName == null) {
            return new Route(toolName, earlyServerId, support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Tool name is required"));
        }
        if (access == null) {
            audit.record(sessionId, toolName, "caller_context_rejected", "missing authenticated caller");
            return new Route(toolName, earlyServerId, support.problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Tool execution is not permitted"));
        }
        if (!access.internalService()) {
            if (!McpProxyController.userWorkspaceFileTools().contains(toolName) || McpProxyApproval.hasAgentExecutionContext(headers)) {
                audit.record(sessionId, toolName, "caller_tool_denied", "user caller is outside workspace UI tool path");
                return new Route(toolName, earlyServerId, support.problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Tool execution is not permitted"));
            }
        } else if (access.applicationSessionId() == null || access.applicationSessionId().isBlank()) {
            audit.record(sessionId, toolName, "agent_session_required", "Agent tools/call requires an application Session");
            return new Route(toolName, earlyServerId, support.problem(HttpStatus.BAD_REQUEST,
                    "MCP_BUDGET_SESSION_PATH_REQUIRED", "MCP call needs X-Session-Id for budget attribution."));
        }
        Map<String, String> mapping = toolTimeoutService.mappingFor(wsId);
        String serverId = mapping.get(toolName);
        SystemToolSurface refreshed = null;
        if (serverId == null) {
            refreshed = catalog.populateSystemTools(wsId, headers, access);
            mapping = toolTimeoutService.mappingFor(wsId);
            serverId = mapping.get(toolName);
        }
        if (isCpOwnedTool(toolName)) {
            if (!access.internalService()) {
                return new Route(toolName, earlyServerId, support.problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "This MCP tool is available only to Agent services"));
            }
            serverId = CP_MCP_SERVER_ID;
        }
        if (serverId == null) {
            if (refreshed != null && refreshed.failure() != null) {
                DependencyFailure failure = refreshed.failure();
                audit.record(sessionId, toolName, "dependency_unavailable",
                        failure.dependency() + ":" + failure.reason());
                return new Route(toolName, serverId, support.dependencyProblem(failure));
            }
            logger.info("[LIFECYCLE] service=cp event=tool_map_miss wsId={} tool={}", wsId, toolName);
            RebuildOutcome rebuild = catalog.rebuildMappingOnMiss(wsId, toolName, headers, sessionId, access);
            serverId = rebuild.serverId();
            if (serverId == null && rebuild.failure() != null) {
                DependencyFailure failure = rebuild.failure();
                audit.record(sessionId, toolName, "dependency_unavailable",
                        failure.dependency() + ":" + failure.reason());
                return new Route(toolName, serverId, support.dependencyProblem(failure));
            }
            if (serverId == null) {
                audit.record(sessionId, toolName, "unknown_tool",
                        "after_refresh: tool absent from the rebuilt stdio/remote mapping ("
                                + "rebuilt=" + rebuild.rebuilt() + ")");
                return new Route(toolName, earlyServerId, support.problem(HttpStatus.BAD_REQUEST, "UNKNOWN_TOOL",
                        "Requested tool is not available in this workspace"));
            }
        }
        String gateToolCallId = support.canonicalToolCallIdFromHeader(headers);
        if (access.internalService() && gateToolCallId != null) {
            mcpInvocationService.openAgentInvocation(
                    headers.getFirst("X-Chat-Run-Id"),
                    gateToolCallId,
                    toolName,
                    headers.getFirst("X-Request-Id"),
                    support.toolArgumentsPreview(body, objectMapper));
        }
        if (access.internalService() && !policy.hasCurrentAgentToolCall(
                access.userId(), wsId, access.applicationSessionId(),
                headers.getFirst("X-Chat-Run-Id"),
                support.canonicalToolCallId(headers, body), toolName)) {
            audit.record(sessionId, toolName, "agent_tool_call_context_rejected",
                    "durable Session/Run/Invocation/ToolCall mismatch");
            return new Route(toolName, serverId, dispatch.cpToolErrorResponse(body, ToolRefusalCodes.TOOL_CONTEXT_MISMATCH));
        }
        return new Route(toolName, serverId, null);
    }
    private ResponseEntity<String> applyPolicy(
            String wsId, String toolName, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        com.cc01cc.p.xihe.cp.mcp.ToolCallGate.Decision gate =
                dispatch.preDispatchGate(wsId, body, toolName, serverId, headers, sessionId,
                        access.userId());
        if (gate.refused()) {
            return dispatch.cpToolErrorResponse(body, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        final String gatedBody = gate.body();
        String policyToolName = McpProxyToolNames.backendName(
                catalog.findStdioServer(wsId, serverId).orElse(null), toolName);
        String runId = headers.getFirst("X-Chat-Run-Id");
        String responderPrincipalId = access.internalService()
                ? responderResolver.resolve(runId).orElse(null) : null;
        if (access.internalService() && (responderPrincipalId == null || responderPrincipalId.isBlank())) {
            audit.record(sessionId, toolName, "authorization_grant_denied", "run_responder_unresolved");
            return dispatch.cpToolErrorResponse(gatedBody, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        ChatSubmissionService.SpawnInvocation spawnInvocation;
        try {
            spawnInvocation = owned.prepareSpawn(wsId, gatedBody, toolName, serverId, headers, sessionId, access);
        } catch (CpApiException e) {
            return dispatch.cpToolErrorResponse(gatedBody, e.getCode());
        }
        String rewritten = rewriter.rewrite(policyToolName, gatedBody, sessionId);
        PolicyContext policyContext = policy.loadContext(access.userId(), wsId, sessionId);
        boolean userPrincipalOnly = !access.internalService();
        List<String> gatewayResources = catalog.mcpGatewayResources(wsId, serverId);
        if (gatewayResources == null) {
            audit.record(sessionId, toolName, "mcp_resource_unresolved",
                    "catalog server id cannot be canonicalized");
            return dispatch.cpToolErrorResponse(gatedBody, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        boolean grantAllowed = policy.allowsByGrant(policyContext, policyToolName, rewritten, sessionId,
                access.userId(), wsId, userPrincipalOnly, gatewayResources, List.of(),
                runId, responderPrincipalId, null);
        if (!grantAllowed) {
            sendToolNotice(sessionId, EventKeys.TOOL_EXEC_DENIED, toolName, "authorization grant denied");
            audit.record(sessionId, toolName, "authorization_grant_denied", "no matching grant or workspace membership");
            return dispatch.cpToolErrorResponse(gatedBody, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        PolicyVerdict verdict = policy.evaluateVerdict(policyContext, policyToolName, rewritten, sessionId, null,
                access.userId(), wsId, gatewayResources, runId, responderPrincipalId, null);
        audit.record(sessionId, toolName, "request", rewritten);
        if (verdict.effect() == PolicyEffect.DENY) {
            sendToolNotice(sessionId, EventKeys.TOOL_EXEC_DENIED, toolName, verdict.reason());
            audit.record(sessionId, toolName, "deny", verdict.reason());
            return dispatch.cpToolErrorResponse(gatedBody, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        owned.requireTargetConsentBeforeApproval(spawnInvocation);
        boolean reusedSessionGrant = false;
        String deferredApprovalGrantId = null;
        if (verdict.effect() == PolicyEffect.ASK) {
            String grantId = headers.getFirst("X-Xihe-Approval-Request-Id");
            if (grantId != null && McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                    && McpProxyConstants.SPAWN_AGENT_TOOL.equals(toolName)) {
                deferredApprovalGrantId = grantId;
            } else if (grantId != null && approvalService.consumeApprovedGrant(
                    grantId, access.userId(), wsId, sessionId, toolName, gatedBody)) {
                // 授权已在 consume 内消费，本分支无额外动作。
            } else if (approvalService.tryReuseSessionGrant(sessionId, wsId, toolName, gatedBody)) {
                reusedSessionGrant = true;
            } else if (McpProxyApproval.isUserDirectMutation(headers, access) && McpProxyApproval.isWorkspaceUserMutationTool(toolName)) {
                audit.record(sessionId, toolName, "user_direct_allow", "no agent grant required");
            } else {
                if (McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                        && McpProxyConstants.SPAWN_AGENT_TOOL.equals(toolName)) {
                    try {
                        delegationBudgetService.precheckBeforeApproval(
                                spawnInvocation.parentSessionId(), spawnInvocation.parentRunId(),
                                spawnInvocation.toolCallId());
                    } catch (com.cc01cc.p.xihe.cp.chat.DelegationRefusedException refused) {
                        audit.recordDurableChange(access.userId(), wsId, "agent_spawn_refused",
                                "chat_session", sessionId, refused.auditDetail());
                        audit.record(sessionId, toolName, "tool_error", refused.getCode());
                        return dispatch.cpToolErrorResponse(gatedBody, refused.getCode());
                    }
                }
                sendToolNotice(sessionId, EventKeys.TOOL_EXEC_APPROVAL_REQUIRED, toolName,
                        verdict.reason());
                audit.record(sessionId, toolName, "approval_required", verdict.reason());
                return approval.approvalRequired(wsId, sessionId, toolName, gatedBody, headers, access);
            }
        }
        ToolFaceRegistry.Face face = policy.faceOf(policyContext, policyToolName);
        String policySummary = SafePolicySummary.buildSnapshot(
                verdict, face, policyContext,
                reusedSessionGrant ? Boolean.TRUE : null).orElse(null);
        LineageInvocationService.Reservation lineageReservation = owned.reserveLineage(
                wsId, gatedBody, headers, sessionId, access, toolName, face);
        final String approvalGrantId = deferredApprovalGrantId;
        boolean workspaceBudget = !access.internalService() && access.applicationSessionId() == null
                && McpProxyController.userWorkspaceFileTools().contains(toolName);
        return budgetChargeService.run(attempt.budgetOperationItemId(gatedBody, headers), wsId, serverId,
                workspaceBudget ? null : attempt.leafSession(sessionId, access),
                workspaceBudget ? null : headers.getFirst("X-Chat-Run-Id"),
                access.userId(), gatedBody, workspaceBudget, access.applicationSessionId() != null, () -> {
                    McpProxyCredentialBridge.DispatchPayload payload =
                            McpProxyCredentialBridge.prepare(
                                    credentialTokenSubstitution, rewriter, support, toolName,
                                    policyToolName, serverId, gatedBody, rewritten, headers,
                                    sessionId, access, runId, responderPrincipalId);
                    ResponseEntity<String> cpOwned = owned.dispatchCpOwned(payload.body(), headers, sessionId,
                            access, wsId, toolName, serverId, policySummary, lineageReservation,
                            spawnInvocation, approvalGrantId);
                    return cpOwned != null ? cpOwned
                            : applyForward(wsId, toolName, serverId, payload.body(), headers, sessionId,
                                    access, payload.rewritten(), policySummary, lineageReservation);
                });
    }
    private ResponseEntity<String> applyForward(String wsId, String toolName, String serverId,
            String body, HttpHeaders headers, String sessionId, AccessContext access,
            String rewritten, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        String perCallRaw = headers.getFirst("X-Xihe-Tool-Timeout-Per-Call");
        Long perCallSeconds = null;
        if (perCallRaw != null && !perCallRaw.isBlank()) {
            perCallSeconds = toolTimeoutPolicy.parsePerCall(perCallRaw);
            if (perCallSeconds == null) {
                return support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "per-call timeout must be a positive integer <= "
                                + ToolTimeoutPolicy.MAX_BUDGET_SECONDS);
            }
        }
        Integer configSeconds = toolTimeoutService.resolveConfigTimeoutSeconds(wsId, serverId, access.userId());
        ToolTimeoutPolicy.ToolWaits waits = toolTimeoutPolicy.resolve(
                perCallSeconds == null ? null : perCallSeconds.intValue(), configSeconds);
        HttpHeaders mutable = host.stripOutboundPolicyHeaders(headers);
        mutable.remove("X-Xihe-Tool-Timeout-Per-Call");
        mutable.set("X-Xihe-Tool-Timeout-S", String.valueOf(waits.runtimeSeconds()));
        mutable.set("X-Xihe-Tool-Timeout-Origin", waits.origin());
        McpProxyProtocol.applyWebFetchTargetPolicy(mutable, toolName, host.webFetchAllowedHosts());
        Long outputLimit = support.resolveConfigOutputLimit(wsId, access.userId());
        if (outputLimit != null) {
            mutable.set("X-Xihe-Tool-Output-Limit", String.valueOf(outputLimit));
        }
        headers = mutable;
        ForwardWait forwardWait = host.forwardWaitFor(waits, perCallSeconds);
        forwardWait = forwardWait.withIdentity(
                toolName, support.canonicalToolCallId(headers, body), headers.getFirst("X-Chat-Run-Id"));
        logger.info(
                "[LIFECYCLE] service=cp event=tool_timeout_budget tool={} toolCallId={} runId={}"
                        + " budget={}s valueOrigin={} cpWait={}s cpWaitSource={} cpOverriddenValue={} agentWait={}s outputLimit={} sessionId={}",
                toolName, support.idOrDash(forwardWait.toolCallId()), support.idOrDash(forwardWait.runId()),
                waits.runtimeSeconds(), waits.origin(), forwardWait.seconds(), forwardWait.source(),
                forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                waits.agentSeconds(),
                outputLimit == null ? "-" : outputLimit, sessionId);
        if (McpProxyConstants.JOB_TIMEOUT_TOOL.equals(toolName)) {
            JobTimeoutConfig jobTimeout = support.resolveJobTimeoutConfig(wsId, access.userId());
            Long jobParam = support.extractJobTimeoutParam(body);
            long jobEffective = support.computeJobTimeoutValue(
                    jobParam, jobTimeout.defaultSecs(), jobTimeout.maxSecs());
            logger.info(
                    "[LIFECYCLE] service=cp event=job_timeout_clamp tool={} toolCallId={} runId={}"
                            + " param={} value={} valueOrigin={} max={} maxOrigin={} sessionId={}",
                    toolName, support.idOrDash(support.canonicalToolCallId(headers, body)),
                    support.idOrDash(headers.getFirst("X-Chat-Run-Id")),
                    jobParam == null ? "absent" : jobParam, jobEffective, jobTimeout.defaultOrigin(),
                    jobTimeout.maxSecs(), jobTimeout.maxOrigin(), sessionId);
            body = support.writeJobTimeoutArgument(body, jobEffective);
            rewritten = support.writeJobTimeoutArgument(rewritten, jobEffective);
        }
        if ("__system__".equals(serverId)) {
            return transport.forwardToRuntime(wsId, null, body, headers, sessionId, access,
                    forwardWait, policySummary, lineageReservation);
        }
        Optional<McpProxyCatalogService.RemoteServerView> remote = catalog.remoteServer(wsId, serverId);
        if (remote.isPresent()) {
            return transport.forwardRemoteToRuntime(
                    wsId, remote.get(), rewritten, headers, sessionId, access,
                    forwardWait, policySummary, lineageReservation);
        }
        body = rewritten;
        return transport.forwardToRuntime(wsId, serverId, body, headers, sessionId, access,
                forwardWait, policySummary, lineageReservation);
    }
    private record Route(String toolName, String serverId, ResponseEntity<String> error) {
    }
    private static boolean isCpOwnedTool(String toolName) {
        return SPAWN_AGENT_TOOL.equals(toolName)
                || ACQUIRE_CREDENTIAL_TOOL.equals(toolName)
                || SKILL_READ_TOOL.equals(toolName)
                || CP_OWNED_TEAM_TASK_TOOLS.contains(toolName);
    }
    private void sendToolNotice(String sessionId, EventKeys.EventKey key, String toolName,
            String reason) {
        sse.send(sessionId, key.key(), Map.of("tool", toolName, "reason", reason));
    }
}
