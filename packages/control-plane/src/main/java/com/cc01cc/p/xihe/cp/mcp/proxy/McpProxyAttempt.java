package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpResult;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpResultKind;



import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.RunLeaseCodec;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;

/** task-1264：派发尝试账 —— lineage reservation、结果解析与 job state 落账。 */
public class McpProxyAttempt {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyAttempt.class);

    private final ObjectMapper objectMapper;
    private final McpInvocationService mcpInvocationService;
    private final LineageInvocationService lineageInvocationService;
    private final McpProxySupport support;
    private final McpProxyAuth auth;
    private McpProxyDispatch dispatch;

    public McpProxyAttempt(
            ObjectMapper objectMapper,
            McpInvocationService mcpInvocationService,
            LineageInvocationService lineageInvocationService,
            McpProxySupport support,
            McpProxyAuth auth) {
        this.objectMapper = objectMapper;
        this.mcpInvocationService = mcpInvocationService;
        this.lineageInvocationService = lineageInvocationService;
        this.support = support;
        this.auth = auth;

    }

    /** task-1264：段间协作者后注入（构造环不可解）。 */
    public void wire(McpProxyDispatch dispatch) {
        this.dispatch = dispatch;
    }

    public McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return startMcpDispatch(body, headers, sessionId, access, null);
    }

    public McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access,
                                        LineageInvocationService.Reservation lineageReservation) {
        return startMcpDispatch(body, headers, sessionId, access, lineageReservation, false);
    }

    public McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access,
                                        LineageInvocationService.Reservation lineageReservation,
                                        boolean projectTerminal) {
        if (!"tools/call".equals(auth.extractMethod(body))) {
            return null;
        }
        String toolName = auth.extractToolName(body);
        if (toolName == null || toolName.isBlank()) {
            return null;
        }
        String toolCallId = support.canonicalToolCallId(headers, body);
        if (toolCallId == null) {
            return null;
        }
        String requestId = headers.getFirst("X-Request-Id");
        UUID invocationId = lineageReservation == null ? null : lineageReservation.mcpInvocationId();
        if (lineageReservation != null
                && !lineageReservation.runLocalToolCallId().toString().equals(toolCallId)) {
            throw new CpApiException(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                    "Reserved mutation identity no longer matches the dispatch");
        }
        if (invocationId == null && McpProxyApproval.isUserDirectMutation(headers, access) && McpProxyApproval.isWorkspaceUserMutationTool(toolName)) {
            invocationId = mcpInvocationService.openDirectUserInvocation(
                    sessionId, com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspaceId(),
                    com.cc01cc.p.xihe.cp.config.TenantContext.getUserId(), toolCallId, toolName,
                    requestId, support.safePreview(body)).orElse(null);
        } else if (invocationId == null) {
            invocationId = mcpInvocationService.findAgentInvocation(
                    headers.getFirst("X-Chat-Run-Id"), toolCallId).orElse(null);
        }
        boolean terminalProjection = projectTerminal
                && McpProxyConstants.TERMINAL_TOOLS.contains(toolName);
        if (terminalProjection && invocationId == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "TERMINAL_INVOCATION_REQUIRED",
                    "Terminal tools require a durable MCP invocation");
        }
        if (terminalProjection && McpProxyConstants.TERMINAL_START_TOOL.equals(toolName)) {
            mcpInvocationService.beginTerminalSandbox(invocationId);
        }
        UUID dispatchAttemptId = startAgentDispatchAttempt(invocationId, requestId);
        if (lineageReservation != null && (invocationId == null || dispatchAttemptId == null)) {
            throw new CpApiException(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                    "Mutation dispatch provenance is unavailable");
        }
        return new McpDispatch(toolName, toolCallId, invocationId, dispatchAttemptId,
                lineageReservation, terminalProjection);
    }

    public void finishMcpDispatchAttempt(McpDispatch dispatch, int httpStatus,
                                          String errorCode, String responseBody) {
        if (dispatch == null) {
            return;
        }
        McpResult mcpResult = parseMcpResult(responseBody);
        McpInvocationService.McpDispatchVerdict verdict =
                mcpResult == null ? McpInvocationService.McpDispatchVerdict.UNDECIDABLE
                        : switch (mcpResult.kind()) {
                            case TOOL_ERROR -> McpInvocationService.McpDispatchVerdict.TOOL_ERROR;
                            case PROTOCOL_ERROR -> McpInvocationService.McpDispatchVerdict.PROTOCOL_ERROR;
                            case COMPLETED -> McpInvocationService.McpDispatchVerdict.COMPLETED;
                        };
        if (dispatch.invocationId() != null && dispatch.dispatchAttemptId() != null) {
            try {
                mcpInvocationService.finishDispatchAttempt(dispatch.invocationId(),
                        dispatch.dispatchAttemptId(), httpStatus, errorCode, verdict);
            } catch (RuntimeException e) {
                logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_attempt_finish_failed invocationId={} attemptId={} failureType={}",
                        dispatch.invocationId(), dispatch.dispatchAttemptId(),
                        e.getClass().getName(), e);
            }
        }
        projectTerminalResult(dispatch, httpStatus, errorCode, mcpResult, responseBody);
        if (dispatch.lineageReservation() != null) {
            // Only a complete, parseable MCP success is a completed invocation.
            // Tool/protocol errors, non-2xx, and transport-unknown responses may
            // still follow a partial side effect, so they remain fail-closed.
            String lineageStatus = httpStatus >= 200 && httpStatus < 300
                    && errorCode == null && mcpResult != null && mcpResult.kind() == McpResultKind.COMPLETED
                    ? com.cc01cc.p.xihe.cp.principal.entity.AgentLineageInvocation.STATUS_COMPLETED
                    : com.cc01cc.p.xihe.cp.principal.entity.AgentLineageInvocation.STATUS_AMBIGUOUS;
            try {
                lineageInvocationService.settle(dispatch.lineageReservation(), lineageStatus);
            } catch (RuntimeException e) {
                logger.error("[LIFECYCLE] service=cp event=lineage_invocation_settle_failed failureType={}",
                        e.getClass().getName(), e);
            }
        }
    }

    public McpResult parseMcpResult(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            var root = objectMapper.readTree(responseBody);
            var error = root.path("error");
            if (error.isObject()) {
                String suffix = error.hasNonNull("code") ? ":" + error.get("code").asInt() : "";
                return new McpResult(McpResultKind.PROTOCOL_ERROR, "MCP_PROTOCOL_ERROR" + suffix);
            }
            var result = root.path("result");
            if (result.isMissingNode() || !result.isObject()) {
                return null;
            }
            return result.path("isError").asBoolean(false)
                    ? new McpResult(McpResultKind.TOOL_ERROR, "MCP_RESULT_IS_ERROR")
                    : new McpResult(McpResultKind.COMPLETED, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void projectTerminalResult(McpDispatch dispatch, int httpStatus, String errorCode,
                                       McpResult mcpResult, String responseBody) {
        if (dispatch == null || !dispatch.terminalProjection() || dispatch.invocationId() == null) {
            return;
        }
        boolean completed = httpStatus >= 200 && httpStatus < 300 && errorCode == null
                && mcpResult != null && mcpResult.kind() == McpResultKind.COMPLETED;
        try {
            if (McpProxyConstants.TERMINAL_START_TOOL.equals(dispatch.toolName())) {
                if (completed) {
                    mcpInvocationService.activateTerminalSandbox(
                            dispatch.invocationId(), responseBody);
                } else {
                    mcpInvocationService.failTerminalSandbox(
                            dispatch.invocationId(),
                            terminalFailureReason(httpStatus, errorCode, mcpResult),
                            terminalOutcomeUnknown(httpStatus, errorCode));
                }
            } else if (McpProxyConstants.TERMINAL_CLOSE_TOOL.equals(dispatch.toolName())
                    && completed) {
                mcpInvocationService.closeTerminalSandbox(
                        dispatch.invocationId(), responseBody);
            }
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=terminal_sandbox_projection_failed "
                            + "invocationId={} tool={} failureType={}",
                    dispatch.invocationId(), dispatch.toolName(),
                    e.getClass().getName(), e);
        }
    }

    private static String terminalFailureReason(int httpStatus, String errorCode,
                                                McpResult result) {
        if (errorCode != null && !errorCode.isBlank()) {
            return errorCode;
        }
        if (result == null) {
            return "MCP_RESULT_UNPARSEABLE";
        }
        if (result.errorCode() != null && !result.errorCode().isBlank()) {
            return result.errorCode();
        }
        return "TERMINAL_START_HTTP_" + httpStatus;
    }

    private static boolean terminalOutcomeUnknown(int httpStatus, String errorCode) {
        return httpStatus <= 0 || httpStatus >= 500
                || (errorCode != null && errorCode.endsWith("_UNKNOWN"));
    }

    /** task-1723: CP-frozen scoped roots for the Runtime tool call, when present. */
    public String rootGrantsHeader(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        return mcpInvocationService
                .rootGrantsHeaderForRun(headers.getFirst("X-Chat-Run-Id"))
                .orElse(null);
    }

    /**
     * The incoming Authorization Bearer is the run Lease for an Agent-mediated
     * MCP call. User JWTs have no {@code X-Chat-Run-Id}, so they return "" and
     * are neither required to carry a Lease nor forwarded one.
     */
    public String runLease(HttpHeaders headers) {
        String runId = headers == null ? null : headers.getFirst("X-Chat-Run-Id");
        if (runId == null || runId.isBlank()) {
            return "";
        }
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        String token = authorization.substring(7).trim();
        return RunLeaseCodec.looksLikeLease(token) ? token : null;
    }

    /** Attach the run Lease to a Runtime request; false means it was required but absent. */
    public boolean attachRunLease(HttpHeaders headers, java.net.http.HttpRequest.Builder builder) {
        String lease = runLease(headers);
        if (lease == null) {
            return false;
        }
        if (!lease.isEmpty()) {
            builder.header("X-XH-Run-Lease", lease);
        }
        return true;
    }

    /** task-2089: the Run's frozen working root for default-root tool calls. */
    public String workingRootHeader(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        return mcpInvocationService
                .workingRootIdForRun(headers.getFirst("X-Chat-Run-Id"))
                .orElse(null);
    }

    /** task-1745: CP narrows by this call's tool + target inside the frozen Run set. */
    public String rootGrantsHeaderForCall(HttpHeaders headers, String body) {
        if (headers == null) {
            return null;
        }
        String runId = headers.getFirst("X-Chat-Run-Id");
        if (runId == null || runId.isBlank()) {
            return null;
        }
        try {
            tools.jackson.databind.JsonNode root = objectMapper.readTree(body);
            String method = root.path("method").asText("");
            if (!"tools/call".equals(method)) {
                return rootGrantsHeader(headers);
            }
            String toolName = root.path("params").path("name").asText("");
            tools.jackson.databind.JsonNode arguments =
                    root.path("params").path("arguments");
            return mcpInvocationService
                    .rootGrantsHeaderForCall(runId, toolName, arguments)
                    .orElse(null);
        } catch (Exception invalid) {
            logger.debug("Per-call root grants skipped: MCP body is not valid JSON");
            return rootGrantsHeader(headers);
        }
    }

    public void attachPolicySummary(McpDispatch dispatch, String policySummary) {
        if (policySummary == null || policySummary.isBlank()) {
            return;
        }
        if (dispatch == null || dispatch.invocationId() == null) {
            return;
        }
        try {
            mcpInvocationService.attachPolicySummary(dispatch.invocationId(), policySummary);
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=mcp_invocation_policy_summary_failed invocationId={} failureType={}",
                    dispatch.invocationId(), e.getClass().getName());
        }
    }

    public UUID startAgentDispatchAttempt(UUID invocationId, String requestId) {
        if (invocationId == null) {
            return null;
        }
        try {
            return mcpInvocationService.startDispatchAttempt(invocationId, requestId).orElse(null);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_attempt_start_failed invocationId={} failureType={}",
                    invocationId, e.getClass().getName(), e);
            return null;
        }
    }

    /** The durable invocation id keys the budget pool; a call without one gets a fresh id. */
    public UUID budgetOperationItemId(String body, HttpHeaders headers) {
        String toolCallId = support.canonicalToolCallId(headers, body);
        if (toolCallId != null) {
            UUID invocationId = mcpInvocationService.findAgentInvocation(
                    headers.getFirst("X-Chat-Run-Id"), toolCallId).orElse(null);
            if (invocationId != null) {
                return invocationId;
            }
        }
        return UUID.randomUUID();
    }

    /** The leaf session for budget attribution: the authenticated application session wins. */
    public static String leafSession(String sessionId, AccessContext access) {
        if (access.applicationSessionId() != null && !access.applicationSessionId().isBlank()) {
            return access.applicationSessionId();
        }
        return sessionId;
    }

    public void settleRejectedLineageInvocation(UUID invocationId) {
        if (invocationId == null) {
            return;
        }
        try {
            mcpInvocationService.startDispatchAttempt(invocationId, null).ifPresent(attemptId ->
                    mcpInvocationService.finishDispatchAttempt(invocationId, attemptId, 409,
                            "LINEAGE_INVOCATION_REJECTED",
                            McpInvocationService.McpDispatchVerdict.PROTOCOL_ERROR));
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=lineage_invocation_rejection_record_failed failureType={}",
                    e.getClass().getName(), e);
        }
    }
}
