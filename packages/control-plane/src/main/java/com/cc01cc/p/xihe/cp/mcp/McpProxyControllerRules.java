package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import java.net.http.HttpRequest;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyArgs;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.ForwardWait;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyApproval;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyCatalog;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.AuthorizationResult;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.GitToolArguments;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.JobTimeoutConfig;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.MappingRefresh;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpResult;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RebuildOutcome;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RemoteToolFetch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.SystemToolSurface;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.TeamTaskToolArguments;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;


/**
 * task-1264：{@link McpProxyController} 的委派规则层。
 *
 * <p>本类只把调用转给 {@code proxy/} 下的分段实现；父类保留字段与 bind 装配。
 * 再抽一层是为了让每一份文件都落在 FileLength(500) 之内。</p>
 */
public abstract class McpProxyControllerRules extends McpProxyControllerBase {

    ResponseEntity<String> handleInitialize( String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return catalog.handleInitialize(wsId, body, headers, sessionId, access);
    }

    ResponseEntity<String> handleToolsList( String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return catalog.handleToolsList(wsId, body, headers, sessionId, access);
    }

    MappingRefresh refreshToolMapping( String wsId, String listBody, HttpHeaders headers, String sessionId, AccessContext access, Map<String, String> mapping, List<Map<String, Object>> allTools) {
        return catalog.refreshToolMapping(wsId, listBody, headers, sessionId, access, mapping, allTools);
    }

    SystemToolSurface populateSystemTools( String wsId, HttpHeaders headers, AccessContext access) {
        return catalog.populateSystemTools(wsId, headers, access);
    }

    static int evictSystemMappings(Map<String, String> mapping) {
        return McpProxyCatalog.evictSystemMappings(mapping);
    }

    DependencyFailure dependencyFailureFromResponse(ResponseEntity<String> response) {
        return support.dependencyFailureFromResponse(response);
    }

    static DependencyFailure classifyUpstreamStatus(String dependency, int status) {
        return McpProxySupport.classifyUpstreamStatus(dependency, status);
    }

    static DependencyFailure classifyTransportFailure(String dependency, Exception error) {
        return McpProxySupport.classifyTransportFailure(dependency, error);
    }

    static DependencyFailure dependencyFailure(String dependency, String reason, boolean retryable) {
        return McpProxySupport.dependencyFailure(dependency, reason, retryable);
    }

    static DependencyFailure dependencyFailure( String dependency, String reason, boolean retryable, Integer upstreamStatus) {
        return McpProxySupport.dependencyFailure(dependency, reason, retryable, upstreamStatus);
    }

    static String reasonFromRuntimeCode(String code) {
        return McpProxySupport.reasonFromRuntimeCode(code);
    }

    String runtimeProblemCode(String body) {
        return support.runtimeProblemCode(body);
    }

    Integer runtimeProblemUpstreamStatus(String body, int fallbackStatus) {
        return support.runtimeProblemUpstreamStatus(body, fallbackStatus);
    }

    static boolean retryableForReason(String reason, Integer upstreamStatus) {
        return McpProxySupport.retryableForReason(reason, upstreamStatus);
    }

    ResponseEntity<String> handleToolsCall( String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return invoke.handleToolsCall(wsId, body, headers, sessionId, access);
    }

    RebuildOutcome rebuildMappingOnMiss( String wsId, String toolName, HttpHeaders headers, String sessionId, AccessContext access) {
        return catalog.rebuildMappingOnMiss(wsId, toolName, headers, sessionId, access);
    }

    void logMappingRefresh(String wsId, String toolName, boolean rebuilt, String outcome, long startedMs, MappingRefresh refresh) {
        catalog.logMappingRefresh(wsId, toolName, rebuilt, outcome, startedMs, refresh);
    }

    ResponseEntity<String> cpToolErrorResponse(String body, String code) {
        return dispatch.cpToolErrorResponse(body, code);
    }

    TeamTaskToolArguments extractTeamTaskArguments(String body, String toolName) {
        return dispatch.extractTeamTaskArguments(body, toolName);
    }

    static String optionalText(JsonNode args, String key, String toolName) {
        return McpProxyArgs.optionalText(args, key, toolName);
    }

    static Long requiredRevision(JsonNode args, String toolName) {
        return McpProxyArgs.requiredRevision(args, toolName);
    }

    static List<String> optionalStringList(JsonNode args, String key, String toolName) {
        return McpProxyArgs.optionalStringList(args, key, toolName);
    }

    String extractCredentialIdArgument(String body) {
        return dispatch.extractCredentialIdArgument(body);
    }

    String cpGitToolErrorResult(String requestBody, String code, String reason) {
        return dispatch.cpGitToolErrorResult(requestBody, code, reason);
    }

    static Map<String, Object> gitStatusOutput( RuntimeCheckpointClient.GitStatusResult result) {
        return McpProxyArgs.gitStatusOutput(result);
    }

    static Map<String, Object> gitDiffOutput(RuntimeCheckpointClient.GitDiffResult result) {
        return McpProxyArgs.gitDiffOutput(result);
    }

    static Map<String, Object> gitLogOutput(RuntimeCheckpointClient.GitLogResult result) {
        return McpProxyArgs.gitLogOutput(result);
    }

    GitToolArguments extractGitToolArguments(String body, String toolName) {
        return dispatch.extractGitToolArguments(body, toolName);
    }

    static List<String> extractGitPaths(JsonNode arguments) {
        return McpProxyArgs.extractGitPaths(arguments);
    }

    static int extractGitLimit(JsonNode arguments) {
        return McpProxyArgs.extractGitLimit(arguments);
    }

    static String extractGitRange(JsonNode arguments) {
        return McpProxyArgs.extractGitRange(arguments);
    }

    static CpApiException gitInvalidArguments(String detail, Throwable cause) {
        return McpProxyArgs.gitInvalidArguments(detail, cause);
    }

    String extractSkillArgument(String body) {
        return dispatch.extractSkillArgument(body);
    }

    static CpApiException invalidSkillArgument() {
        return McpProxyArgs.invalidSkillArgument();
    }

    String cpSkillReadErrorResult(String requestBody, CpApiException failure) {
        return dispatch.cpSkillReadErrorResult(requestBody, failure);
    }

    String cpToolResult(String requestBody, Map<String, Object> output, String errorCode) {
        return McpProxyArgs.cpToolResult(objectMapper, requestBody, output, errorCode);
    }

    static String cpToolResult(ObjectMapper mapper, String requestBody, Map<String, Object> output, String errorCode) {
        return McpProxyArgs.cpToolResult(mapper, requestBody, output, errorCode);
    }

    ResponseEntity<String> mcpJsonResponse(String body) {
        return dispatch.mcpJsonResponse(body);
    }

    String jsonRpcEnvelope(int status, String requestBody, String upstreamBody) {
        return protocol.jsonRpcEnvelope(status, requestBody, upstreamBody);
    }

    static String idOrDash(String value) {
        return McpProxySupport.idOrDash(value);
    }

    boolean forwardEnvExplicit() {
        return support.forwardEnvExplicit();
    }

    public ForwardWait forwardWaitFor(ToolTimeoutPolicy.ToolWaits waits, Long perCallSeconds) {
        return support.forwardWaitFor(waits, perCallSeconds, forwardTimeoutS());
    }

    Long resolveConfigOutputLimit(String wsId, String userId) {
        return support.resolveConfigOutputLimit(wsId, userId);
    }

    JobTimeoutConfig resolveJobTimeoutConfig(String wsId, String userId) {
        return support.resolveJobTimeoutConfig(wsId, userId);
    }

    long parseJobTimeoutSeconds(String raw, long fallback, String key) {
        return support.parseJobTimeoutSeconds(raw, fallback, key);
    }

    String jobTimeoutOrigin(String key, UUID userId, UUID ws) {
        return support.jobTimeoutOrigin(key, userId, ws);
    }

    static long computeJobTimeoutValue(Long paramSecs, long defaultSecs, long maxSecs) {
        return McpProxySupport.computeJobTimeoutValue(paramSecs, defaultSecs, maxSecs);
    }

    Long extractJobTimeoutParam(String body) {
        return support.extractJobTimeoutParam(body);
    }

    String writeJobTimeoutArgument(String payload, long value) {
        return support.writeJobTimeoutArgument(payload, value);
    }

    static UUID uuidOrNull(String value) {
        return McpProxySupport.uuidOrNull(value);
    }

    String unwrapSseToJson(String body) {
        return protocol.unwrapSseToJson(body);
    }

    static void copyOutboundPolicyHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        McpProxyProtocol.copyOutboundPolicyHeaders(headers, builder);
    }

    ResponseEntity<String> forwardToRuntime( String wsId, String serverId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return transport.forwardToRuntime(wsId, serverId, body, headers, sessionId, access);
    }

    ResponseEntity<String> forwardToRuntime( String wsId, String serverId, String body, HttpHeaders headers, String sessionId, AccessContext access, ForwardWait forwardWait) {
        return transport.forwardToRuntime(wsId, serverId, body, headers, sessionId, access, forwardWait);
    }

    ResponseEntity<String> forwardToRuntime( String wsId, String serverId, String body, HttpHeaders headers, String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary) {
        return transport.forwardToRuntime(wsId, serverId, body, headers, sessionId, access, forwardWait, policySummary);
    }

    void recordJobState(McpDispatch dispatch, String wsId, HttpHeaders headers, String sessionId, AccessContext access, String requestBody, String responseBody) {
        transport.recordJobState(dispatch, wsId, headers, sessionId, access, requestBody, responseBody);
    }

    static boolean isUserDirectMutation(HttpHeaders headers, AccessContext access) {
        return McpProxyApproval.isUserDirectMutation(headers, access);
    }

    static boolean hasAgentExecutionContext(HttpHeaders headers) {
        return McpProxyApproval.hasAgentExecutionContext(headers);
    }

    static boolean isWorkspaceUserMutationTool(String toolName) {
        return McpProxyApproval.isWorkspaceUserMutationTool(toolName);
    }

    ResponseEntity<String> approvalRequired( String wsId, String sessionId, String toolName, String body, HttpHeaders headers, AccessContext access) {
        return approval.approvalRequired(wsId, sessionId, toolName, body, headers, access);
    }

    ResponseEntity<String> approvalRequiredFrame(String body, String toolName, String runId, ChatApproval row) {
        return approval.approvalRequiredFrame(body, toolName, runId, row);
    }

    ResponseEntity<String> approvalRejectedFrame(String body, String toolName, ChatApproval row) {
        return approval.approvalRejectedFrame(body, toolName, row);
    }

    McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return attempt.startMcpDispatch(body, headers, sessionId, access);
    }

    McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access, LineageInvocationService.Reservation lineageReservation) {
        return attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
    }

    void finishMcpDispatchAttempt(McpDispatch dispatch, int httpStatus, String errorCode, String responseBody) {
        attempt.finishMcpDispatchAttempt(dispatch, httpStatus, errorCode, responseBody);
    }

    McpResult parseMcpResult(String responseBody) {
        return attempt.parseMcpResult(responseBody);
    }

    void attachPolicySummary(McpDispatch dispatch, String policySummary) {
        attempt.attachPolicySummary(dispatch, policySummary);
    }

    String safePreview(String body) {
        return support.safePreview(body);
    }

    static String toolArgumentsPreview(String body, ObjectMapper mapper) {
        return McpProxySupport.toolArgumentsPreview(body, mapper);
    }

    static JsonNode readToolArguments(String body, ObjectMapper mapper) {
        return McpProxySupport.readToolArguments(body, mapper);
    }

    String canonicalToolCallId(String raw, String body) {
        return support.canonicalToolCallId(raw, body);
    }

    String canonicalToolCallIdFromHeader(HttpHeaders headers) {
        return support.canonicalToolCallIdFromHeader(headers);
    }

    String canonicalToolCallId(HttpHeaders headers, String body) {
        return support.canonicalToolCallId(headers, body);
    }

    void copyDomainCorrelationHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        protocol.copyDomainCorrelationHeaders(headers, builder);
    }

    UUID startAgentDispatchAttempt(UUID invocationId, String requestId) {
        return attempt.startAgentDispatchAttempt(invocationId, requestId);
    }

    void settleRejectedLineageInvocation(UUID invocationId) {
        attempt.settleRejectedLineageInvocation(invocationId);
    }

    long nextGeneration(String wsId) {
        return catalog.nextGeneration(wsId);
    }

    long currentGeneration(String wsId) {
        return transport.currentGeneration(wsId);
    }

    String aliasDetail(String serverId, String backendName, long generation) {
        return transport.aliasDetail(serverId, backendName, generation);
    }

    Optional<McpProxyCatalogService.RemoteServerView> remoteServer(String wsId, String serverId) {
        return catalog.remoteServer(wsId, serverId);
    }

    List<String> mcpGatewayResources(String wsId, String serverId) {
        return catalog.mcpGatewayResources(wsId, serverId);
    }

    List<Map<String, Object>> filterToolsByMcpGrants( String wsId, List<Map<String, Object>> tools, Map<String, String> mapping, String sessionId, AccessContext access) {
        return catalog.filterToolsByMcpGrants(wsId, tools, mapping, sessionId, access);
    }

    static String stickyIssuedName(String serverId, String backendName, boolean bareFree) {
        return McpProxyCatalog.stickyIssuedName(serverId, backendName, bareFree);
    }

    static String backendFromIssued(String issuedName) {
        return McpProxyCatalog.backendFromIssued(issuedName);
    }

    ResponseEntity<String> forwardRemoteToRuntime( String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return transport.forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access);
    }

    RemoteToolFetch fetchRemoteTools( String wsId, McpProxyCatalogService.RemoteServerView server, String sessionId, AccessContext access) {
        return transport.fetchRemoteTools(wsId, server, sessionId, access);
    }

    String normalizeRuntimeBody(String body, String protocolVersion) {
        return protocol.normalizeRuntimeBody(body, protocolVersion, buildVersionOf());
    }

    JsonNode readJsonRpcId(String body) {
        return protocol.readJsonRpcId(body);
    }

    static JsonNode readJsonRpcId(ObjectMapper mapper, String body) {
        return McpProxyProtocol.readJsonRpcId(mapper, body);
    }

    AuthorizationResult authorize(HttpHeaders headers, String body) {
        return auth.authorize(headers, body);
    }

    boolean isInternalService(Authentication authentication) {
        return auth.isInternalService(authentication);
    }

    String headerValue(HttpHeaders headers, String name) {
        return auth.headerValue(headers, name);
    }

    String bodyValue(String body, String field) {
        return auth.bodyValue(body, field);
    }

    String firstNonBlank(String... values) {
        return auth.firstNonBlank(values);
    }

    boolean conflicts(String first, String second) {
        return auth.conflicts(first, second);
    }

    List<Map<String, Object>> extractToolsFromResponse(String responseBody) {
        return catalog.extractToolsFromResponse(responseBody);
    }

    String extractJsonPayload(String body) {
        return auth.extractJsonPayload(body);
    }

    String extractProtocolVersion(String body) {
        return protocol.extractProtocolVersion(body);
    }

    String negotiatedProtocolVersion(String responseBody) {
        return protocol.negotiatedProtocolVersion(responseBody);
    }

    String extractBearerToken(HttpHeaders headers) {
        return auth.extractBearerToken(headers);
    }

    ResponseEntity<String> problem(HttpStatus status, String code, String detail) {
        return support.problem(status, code, detail);
    }

    ResponseEntity<String> dependencyProblem(DependencyFailure failure) {
        return support.dependencyProblem(failure);
    }

    ResponseEntity<String> problem( HttpStatus status, String code, String detail, Map<String, Object> extra) {
        return support.problem(status, code, detail, extra);
    }
}
