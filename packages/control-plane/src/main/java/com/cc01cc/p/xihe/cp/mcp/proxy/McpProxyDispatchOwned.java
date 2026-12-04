package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.GitToolArguments;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.TeamTaskToolArguments;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.scratchpad.ScratchpadMcpArguments;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** task-1264：CP-owned 派发分流、spawn 上下文预备与 lineage 预留。 */
public final class McpProxyDispatchOwned {

    private final McpProxyInvoke invoke;

    public McpProxyDispatchOwned(McpProxyInvoke invoke) {
        this.invoke = invoke;
    }

    public ChatSubmissionService.SpawnInvocation prepareSpawn(String wsId, String body, String toolName,
            String serverId, HttpHeaders headers, String sessionId, AccessContext access) {
        if (!McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId) || !McpProxyConstants.SPAWN_AGENT_TOOL.equals(toolName)) {
            return null;
        }
        try {
            return invoke.agentSpawnExecutionService.prepareMcpInvocation(
                    body, headers, access.applicationSessionId(), access.userId(), wsId);
        } catch (CpApiException e) {
            invoke.audit.record(sessionId, toolName, "spawn_context_rejected", e.getCode());
            throw e;
        }
    }

    /** task-1889: the pre-approval target gate, answered as the same coded tool-error envelope. */
    public void requireTargetConsentBeforeApproval(ChatSubmissionService.SpawnInvocation spawnInvocation) {
        invoke.agentSpawnExecutionService.requireTargetAcceptsBeforeApproval(spawnInvocation);
    }
    public ResponseEntity<String> dispatchCpOwned(String body, HttpHeaders headers, String sessionId,
            AccessContext access, String wsId, String toolName, String serverId, String policySummary,
            LineageInvocationService.Reservation lineageReservation,
            ChatSubmissionService.SpawnInvocation spawnInvocation, String deferredApprovalGrantId) {
        boolean cpOwnedSpawn = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId) && McpProxyConstants.SPAWN_AGENT_TOOL.equals(toolName);
        boolean cpOwnedAcquire = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId) && McpProxyConstants.ACQUIRE_CREDENTIAL_TOOL.equals(toolName);
        boolean cpOwnedSkillRead = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId) && McpProxyConstants.SKILL_READ_TOOL.equals(toolName);
        boolean cpOwnedGit = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId) && McpProxyConstants.CP_OWNED_GIT_TOOLS.contains(toolName);
        if (cpOwnedAcquire) {
            // PLAN-0497 T2.1: gates above already ran the credential_use evaluation
            // (allow/ask on the extracted credential:<id> resource) and opened the
            // durable invocation — the handler now issues and delivers the lease.
            return invoke.dispatch.dispatchCpOwnedAcquire(body, headers, sessionId, access, policySummary, lineageReservation);
        }

        if (cpOwnedSpawn) {
            return invoke.dispatch.dispatchCpOwnedSpawn(body, headers, sessionId, access, spawnInvocation,
                    deferredApprovalGrantId, policySummary, lineageReservation);
        }

        if (cpOwnedSkillRead) {
            // PLAN-0628 M2b 收尾 A: validate the address form here, not inside the dispatch
            // handler. An invalid form must not open a dispatch attempt or touch the Run/service —
            // otherwise "qualified name" would still enter the dispatch path and be distinguishable
            // from the handler's own rejections.
            String skillId;
            try {
                skillId = invoke.dispatch.extractSkillArgument(body);
            } catch (CpApiException e) {
                invoke.audit.record(sessionId, McpProxyConstants.SKILL_READ_TOOL, "tool_error", e.getCode());
                return invoke.dispatch.mcpJsonResponse(invoke.dispatch.cpSkillReadErrorResult(body, e));
            }
            // PLAN-0628 M2b: the gates above already evaluated the `read` face (and skipped the
            // lineage reservation, which only applies to mutations) — the handler now resolves the
            // Run's frozen listing and returns current content.
            return invoke.dispatch.dispatchCpOwnedSkillRead(body, headers, sessionId, access, policySummary,
                    lineageReservation, skillId);
        }

        if (cpOwnedGit) {
            // PLAN-0686 G8: argument validation happens here, before the dispatch attempt is
            // opened — an out-of-window `limit` or a non-string path must not look like a Runtime
            // failure, and must not touch the Runtime at all.
            GitToolArguments gitArguments;
            try {
                gitArguments = invoke.dispatch.extractGitToolArguments(body, toolName);
            } catch (CpApiException e) {
                invoke.audit.record(sessionId, toolName, "tool_error", e.getCode());
                return invoke.dispatch.cpToolErrorResponse(body, e.getCode());
            }
            return invoke.dispatch.dispatchCpOwnedGit(body, headers, sessionId, access, wsId, toolName,
                    gitArguments, policySummary, lineageReservation);
        }

        boolean cpOwnedTeamTask = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                && McpProxyConstants.CP_OWNED_TEAM_TASK_TOOLS.contains(toolName);
        if (cpOwnedTeamTask) {
            // task-188 MVP5: argument validation happens here, before the dispatch attempt is
            // opened — a missing taskId / action / expectedRevision or a wrong-typed argument
            // must read as a CP argument refusal (INVALID_ARGUMENTS), never as a board failure.
            TeamTaskToolArguments teamTaskArguments;
            try {
                teamTaskArguments = invoke.dispatch.extractTeamTaskArguments(body, toolName);
            } catch (CpApiException e) {
                invoke.audit.record(sessionId, toolName, "tool_error", e.getCode());
                return invoke.dispatch.cpToolErrorResponse(body, e.getCode());
            }
            return invoke.dispatch.dispatchCpOwnedTeamTask(body, headers, sessionId, access, wsId, toolName,
                    teamTaskArguments, policySummary, lineageReservation);
        }

        boolean cpOwnedScratchpad = McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                && McpProxyConstants.CP_OWNED_SCRATCHPAD_TOOLS.contains(toolName);
        if (cpOwnedScratchpad) {
            try {
                return invoke.dispatch.dispatchCpOwnedScratchpad(body, headers, sessionId, access, wsId,
                        toolName, ScratchpadMcpArguments.parse(invoke.objectMapper, body, toolName),
                        policySummary, lineageReservation);
            } catch (CpApiException error) {
                invoke.audit.record(sessionId, toolName, "tool_error", error.getCode());
                return invoke.dispatch.cpToolErrorResponse(body, error.getCode());
            }
        }

        return null;
    }
    public LineageInvocationService.Reservation reserveLineage(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access,
            String toolName, ToolFaceRegistry.Face face) {
        LineageInvocationService.Reservation lineageReservation = null;
        if (!access.internalService() || ToolFaceRegistry.ACTION_READ.equals(face.actionClass())) {
            return null;
        }
        String runId = headers.getFirst("X-Chat-Run-Id");
        String runLocalToolCallId = invoke.support.canonicalToolCallIdFromHeader(headers);
        UUID mcpInvocationId = invoke.mcpInvocationService
                .findAgentInvocation(runId, runLocalToolCallId).orElse(null);
        try {
            LineageInvocationService.ReservationDecision decision = invoke.lineageInvocationService.reserve(
                    runId, runLocalToolCallId, mcpInvocationId,
                    headers.getFirst("X-Originating-Tool-Call-Id"), toolName, body);
            switch (decision.kind()) {
                case RESERVED -> lineageReservation = decision.reservation();
                case NOT_LINEAGED -> { /* Existing non-checkpoint Runs keep current behavior. */ }
                case REPLAY_BLOCKED -> {
                    invoke.attempt.settleRejectedLineageInvocation(mcpInvocationId);
                    invoke.audit.record(sessionId, toolName, "lineage_invocation_replay_blocked",
                            "RECONCILIATION_REQUIRED");
                    throw new CpApiException(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                            "Mutation result requires reconciliation");
                }
                case IDENTITY_CONFLICT -> {
                    invoke.attempt.settleRejectedLineageInvocation(mcpInvocationId);
                    invoke.audit.record(sessionId, toolName, "lineage_invocation_conflict",
                            "originating tool-call identity mismatch");
                    throw new CpApiException(HttpStatus.CONFLICT, "LINEAGE_INVOCATION_CONFLICT",
                            "Tool-call identity conflicts with a prior mutation");
                }
            }
        } catch (CpApiException e) {
            invoke.attempt.settleRejectedLineageInvocation(mcpInvocationId);
            throw e;
        }
        return lineageReservation;
    }
}
