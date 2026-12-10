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
/** task-1264：invoke 段 —— tools/call 的准入、路由与派发编排。 */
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
    /** task-1737: optional segment wired by the Spring controller after construction. */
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
    /** task-1264：tools/call 前置 —— 取工具名、身份校验、映射解析与 CP-owned 改名。 */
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
            // PLAN-0557/BL-109: remember why the refresh failed. A dependency outage must
            // never be reported as an unknown tool.
            refreshed = catalog.populateSystemTools(wsId, headers, access);
            mapping = toolTimeoutService.mappingFor(wsId);
            serverId = mapping.get(toolName);
        }

        // PLAN-0628 M2b / task-188 MVP5: every CP-owned tool is Agent-surface only, and the route
        // and its handler stay one edit on purpose (a routable tool without a handler reports
        // "broken tool", which is worse than a tool nobody can call).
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
            // PLAN-0583 T1.2（决策 #2）：stdio/remote 名字只由合并例程写入，populateSystemTools
            // 只恢复 __system__/CP-owned。仍未命中 ⇒ 该 ws 的映射已被 TTL 清空或从未填充 →
            // 按 ws 单飞重建**一次**（每世代一次）。触发条件是「未命中」而非「已过期」：
            // tools/call 到达时过期标志已被 Run 派发的 refreshCacheIfNeeded 消费（见 m0-recon §T0.2）。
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
        // PLAN-0463 T1.2/T1.3 (gate order): the agent-source invocation must exist
        // BEFORE grant context validation, so the new ChatRun+invocation verdict
        // never depends on an operation/item row. Creation is idempotent on
        // (runId, toolCallId); the SSE relay may win the same key earlier.
        // Without a caller-supplied tool-call key there is nothing stable to key
        // on (a body-derived id would not match the relay's derivation), so the
        // invocation is skipped and validation keeps the legacy path.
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
            // Pre-dispatch refusal → tool-result envelope, same rule as the authorization/policy
            // gates below. Deliberately its own code: a context mismatch is not a permission problem
            // (retrying with the same run/tool-call ids cannot succeed — the context must be fixed),
            // so the caller must not be told to go ask for a grant.
            return new Route(toolName, serverId, dispatch.cpToolErrorResponse(body, ToolRefusalCodes.TOOL_CONTEXT_MISMATCH));
        }
        return new Route(toolName, serverId, null);
    }
    /** task-1264：tools/call 策略段 —— 调用上下文、授权/策略、审批、lineage 预留与派发编排。 */
    private ResponseEntity<String> applyPolicy(
            String wsId, String toolName, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        // task-2207: descriptor enabled / Session grant / effective defaults are one pre-dispatch
        // decision. A refused call answers with the coded tool-result envelope the model knows.
        com.cc01cc.p.xihe.cp.mcp.ToolCallGate.Decision gate =
                dispatch.preDispatchGate(wsId, body, toolName, serverId, headers, sessionId,
                        access.userId());
        if (gate.refused()) {
            return dispatch.cpToolErrorResponse(body, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        final String gatedBody = gate.body();
        String policyToolName = McpProxyToolNames.backendName(
                catalog.findStdioServer(wsId, serverId).orElse(null), toolName);
        // Only the Agent path is run-bound; a direct user MCP mutation keeps DEV-016.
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

        // PLAN-275 M1: all tools, including __system__, pass policy; unknown tools deny.
        String rewritten = rewriter.rewrite(policyToolName, gatedBody, sessionId);
        // PLAN-0328 M1: Verdict uses the same context as the tool face; no second load.
        PolicyContext policyContext = policy.loadContext(access.userId(), wsId, sessionId);
        boolean userPrincipalOnly = !access.internalService();
        // task-870 / D-1921: an external MCP server is a resource of its own. Append it to the
        // object resources so the grant intersection requires BOTH; never replace them. The
        // CP-owned ids (`__system__`/`__cp__`) are not servers and must stay out, or every agent
        // preset would fail the built-in file tools (task-853 regression).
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
            // PLAN-0649 follow-up (2026-11-04): a pre-dispatch refusal must still answer with the
            // tool-result envelope. A bare 403 is turned by the MCP SDK into the generic
            // "Server returned an error response", so the model cannot classify the refusal and the
            // card carries no `refusalCode` — the opaque-failure shape 0649 exists to remove.
            return dispatch.cpToolErrorResponse(gatedBody, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        PolicyVerdict verdict = policy.evaluateVerdict(policyContext, policyToolName, rewritten, sessionId, null,
                access.userId(), wsId, gatewayResources, runId, responderPrincipalId, null);
        audit.record(sessionId, toolName, "request", rewritten);

        if (verdict.effect() == PolicyEffect.DENY) {
            sendToolNotice(sessionId, EventKeys.TOOL_EXEC_DENIED, toolName, verdict.reason());
            audit.record(sessionId, toolName, "deny", verdict.reason());
            // Same envelope rule as the authorization deny above: a policy DENY is a CP decision, so
            // the model gets a coded tool result instead of an HTTP error.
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
                // T1.7 R7: approval_grant_consumed is audited inside the consume transaction.
            } else if (approvalService.tryReuseSessionGrant(sessionId, wsId, toolName, gatedBody)) {
                // T1.7: an exact session fingerprint authorizes this dispatch without a new
                // pending approval (audited as grant_reused scope=session by the service).
                reusedSessionGrant = true;
            } else if (McpProxyApproval.isUserDirectMutation(headers, access) && McpProxyApproval.isWorkspaceUserMutationTool(toolName)) {
                // PLAN-290 B2: user file-panel mutations are UI-confirmed, not Agent-gated.
                audit.record(sessionId, toolName, "user_direct_allow", "no agent grant required");
            } else {
                if (McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                        && McpProxyConstants.SPAWN_AGENT_TOOL.equals(toolName)) {
                    // PLAN-0663 M1: the delegation budget is a "can this happen" fact, an approval is
                    // a "may this happen" decision. Check the budget BEFORE parking an approval
                    // request so a human is never asked to approve a spawn the current snapshot
                    // already forbids — and so the UI never opens a second modal for a spawn that
                    // cannot run (the BL-240 step4 residue). Read-only: the authoritative locked
                    // check still runs inside createSpawnFromParent (TOCTOU).
                    try {
                        delegationBudgetService.precheckBeforeApproval(
                                spawnInvocation.parentSessionId(), spawnInvocation.parentRunId(),
                                spawnInvocation.toolCallId());
                    } catch (com.cc01cc.p.xihe.cp.chat.DelegationRefusedException refused) {
                        // The refusal happens before any approval/dispatch transaction, so this is its
                        // durable home (INV-7). Detail carries phase=precheck; no prompt/arguments.
                        audit.recordDurableChange(access.userId(), wsId, "agent_spawn_refused",
                                "chat_session", sessionId, refused.auditDetail());
                        audit.record(sessionId, toolName, "tool_error", refused.getCode());
                        // PLAN-0649 envelope: a CP decision must reach the model as a coded tool
                        // result, otherwise the refusal is opaque and the card carries no refusalCode.
                        return dispatch.cpToolErrorResponse(gatedBody, refused.getCode());
                    }
                }
                sendToolNotice(sessionId, EventKeys.TOOL_EXEC_APPROVAL_REQUIRED, toolName,
                        verdict.reason());
                audit.record(sessionId, toolName, "approval_required", verdict.reason());
                return approval.approvalRequired(wsId, sessionId, toolName, gatedBody, headers, access);
            }
        }
        // ALLOW：引擎已记 policy_check / policy_verdict；模式放行另有 policy_allowed_by_mode。
        // PLAN-0328 T1.15：只为**实际派发**的调用构建安全 Verdict 快照（deny/未获批不落操作记录，
        // 也不得凭空造 Verdict）；快照随后挂到该次派发的既有记录条目上。
        // T1.7：会话指纹命中判为 reused=true（可审计），其余为 null（不适用）。
        ToolFaceRegistry.Face face = policy.faceOf(policyContext, policyToolName);
        // PLAN-0338：捕获改由 Run 终止触发（单次补拍）；派发前不再建立 checkpoint。
        String policySummary = SafePolicySummary.buildSnapshot(
                verdict, face, policyContext,
                reusedSessionGrant ? Boolean.TRUE : null).orElse(null);

        // PLAN-0510 T1.3 reserves lineage after authorization, before dispatch; provider IDs never reach MCP or Runtime.
        LineageInvocationService.Reservation lineageReservation = owned.reserveLineage(
                wsId, gatedBody, headers, sessionId, access, toolName, face);

        // task-1531 (DEV-018 §3): reserve before the first byte leaves CP, then settle or refund.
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

    /** task-1264：预算头、job 覆写与最终转发（__system__ / remote / stdio 三出口）。 */
    private ResponseEntity<String> applyForward(String wsId, String toolName, String serverId,
            String body, HttpHeaders headers, String sessionId, AccessContext access,
            String rewritten, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        // PLAN-0308 M1（spec S1/S2）：预算由 CP 唯一计算并下发；出站头只由 CP 写入，
        // 且先剥离上游同名头。此块位于 __system__ 分支之前——系统工具同样受管。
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
        // T3.4②（决策 #31）：输出上限授权（调用方只可收窄）；未配置时不下发该头。
        Long outputLimit = support.resolveConfigOutputLimit(wsId, access.userId());
        if (outputLimit != null) {
            mutable.set("X-Xihe-Tool-Output-Limit", String.valueOf(outputLimit));
        }
        headers = mutable;
        // PLAN-0308 M1 + PLAN-0407 T2.10（spec S2/S5.1）：三跳日志共用 LangChain tool
        // callback run_id; Agent and Runtime correlate through the canonical toolCallId.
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

        // PLAN-0373 T1.5 + 决策 #9（supersede #5 字面「全 tools/call」）：job 时限注入面
        // = 仅 start_background_process 每次覆写；其他工具（execute_command/web_fetch 等
        // 共享 timeout 键、remote MCP 严格 schema）完全不碰 body、不产 clamp 日志。
        // 注入点仍在 rewrite()/policy/approval 之后、路由分叉之前，且同时回写 body 与
        // rewritten 两变量，保证 job 工具三个出口携带同一覆写值：
        //   __system__ 转发原 body、remote 转发 rewritten 且在 forwardRemoteToRuntime
        //   重解析装 envelope、stdio 转发 rewritten。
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

        // Policy already evaluated above for all tool types (including __system__).
        // Route by server type: remote or local (system).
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

    /** task-1264：routeToolCall 的定位结果（error 非空表示已生成终态响应）。 */
    private record Route(String toolName, String serverId, ResponseEntity<String> error) {
    }

    /** CP-owned tools share one Agent-surface gate; adding a tool must not fork the rule. */
    private static boolean isCpOwnedTool(String toolName) {
        return SPAWN_AGENT_TOOL.equals(toolName)
                || ACQUIRE_CREDENTIAL_TOOL.equals(toolName)
                || SKILL_READ_TOOL.equals(toolName)
                || CP_OWNED_TEAM_TASK_TOOLS.contains(toolName);
    }

    /** Emits one tool-execution notice; the wire key is owned by {@link EventKeys}. */
    private void sendToolNotice(String sessionId, EventKeys.EventKey key, String toolName,
            String reason) {
        sse.send(sessionId, key.key(), Map.of("tool", toolName, "reason", reason));
    }
}
