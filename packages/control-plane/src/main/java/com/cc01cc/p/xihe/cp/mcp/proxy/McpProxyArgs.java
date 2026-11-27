package com.cc01cc.p.xihe.cp.mcp.proxy;

import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_UPDATE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_LOG_MIN_LIMIT;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_LOG_MAX_LIMIT;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_LOG_DEFAULT_LIMIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import com.cc01cc.p.xihe.cp.skill.SkillReadService;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** task-1264：CP-owned 工具的参数解析与结果封装（纯函数，无状态）。 */
public final class McpProxyArgs {

    private McpProxyArgs() {
    }

    public static String optionalText(JsonNode args, String key, String toolName) {
        JsonNode node = args.path(key);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    toolName + " argument '" + key + "' must be a string");
        }
        return node.textValue();
    }

    public static Long requiredRevision(JsonNode args, String toolName) {
        JsonNode node = args.path("expectedRevision");
        if (node.isMissingNode() || node.isNull()) {
            if (TEAM_TASK_UPDATE_TOOL.equals(toolName)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        "team_task_update requires an expectedRevision argument");
            }
            return null;
        }
        if (!node.canConvertToLong() || !node.isIntegralNumber()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "expectedRevision must be an integer");
        }
        return node.longValue();
    }

    public static List<String> optionalStringList(JsonNode args, String key, String toolName) {
        JsonNode node = args.path(key);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    toolName + " argument '" + key + "' must be an array of strings");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode entry : node) {
            if (!entry.isTextual()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        toolName + " argument '" + key + "' must be an array of strings");
            }
            values.add(entry.textValue());
        }
        return values;
    }

    public static Map<String, Object> gitStatusOutput(
            RuntimeCheckpointClient.GitStatusResult result) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (RuntimeCheckpointClient.GitStatusEntry entry : result.entries()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", entry.status());
            item.put("path", entry.path());
            entries.add(item);
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("isRepository", result.isRepository());
        output.put("entries", entries);
        return output;
    }

    public static Map<String, Object> gitDiffOutput(RuntimeCheckpointClient.GitDiffResult result) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("isRepository", result.isRepository());
        output.put("patch", result.patch());
        output.put("truncated", result.truncated());
        output.put("patchBytes", result.patchBytes());
        return output;
    }

    public static Map<String, Object> gitLogOutput(RuntimeCheckpointClient.GitLogResult result) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (RuntimeCheckpointClient.GitLogEntry entry : result.entries()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("hash", entry.hash());
            item.put("shortHash", entry.shortHash());
            item.put("author", entry.author());
            item.put("committedAt", entry.committedAt());
            item.put("subject", entry.subject());
            entries.add(item);
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("isRepository", result.isRepository());
        output.put("entries", entries);
        output.put("truncated", result.truncated());
        return output;
    }

    public static List<String> extractGitPaths(JsonNode arguments) {
        JsonNode paths = arguments.path("paths");
        if (paths.isMissingNode() || paths.isNull()) {
            return List.of();
        }
        if (!paths.isArray()) {
            throw gitInvalidArguments("paths must be an array of workspace-relative strings", null);
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : paths) {
            if (!item.isTextual() || item.textValue().isBlank()) {
                throw gitInvalidArguments("paths entries must be non-empty strings", null);
            }
            values.add(item.textValue());
        }
        return List.copyOf(values);
    }

    public static int extractGitLimit(JsonNode arguments) {
        JsonNode limit = arguments.path("limit");
        if (limit.isMissingNode() || limit.isNull()) {
            return GIT_LOG_DEFAULT_LIMIT;
        }
        if (!limit.isIntegralNumber() || !limit.canConvertToInt()) {
            throw gitInvalidArguments("limit must be an integer between " + GIT_LOG_MIN_LIMIT
                    + " and " + GIT_LOG_MAX_LIMIT, null);
        }
        int value = limit.intValue();
        if (value < GIT_LOG_MIN_LIMIT || value > GIT_LOG_MAX_LIMIT) {
            throw gitInvalidArguments("limit must be between " + GIT_LOG_MIN_LIMIT + " and "
                    + GIT_LOG_MAX_LIMIT, null);
        }
        return value;
    }

    public static String extractGitRange(JsonNode arguments) {
        JsonNode range = arguments.path("range");
        if (range.isMissingNode() || range.isNull()) {
            return null;
        }
        if (!range.isTextual() || range.textValue().isBlank()) {
            throw gitInvalidArguments("range must be a non-empty commit range", null);
        }
        return range.textValue();
    }

    public static CpApiException gitInvalidArguments(String detail, Throwable cause) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS", detail, cause);
    }

    public static CpApiException invalidSkillArgument() {
        return new CpApiException(HttpStatus.BAD_REQUEST, SkillReadService.INVALID_ARGUMENTS,
                "skill_read requires the skill's uuid — use the skillId shown for this run's "
                        + "skill listing; qualified names and bare names are not accepted");
    }

    public static String cpToolResult(ObjectMapper mapper, String requestBody, Map<String, Object> output,
                               String errorCode) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", mapper.valueToTree(McpProxyProtocol.readJsonRpcId(mapper, requestBody)));
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        ObjectNode text = result.putArray("content").addObject();
        text.put("type", "text");
        if (errorCode != null) {
            result.put("isError", true);
            // PLAN-0649 M2 (T2.1, spec §1/§2 I2): the model-visible text stays byte-identical
            // ("Tool error: CODE"), and the *structured* code rides beside it so the Agent can
            // classify a refusal without parsing text. Same `structuredContent.code` shape the
            // PLAN-0628 skill_read envelope already uses; `detail`/`status` are deliberately not
            // added here (spec §5 keeps CP internals off the wire).
            result.putObject("structuredContent").put("code", errorCode);
            text.put("text", "Tool error: " + errorCode);
            return response.toString();
        }
        ObjectNode structured = mapper.valueToTree(output);
        result.set("structuredContent", structured);
        text.put("text", structured.toString());
        return response.toString();
    }
}
