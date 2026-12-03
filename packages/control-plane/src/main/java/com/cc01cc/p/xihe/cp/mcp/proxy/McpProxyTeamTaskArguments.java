package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.TeamTaskToolArguments;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;

import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_GET_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_UPDATE_TOOL;

/** Parses and shape-checks the four CP-owned team_task arguments before dispatch. */
final class McpProxyTeamTaskArguments {

    private McpProxyTeamTaskArguments() {
    }

    static TeamTaskToolArguments parse(ObjectMapper mapper, String body, String toolName) {
        try {
            JsonNode args = mapper.readTree(body).path("params").path("arguments");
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
}
