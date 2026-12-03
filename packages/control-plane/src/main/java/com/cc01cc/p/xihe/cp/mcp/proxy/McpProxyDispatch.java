package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.GitToolArguments;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.TeamTaskToolArguments;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SPAWN_AGENT_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.ACQUIRE_CREDENTIAL_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SKILL_READ_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_STATUS_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_DIFF_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_CREATE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_LIST_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_GET_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_UPDATE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_LOG_DEFAULT_LIMIT;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.STATELESS_PROTOCOL_VERSION;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.chat.ToolRefusalCodes;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.skill.SkillReadService;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService;

/** task-1264：CP-owned 工具派发与结果封装（spawn / team_task / credential / skill / git）。 */
public class McpProxyDispatch {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyDispatch.class);

    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService;
    private final AgentSpawnExecutionService agentSpawnExecutionService;
    private final CredentialLeaseService credentialLeaseService;
    private final com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService;
    private final RuntimeCheckpointClient runtimeCheckpointClient;
    private final com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService;
    private final ScratchpadService scratchpadService;
    private final McpProxySupport support;

    private McpProxyTransport transport;
    private McpProxyAttempt attempt;

    public McpProxyDispatch(
            AuditLogger audit,
            ObjectMapper objectMapper,
            com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService,
            AgentSpawnExecutionService agentSpawnExecutionService,
            CredentialLeaseService credentialLeaseService,
            com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService,
            RuntimeCheckpointClient runtimeCheckpointClient,
            com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService,
            ScratchpadService scratchpadService,
            McpProxySupport support) {
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.chatRunStatusReadService = chatRunStatusReadService;
        this.agentSpawnExecutionService = agentSpawnExecutionService;
        this.credentialLeaseService = credentialLeaseService;
        this.skillReadService = skillReadService;
        this.runtimeCheckpointClient = runtimeCheckpointClient;
        this.teamTaskService = teamTaskService;
        this.scratchpadService = scratchpadService;
        this.support = support;

    }

    /** task-1264：段间协作者后注入（构造环不可解）。 */
    public void wire(McpProxyTransport transport) {
        this.transport = transport;
    }
    /** task-1264：段间协作者后注入（构造环不可解）。 */
    public void wire(McpProxyAttempt attempt) {
        this.attempt = attempt;
    }

    public ResponseEntity<String> dispatchCpOwnedSpawn(
            String body, HttpHeaders headers, String sessionId, AccessContext access,
            ChatSubmissionService.SpawnInvocation invocation, String approvalGrantId, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        String responseBody;
        try {
            ChatSubmissionService.SpawnResult child = agentSpawnExecutionService.execute(invocation,
                    new ChatSubmissionService.SpawnAuthorization(
                            invocation.authorizationBody(), approvalGrantId, policySummary));
            Map<String, Object> output = Map.of(
                    "sessionId", child.sessionId(),
                    "runId", child.runId(),
                    "principalId", child.principalId(),
                    "workspaceId", child.workspaceId());
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, output, null);
            audit.record(sessionId, SPAWN_AGENT_TOOL, "allow",
                    "childRunId=" + child.runId() + " childSessionId=" + child.sessionId());
        } catch (CpApiException e) {
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, e.getCode());
            audit.record(sessionId, SPAWN_AGENT_TOOL, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=spawn_mcp_dispatch_failed sessionId={} runId={} invocationId={} failureType={}",
                    sessionId, invocation.parentRunId(), invocation.mcpInvocationId(),
                    e.getClass().getSimpleName(), e);
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, ToolRefusalCodes.SPAWN_EXECUTION_FAILED);
            audit.record(sessionId, SPAWN_AGENT_TOOL, "tool_error", ToolRefusalCodes.SPAWN_EXECUTION_FAILED);
        }

        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public ResponseEntity<String> cpToolErrorResponse(String body, String code) {
        return mcpJsonResponse(McpProxyArgs.cpToolResult(objectMapper, body, null, code));
    }

    public ResponseEntity<String> dispatchCpOwnedTeamTask(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String wsId,
            String toolName, TeamTaskToolArguments arguments, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        String responseBody;
        try {
            // The caller session is established by the generic internal-service gate above
            // (agent_session_required); it is reused here as the board identity, never re-checked.
            String callerSessionId = access.applicationSessionId();
            String userId = access.userId();
            Map<String, Object> output;
            switch (toolName) {
                case TEAM_TASK_CREATE_TOOL -> output = teamTaskService.create(
                        toolName, userId, wsId, callerSessionId,
                        arguments.subject(), arguments.description(),
                        arguments.blockedBy(), arguments.writeScopes()).toWire();
                case TEAM_TASK_LIST_TOOL -> output = Map.of("tasks", teamTaskService.list(
                        toolName, userId, wsId, callerSessionId).stream()
                        .map(com.cc01cc.p.xihe.cp.chat.TeamTaskService.TeamTaskView::toWire).toList());
                case TEAM_TASK_GET_TOOL -> output = teamTaskService.get(
                        toolName, userId, wsId, callerSessionId, arguments.taskId()).toWire();
                case TEAM_TASK_UPDATE_TOOL -> output = teamTaskService.update(
                        toolName, userId, wsId, callerSessionId,
                        arguments.taskId(), arguments.action(), arguments.expectedRevision(),
                        arguments.ownerSessionId(), arguments.subject(), arguments.description(),
                        arguments.status(), arguments.blockedBy(), arguments.writeScopes()).toWire();
                default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "unreachable: " + toolName);
            }
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, output, null);
            audit.record(sessionId, toolName, "allow",
                    "sessionId=" + callerSessionId + " taskId=" + arguments.taskId());
        } catch (CpApiException e) {
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, e.getCode());
            audit.record(sessionId, toolName, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=team_task_dispatch_failed sessionId={} tool={} failureType={}",
                    sessionId, toolName, e.getClass().getSimpleName(), e);
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, "TEAM_TASK_DISPATCH_FAILED");
            audit.record(sessionId, toolName, "tool_error", "TEAM_TASK_DISPATCH_FAILED");
        }
        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public ResponseEntity<String> dispatchCpOwnedScratchpad(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String workspaceId,
            String toolName, Map<String, Object> arguments, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        String responseBody;
        try {
            String runId = headers.getFirst("X-Chat-Run-Id");
            if (runId == null || runId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "RUN_CONTEXT_REQUIRED",
                        "Scratchpad tools require a chat run context");
            }
            if (support.uuidOrNull(runId) == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_RUN_CONTEXT",
                        "Chat run id must be a UUID");
            }
            UUID principalId = chatRunStatusReadService.agentPrincipalIdByRunId(runId)
                    .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Chat run has no Agent principal bound"));
            UUID workspace = support.uuidOrNull(workspaceId);
            if (workspace == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                        "Workspace id must be a UUID");
            }
            Map<String, Object> output = scratchpadService.runAgentTool(toolName, principalId, workspace, arguments);
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, output, null);
            audit.record(sessionId, toolName, "allow", "ownerPrincipalId=" + principalId);
        } catch (CpApiException error) {
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, error.getCode());
            audit.record(sessionId, toolName, "tool_error", error.getCode());
        } catch (RuntimeException error) {
            logger.error("[LIFECYCLE] service=cp event=scratchpad_dispatch_failed sessionId={} tool={} failureType={}",
                    sessionId, toolName, error.getClass().getSimpleName(), error);
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, "SCRATCHPAD_DISPATCH_FAILED");
            audit.record(sessionId, toolName, "tool_error", "SCRATCHPAD_DISPATCH_FAILED");
        }
        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public TeamTaskToolArguments extractTeamTaskArguments(String body, String toolName) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode args = root.path("params").path("arguments");
            if (!args.isObject() && !args.isMissingNode()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        toolName + " arguments must be a JSON object");
            }
            TeamTaskToolArguments extracted = new TeamTaskToolArguments(
                    McpProxyArgs.optionalText(args, "taskId", toolName),
                    McpProxyArgs.optionalText(args, "action", toolName),
                    McpProxyArgs.requiredRevision(args, toolName),
                    McpProxyArgs.optionalText(args, "ownerSessionId", toolName),
                    McpProxyArgs.optionalText(args, "subject", toolName),
                    McpProxyArgs.optionalText(args, "description", toolName),
                    McpProxyArgs.optionalText(args, "status", toolName),
                    McpProxyArgs.optionalStringList(args, "blockedBy", toolName),
                    McpProxyArgs.optionalStringList(args, "writeScopes", toolName));
            boolean needsTask = TEAM_TASK_GET_TOOL.equals(toolName)
                    || TEAM_TASK_UPDATE_TOOL.equals(toolName);
            if (needsTask && (extracted.taskId() == null || extracted.taskId().isBlank())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        toolName + " requires a taskId argument");
            }
            if (TEAM_TASK_UPDATE_TOOL.equals(toolName)
                    && (extracted.action() == null || extracted.action().isBlank())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        "team_task_update requires an action argument");
            }
            return extracted;
        } catch (JsonProcessingException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "Tool arguments must be valid JSON", e);
        }
    }

    public ResponseEntity<String> dispatchCpOwnedAcquire(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        String runId = headers.getFirst("X-Chat-Run-Id");
        String responseBody;
        try {
            if (runId == null || runId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "RUN_CONTEXT_REQUIRED",
                        "acquire_credential requires a chat run context");
            }
            String credentialId = extractCredentialIdArgument(body);
            // PLAN-0689 A3b (T1.5 / design §3-A): a credential lease belongs to the run's own
            // principal. A run without a stamp is refused — never fall back to the Session column.
            String principalId = chatRunStatusReadService.agentPrincipalIdByRunId(runId)
                    .map(UUID::toString)
                    .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Chat run has no Agent principal bound"));
            CredentialLeaseService.IssuedVariableToken issued = credentialLeaseService.issueVariableToken(
                    credentialId, principalId, access.applicationSessionId(), runId, access.workspaceId());
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, Map.of(
                    "token", issued.token(),
                    "expiresAt", issued.expiresAt().toString(),
                    "leaseId", issued.leaseId()), null);
            // Identifiers only — never the value (0497 I5).
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "allow",
                    "credentialId=" + credentialId + " leaseId=" + issued.leaseId());
        } catch (CpApiException e) {
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, e.getCode());
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=credential_acquire_failed sessionId={} failureType={}",
                    sessionId, e.getClass().getSimpleName(), e);
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, null, ToolRefusalCodes.ACQUIRE_EXECUTION_FAILED);
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "tool_error", ToolRefusalCodes.ACQUIRE_EXECUTION_FAILED);
        }
        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public String extractCredentialIdArgument(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode credentialId = root.path("params").path("arguments").path("credentialId");
            if (!credentialId.isTextual() || credentialId.textValue().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        "acquire_credential requires a credentialId argument");
            }
            String raw = credentialId.textValue().trim();
            // Wave review: the policy extractor accepts the canonical credential:<uuid>
            // form as-is — strip the prefix here so both spellings deliver identically.
            if (raw.startsWith(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX)) {
                raw = raw.substring(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX.length());
            }
            return raw;
        } catch (JsonProcessingException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "Tool arguments must be valid JSON", e);
        }
    }

    public ResponseEntity<String> dispatchCpOwnedSkillRead(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String policySummary,
            LineageInvocationService.Reservation lineageReservation, String skillId) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        String responseBody;
        try {
            String runId = headers.getFirst("X-Chat-Run-Id");
            if (runId == null || runId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "RUN_CONTEXT_REQUIRED",
                        "skill_read requires a chat run context");
            }
            // PLAN-0689 A3b (T1.3 / design §3-A): D28-43's premise was "capture used the Session's
            // Agent principal", so the legacy fallback had to match it. Capture is run-based now
            // (ChatSubmissionService stamps the run), so this read must be the run's stamp too. A
            // run without a stamp is refused rather than borrowing the Session's PRIMARY row.
            String principalId = chatRunStatusReadService.agentPrincipalIdByRunId(runId)
                    .map(UUID::toString)
                    .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Chat run has no Agent principal bound"));
            SkillReadService.Result read = skillReadService.read(
                    new SkillReadService.Query(
                            UUID.fromString(runId), access.applicationSessionId(),
                            support.uuidOrNull(principalId), skillId));
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, read.toMap(), null);
            // Identifiers and a version only — the body never enters the audit stream.
            audit.record(sessionId, SKILL_READ_TOOL, "allow",
                    "skillId=" + read.skillId() + " version=" + read.version()
                            + " snapshotAbsent=" + read.snapshotAbsent());
        } catch (CpApiException e) {
            responseBody = cpSkillReadErrorResult(body, e);
            audit.record(sessionId, SKILL_READ_TOOL, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=skill_read_dispatch_failed sessionId={} failureType={}",
                    sessionId, e.getClass().getSimpleName(), e);
            audit.record(sessionId, SKILL_READ_TOOL, "tool_error", "SKILL_READ_FAILED");
            responseBody = cpSkillReadErrorResult(body, new CpApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "SKILL_READ_FAILED",
                    "skill_read could not complete; retry or report to the administrator"));
        }
        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public ResponseEntity<String> dispatchCpOwnedGit(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String wsId,
            String toolName, GitToolArguments arguments, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        RuntimeCheckpointClient.Outcome outcome;
        Map<String, Object> output = null;
        String reason = null;
        if (GIT_STATUS_TOOL.equals(toolName)) {
            RuntimeCheckpointClient.GitStatusResult result =
                    runtimeCheckpointClient.workspaceGitStatus(wsId);
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = McpProxyArgs.gitStatusOutput(result);
            }
        } else if (GIT_DIFF_TOOL.equals(toolName)) {
            RuntimeCheckpointClient.GitDiffResult result =
                    runtimeCheckpointClient.workspaceGitDiff(wsId, arguments.paths());
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = McpProxyArgs.gitDiffOutput(result);
            }
        } else {
            RuntimeCheckpointClient.GitLogResult result = runtimeCheckpointClient.workspaceGitLog(
                    wsId, arguments.limit(), arguments.paths(), arguments.range());
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = McpProxyArgs.gitLogOutput(result);
            }
        }
        if (outcome == RuntimeCheckpointClient.Outcome.TRANSPORT) {
            DependencyFailure failure = support.dependencyFailure("runtime", "unreachable", true);
            audit.record(sessionId, toolName, "dependency_unavailable", "runtime:unreachable");
            attempt.finishMcpDispatchAttempt(dispatch, failure.status().value(), failure.code(), null);
            return support.dependencyProblem(failure);
        }
        String responseBody;
        if (outcome == RuntimeCheckpointClient.Outcome.OK) {
            responseBody = McpProxyArgs.cpToolResult(objectMapper, body, output, null);
            // Shape facts only — the patch body and commit subjects never enter the audit stream.
            audit.record(sessionId, toolName, "allow", "isRepository=" + output.get("isRepository")
                    + " truncated=" + output.getOrDefault("truncated", false));
        } else {
            String code = outcome == RuntimeCheckpointClient.Outcome.INVALID_REQUEST
                    ? "INVALID_ARGUMENTS" : null;
            responseBody = cpGitToolErrorResult(body, code, reason);
            audit.record(sessionId, toolName, "tool_error", reason);
        }
        attempt.finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    public String cpGitToolErrorResult(String requestBody, String code, String reason) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", objectMapper.valueToTree(transport.readJsonRpcId(requestBody)));
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        result.put("isError", true);
        ObjectNode structured = result.putObject("structuredContent");
        if (code != null) {
            structured.put("code", code);
        }
        structured.put("reason", reason);
        ObjectNode text = result.putArray("content").addObject();
        text.put("type", "text");
        text.put("text", "Tool error: " + reason);
        return response.toString();
    }

    public GitToolArguments extractGitToolArguments(String body, String toolName) {
        JsonNode arguments;
        try {
            arguments = objectMapper.readTree(body).path("params").path("arguments");
        } catch (JsonProcessingException e) {
            throw McpProxyArgs.gitInvalidArguments("Tool arguments must be valid JSON", e);
        }
        if (!arguments.isObject() && !arguments.isMissingNode()) {
            throw McpProxyArgs.gitInvalidArguments("Tool arguments must be a JSON object", null);
        }
        if (GIT_STATUS_TOOL.equals(toolName)) {
            return new GitToolArguments(List.of(), GIT_LOG_DEFAULT_LIMIT, null);
        }
        List<String> paths = McpProxyArgs.extractGitPaths(arguments);
        if (GIT_DIFF_TOOL.equals(toolName)) {
            return new GitToolArguments(paths, GIT_LOG_DEFAULT_LIMIT, null);
        }
        return new GitToolArguments(paths, McpProxyArgs.extractGitLimit(arguments), McpProxyArgs.extractGitRange(arguments));
    }


    public String extractSkillArgument(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode skill = root.path("params").path("arguments").path("skill");
            if (!skill.isTextual() || skill.textValue().isBlank()) {
                throw McpProxyArgs.invalidSkillArgument();
            }
            return SkillReadService.requireSkillIdArgument(skill.textValue()).toString();
        } catch (JsonProcessingException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    SkillReadService.INVALID_ARGUMENTS,
                    "Tool arguments must be valid JSON", e);
        }
    }


    public String cpSkillReadErrorResult(String requestBody, CpApiException failure) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", objectMapper.valueToTree(transport.readJsonRpcId(requestBody)));
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        result.put("isError", true);
        ObjectNode structured = result.putObject("structuredContent");
        structured.put("code", failure.getCode());
        structured.put("detail", failure.getMessage());
        structured.put("status", failure.getStatus().value());
        ObjectNode text = result.putArray("content").addObject();
        text.put("type", "text");
        text.put("text", failure.getMessage());
        return response.toString();
    }

    public ResponseEntity<String> mcpJsonResponse(String body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header("MCP-Protocol-Version", STATELESS_PROTOCOL_VERSION)
                .body(body);
    }
}
