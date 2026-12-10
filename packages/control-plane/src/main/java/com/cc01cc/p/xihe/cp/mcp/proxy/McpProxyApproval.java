package com.cc01cc.p.xihe.cp.mcp.proxy;

import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.AGENT_EXECUTION_CONTEXT_HEADERS;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.APPROVAL_REQUEST_TTL_SECONDS;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.APPROVAL_REJECTED_JSONRPC_CODE;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.APPROVAL_REJECTED_CODE;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;

/** task-1264：approval 段 —— 何时需要审批、审批帧生成与拒绝、三判。 */
public class McpProxyApproval {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyApproval.class);

    private final PolicyEngine policy;
    private final ApprovalService approvalService;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sse;
    private final McpProxySupport support;

    private McpProxyTransport transport;

    public McpProxyApproval(
            PolicyEngine policy,
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            SseEmitterManager sse,
            McpProxySupport support) {
        this.policy = policy;
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
        this.sse = sse;
        this.support = support;

    }

    /** task-1264：段间协作者后注入（构造环不可解）。 */
    public void wire(McpProxyTransport transport) {
        this.transport = transport;
    }

    public static boolean isUserDirectMutation(HttpHeaders headers, AccessContext access) {
        if (access == null || access.internalService()) {
            return false;
        }
        String runId = headers.getFirst("X-Chat-Run-Id");
        return runId == null || runId.isBlank();
    }

    public static boolean hasAgentExecutionContext(HttpHeaders headers) {
        return AGENT_EXECUTION_CONTEXT_HEADERS.stream()
                .map(headers::getFirst)
                .anyMatch(value -> value != null && !value.isBlank());
    }

    public static boolean isWorkspaceUserMutationTool(String toolName) {
        // PLAN-292 T4: write_file_binary removed — Gateway never exposes it,
        // so a user-direct MCP call with that name cannot exist.
        return switch (toolName) {
            case "write_file", "edit_file", "delete_file",
                 "delete_directory", "move_file", "copy_file", "mkdir" -> true;
            default -> false;
        };
    }

    public ResponseEntity<String> approvalRequired(
            String wsId, String sessionId, String toolName, String body,
            HttpHeaders headers, AccessContext access) {
        String runId = headers.getFirst("X-Chat-Run-Id");
        String applicationSessionId = access.applicationSessionId();
        ApprovalService.GateApprovalOutcome outcome = null;
        if (runId != null && !runId.isBlank() && applicationSessionId != null
                && !applicationSessionId.isBlank()) {
            try {
                outcome = approvalService.recordGatePending(applicationSessionId, runId, access.userId(),
                        wsId, toolName, body,
                        Instant.now().plusSeconds(APPROVAL_REQUEST_TTL_SECONDS)).orElse(null);
            } catch (RuntimeException e) {
                logger.warn("[LIFECYCLE] service=cp event=gate_approval_create_failed tool={} failureType={}",
                        toolName, e.getClass().getName());
            }
        }
        if (outcome == null) {
            return support.problem(HttpStatus.CONFLICT, "APPROVAL_REQUIRED",
                    "Tool execution requires approval before dispatch");
        }
        ChatApproval row = outcome.row();
        if (!outcome.parked()) {
            // task-2185 dedupe: an already decided ask must not re-card, only refuse visibly.
            return approvalRejectedFrame(body, toolName, row);
        }
        sse.send(applicationSessionId, "approval_request", approvalService.livePayload(row));
        return approvalRequiredFrame(body, toolName, runId, row);
    }

    public ResponseEntity<String> approvalRequiredFrame(String body, String toolName,
                                                         String runId, ChatApproval row) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", transport.readJsonRpcId(body));
        ObjectNode error = root.putObject("error");
        error.put("code", -32003);
        error.put("message", "APPROVAL_REQUIRED");
        ObjectNode data = error.putObject("data");
        data.put("status", HttpStatus.CONFLICT.value());
        data.put("code", "APPROVAL_REQUIRED");
        data.put("approvalRequestId", row.getRequestId().toString());
        data.put("tool", toolName);
        data.put("expiresAt", row.getExpiresAt().toString());
        data.put("retryHeader", "X-Xihe-Approval-Request-Id");
        if (runId != null && !runId.isBlank()) {
            data.put("statusUrl", "/api/v1/chat/runs/" + runId);
        }
        approvalService.displayPolicy(row)
                .ifPresent(policy -> data.set("policy", objectMapper.valueToTree(policy)));
        try {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Request-Id", row.getRequestId().toString())
                    .body(objectMapper.writeValueAsString(root));
        } catch (Exception e) {
            logger.error("[LIFECYCLE] service=cp event=approval_required_frame_failed tool={}", toolName, e);
            return support.problem(HttpStatus.CONFLICT, "APPROVAL_REQUIRED",
                    "Tool execution requires approval before dispatch");
        }
    }

    public ResponseEntity<String> approvalRejectedFrame(String body, String toolName, ChatApproval row) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", transport.readJsonRpcId(body));
        ObjectNode error = root.putObject("error");
        error.put("code", APPROVAL_REJECTED_JSONRPC_CODE);
        error.put("message", APPROVAL_REJECTED_CODE);
        ObjectNode data = error.putObject("data");
        data.put("status", HttpStatus.FORBIDDEN.value());
        data.put("code", APPROVAL_REJECTED_CODE);
        data.put("approvalRequestId", row.getRequestId().toString());
        data.put("tool", toolName);
        try {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Request-Id", row.getRequestId().toString())
                    .body(objectMapper.writeValueAsString(root));
        } catch (Exception e) {
            logger.error("[LIFECYCLE] service=cp event=approval_rejected_frame_failed tool={}", toolName, e);
            return support.problem(HttpStatus.FORBIDDEN, APPROVAL_REJECTED_CODE,
                    "Tool execution was rejected by the approval chain");
        }
    }
}
