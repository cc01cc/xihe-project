package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RemoteServerFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RemoteToolFetch;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TOOLS_LIST_PROBE_BODY;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.STATELESS_PROTOCOL_VERSION;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.REMOTE_SCOPE;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.JOB_TOOLS;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.status.BuildVersion;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.ForwardWait;

public class McpProxyTransport {
    private static final Logger logger = LoggerFactory.getLogger(McpProxyTransport.class);
    private final HttpClient httpClient;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final McpProxyCatalogService catalogService;
    private final JobStateService jobStateService;
    private final BuildVersion buildVersion;
    private final McpProxyProtocol protocol;
    private final McpProxySupport support;
    private final McpProxyAuth auth;
    private McpProxyAttempt attempt;
    private McpProxyCatalog catalog;
    private McpProxyDispatch dispatch;
    private final McpProxyController host;
    public McpProxyTransport(
            HttpClient httpClient,
            AuditLogger audit,
            ObjectMapper objectMapper,
            McpProxyCatalogService catalogService,
            JobStateService jobStateService,
            BuildVersion buildVersion,
            McpProxySupport support,
            McpProxyAuth auth,
            McpProxyController host) {
        this.httpClient = httpClient;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.catalogService = catalogService;
        this.jobStateService = jobStateService;
        this.buildVersion = buildVersion;
        this.protocol = new McpProxyProtocol(objectMapper);
        this.support = support;
        this.auth = auth;
        this.host = host;
    }
    public JsonNode readJsonRpcId(String body) {
        return protocol.readJsonRpcId(body);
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
    public ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access, (ForwardWait) null, null);
    }
    public ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access, forwardWait, null);
    }
    public ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access,
                forwardWait, policySummary, null);
    }
    public ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        long waitSeconds = forwardWait == null
                ? host.forwardTimeoutS()
                : (forwardWait.seconds() > 0 ? forwardWait.seconds() : host.forwardTimeoutS());
        long startedMs = System.currentTimeMillis();
        McpDispatch dispatch = null;
        try {
            if (serverId != null) {
                Optional<McpProxyCatalogService.RemoteServerView> remote = catalog.remoteServer(wsId, serverId);
                if (remote.isPresent()) {
                    return forwardRemoteToRuntime(
                            wsId, remote.get(), body, headers, sessionId, access,
                            forwardWait, policySummary, lineageReservation);
                }
                if (catalogService.findEnabledStdioServer(wsId, serverId).isEmpty()) {
                    audit.record(sessionId, auth.extractMethod(body), "server_not_registered",
                            "stdio server is absent or disabled");
                    return support.problem(HttpStatus.BAD_REQUEST, "MCP_SERVER_NOT_REGISTERED",
                            "MCP server is not registered or enabled in this workspace");
                }
            }
            dispatch = attempt.startMcpDispatch(
                    body, headers, sessionId, access, lineageReservation, serverId == null);
            attempt.attachPolicySummary(dispatch, policySummary);
            String path;
            if (serverId == null) {
                path = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
            } else {
                path = "/internal/v1/runtime/workspaces/" + wsId + "/mcp/stdio/" + serverId;
            }
            String outboundBody = McpProxyToolNames.rewriteStdioToolName(
                    objectMapper, catalogService.findEnabledStdioServer(wsId, serverId).orElse(null), body);
            var requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(host.runtimeBaseUrl() + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", STATELESS_PROTOCOL_VERSION);
            com.cc01cc.p.xihe.cp.runtime.RuntimeInboundAuth.apply(
                    requestBuilder, host.runtimeInboundToken());
            requestBuilder.header("X-Workspace-Id", wsId);
            if (!attempt.attachRunLease(headers, requestBuilder)) {
                return support.problem(HttpStatus.FORBIDDEN, "RUN_LEASE_REQUIRED", "run Lease required");
            }
            String rootGrants = attempt.rootGrantsHeaderForCall(headers, outboundBody);
            if (rootGrants != null) {
                requestBuilder.header("X-XH-Root-Grants", rootGrants);
            }
            String workingRoot = attempt.workingRootHeader(headers);
            if (workingRoot != null) {
                requestBuilder.header("X-XH-Working-Root-Id", workingRoot);
            }
            protocol.copyDomainCorrelationHeaders(headers, requestBuilder);
            McpProxyProtocol.copyOutboundPolicyHeaders(headers, requestBuilder);
            String outboundToolCallId = dispatch == null ? null : dispatch.toolCallId();
            if (outboundToolCallId == null) {
                outboundToolCallId = support.canonicalToolCallId(headers, body);
            }
            if (outboundToolCallId != null) {
                requestBuilder.setHeader("X-Tool-Call-Id", outboundToolCallId);
            }
            if (dispatch != null && dispatch.invocationId() != null) {
                requestBuilder.setHeader("X-Mcp-Invocation-Id", dispatch.invocationId().toString());
            }
            String jobId = headers.getFirst("X-Job-Id");
            if (jobId != null && !jobId.isBlank()) {
                requestBuilder.setHeader("X-Job-Id", jobId);
            }
            String requestMethod = auth.extractMethod(body);
            if (requestMethod != null && !requestMethod.isEmpty()) {
                requestBuilder.header("Mcp-Method", requestMethod);
            }
            if ("tools/call".equals(requestMethod)) {
                String toolName = auth.extractToolName(outboundBody);
                if (toolName != null && !toolName.isEmpty()) {
                    requestBuilder.header("Mcp-Name", toolName);
                }
            }
            HttpRequest forwardRequest = requestBuilder
                .POST(HttpRequest.BodyPublishers.ofString(protocol.normalizeRuntimeBody(
                        outboundBody, STATELESS_PROTOCOL_VERSION, buildVersion.versionOrUnknown())))
                .timeout(Duration.ofSeconds(waitSeconds > 0 ? waitSeconds : 30))
                .build();
            HttpResponse<String> response = httpClient.send(forwardRequest, HttpResponse.BodyHandlers.ofString());
            String responseBody = protocol.unwrapSseToJson(response.body());
            boolean unwrapped = responseBody != response.body();
            attempt.finishMcpDispatchAttempt(dispatch, response.statusCode(), null, responseBody);
            recordJobState(dispatch, wsId, headers, sessionId, access, body, responseBody);
            audit.record(sessionId, auth.extractMethod(body), "allow", responseBody);
            HttpHeaders responseHeaders = new HttpHeaders();
            String contentType = unwrapped
                    ? MediaType.APPLICATION_JSON_VALUE
                    : response.headers().firstValue("content-type").orElse(MediaType.APPLICATION_JSON_VALUE);
            responseHeaders.set("Content-Type", contentType);
            String negotiatedVersion = protocol.negotiatedProtocolVersion(responseBody);
            responseHeaders.set("MCP-Protocol-Version",
                    negotiatedVersion != null ? negotiatedVersion : STATELESS_PROTOCOL_VERSION);
            if (forwardWait != null) {
                logger.info(
                        "[LIFECYCLE] service=cp event=tool_forward_result tool={} toolCallId={} runId={}"
                                + " outcome={} status={} durationMs={} origin={}",
                        support.idOrDash(forwardWait.toolName()), support.idOrDash(forwardWait.toolCallId()),
                        support.idOrDash(forwardWait.runId()),
                        response.statusCode() >= 400 ? "error" : "ok", response.statusCode(),
                        System.currentTimeMillis() - startedMs,
                        response.statusCode() >= 400 ? "downstream" : "-");
            }
            return new ResponseEntity<>(responseBody, responseHeaders, HttpStatus.valueOf(response.statusCode()));
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            attempt.finishMcpDispatchAttempt(dispatch, 502, "MCP_FORWARD_UNKNOWN", null);
            DependencyFailure failure = support.classifyTransportFailure("runtime", e);
            if (forwardWait != null) {
                boolean timeout = "timeout".equals(failure.reason());
                logger.error(
                        "[LIFECYCLE] service=cp event={} layer=cp_forward tool={} toolCallId={} runId={}"
                                + " effectiveSeconds={} source={} valueOrigin={} overriddenValue={} origin={} error={}",
                        timeout ? "tool_forward_timeout" : "tool_forward_failed",
                        support.idOrDash(forwardWait.toolName()), support.idOrDash(forwardWait.toolCallId()),
                        support.idOrDash(forwardWait.runId()), forwardWait.seconds(), forwardWait.source(),
                        forwardWait.valueOrigin(),
                        forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                        timeout ? "self" : "unknown", e.getMessage());
            }
            logger.error("MCP forward failed: wsId={} serverId={} method={} reason={}",
                    wsId, serverId, auth.extractMethod(body), failure.reason(), e);
            audit.record(sessionId, auth.extractMethod(body), "error", failure.reason());
            return support.dependencyProblem(failure);
        }
    }
    public void recordJobState(McpDispatch dispatch, String wsId, HttpHeaders headers,
                                String sessionId, AccessContext access, String requestBody,
                                String responseBody) {
        if (responseBody == null) {
            return;
        }
        String toolName = auth.extractToolName(requestBody);
        if (toolName == null || !JOB_TOOLS.contains(toolName)) {
            return;
        }
        String runId = headers == null ? null : headers.getFirst("X-Chat-Run-Id");
        String toolCallId = dispatch == null ? support.canonicalToolCallId(headers, requestBody)
                : dispatch.toolCallId();
        jobStateService.applyToolResult(
                new JobStateService.ToolJobProvenance(wsId,
                        access == null ? null : access.userId(),
                        sessionId, runId, toolCallId),
                toolName, responseBody);
    }
    public long currentGeneration(String wsId) {
        AtomicLong generation = host.toolGenerations().get(wsId);
        return generation == null ? 0L : generation.get();
    }
    public String aliasDetail(String serverId, String backendName, long generation) {
        return "serverId=" + serverId + " backendName=" + backendName + " generation=" + generation;
    }
    public ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        return forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access, (ForwardWait) null, null);
    }
    public ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary) {
        return forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access,
                forwardWait, policySummary, null);
    }
    public ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        long waitSeconds = forwardWait == null
                ? host.forwardTimeoutS()
                : (forwardWait.seconds() > 0 ? forwardWait.seconds() : host.forwardTimeoutS());
        long startedMs = System.currentTimeMillis();
        String method = auth.extractMethod(body);
        McpDispatch dispatch = attempt.startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attempt.attachPolicySummary(dispatch, policySummary);
        try {
            ObjectNode request = objectMapper.createObjectNode();
            request.put("endpoint", server.endpoint());
            request.put("userId", access.userId());
            request.put("scope", REMOTE_SCOPE);
            request.put("authMode", server.authMode() == null ? "oauth" : server.authMode());
            if ("tools/list".equals(method)) {
                request.put("tool", "");
                request.set("arguments", objectMapper.createObjectNode());
                request.put("listTools", true);
            } else if ("tools/call".equals(method)) {
                String issued = auth.extractToolName(body);
                if (issued == null || issued.isEmpty()) {
                    return support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Tool name is required");
                }
                String backend = catalogService.findAliasByIssuedName(wsId, issued)
                        .map(McpProxyCatalogService.ToolAliasView::backendName)
                        .orElseGet(() -> McpProxyProtocol.backendFromIssued(issued));
                JsonNode params;
                try {
                    params = objectMapper.readTree(body).path("params");
                } catch (Exception parseError) {
                    return support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid tools/call body");
                }
                JsonNode args = params.path("arguments");
                request.put("tool", backend);
                request.set("arguments",
                        args.isMissingNode() || args.isNull() ? objectMapper.createObjectNode() : args);
                request.put("listTools", false);
            } else {
                return support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Remote MCP servers support tools/list and tools/call only");
            }
            String target = host.runtimeBaseUrl() + "/internal/v1/runtime/remote-mcp/"
                    + wsId + "/" + server.id() + "/call";
            HttpRequest.Builder forwardBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(target))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("X-Workspace-Id", wsId);
            com.cc01cc.p.xihe.cp.runtime.RuntimeInboundAuth.apply(
                    forwardBuilder, host.runtimeInboundToken());
            if (!attempt.attachRunLease(headers, forwardBuilder)) {
                return support.problem(HttpStatus.FORBIDDEN, "RUN_LEASE_REQUIRED", "run Lease required");
            }
            String rootGrants = attempt.rootGrantsHeaderForCall(headers, body);
            if (rootGrants != null) {
                forwardBuilder.header("X-XH-Root-Grants", rootGrants);
            }
            String workingRoot = attempt.workingRootHeader(headers);
            if (workingRoot != null) {
                forwardBuilder.header("X-XH-Working-Root-Id", workingRoot);
            }
            protocol.copyDomainCorrelationHeaders(headers, forwardBuilder);
            protocol.copyOutboundPolicyHeaders(headers, forwardBuilder);
            String remoteToolCallId = dispatch != null ? dispatch.toolCallId()
                    : support.canonicalToolCallId(headers, body);
            if (remoteToolCallId != null) {
                forwardBuilder.setHeader("X-Tool-Call-Id", remoteToolCallId);
            }
            if (dispatch != null && dispatch.invocationId() != null) {
                forwardBuilder.setHeader("X-Mcp-Invocation-Id", dispatch.invocationId().toString());
            }
            String remoteJobId = headers.getFirst("X-Job-Id");
            if (remoteJobId != null && !remoteJobId.isBlank()) {
                forwardBuilder.setHeader("X-Job-Id", remoteJobId);
            }
            HttpRequest forwardRequest = forwardBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(request)))
                    .timeout(Duration.ofSeconds(waitSeconds > 0 ? waitSeconds : 30))
                    .build();
            HttpResponse<String> response = httpClient.send(forwardRequest, HttpResponse.BodyHandlers.ofString());
            String agentBody = protocol.jsonRpcEnvelope(response.statusCode(), body, response.body());
            attempt.finishMcpDispatchAttempt(dispatch, response.statusCode(), null, agentBody);
            HttpHeaders responseHeaders = new HttpHeaders();
            responseHeaders.set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            audit.record(sessionId, method, "allow",
                    aliasDetail(server.id(), request.path("tool").asText(""), currentGeneration(wsId)));
            if (forwardWait != null) {
                logger.info(
                        "[LIFECYCLE] service=cp event=tool_forward_result tool={} toolCallId={} runId={}"
                                + " outcome={} status={} durationMs={} origin={}",
                        support.idOrDash(forwardWait.toolName()), support.idOrDash(forwardWait.toolCallId()),
                        support.idOrDash(forwardWait.runId()),
                        response.statusCode() >= 400 ? "error" : "ok", response.statusCode(),
                        System.currentTimeMillis() - startedMs,
                        response.statusCode() >= 400 ? "downstream" : "-");
            }
            return new ResponseEntity<>(agentBody, responseHeaders,
                    HttpStatus.valueOf(response.statusCode()));
        } catch (Exception e) {
            attempt.finishMcpDispatchAttempt(dispatch, 502, "REMOTE_MCP_UNKNOWN", null);
            if (forwardWait != null) {
                boolean timeout = e instanceof java.net.http.HttpTimeoutException;
                logger.error(
                        "[LIFECYCLE] service=cp event={} layer=cp_forward tool={} toolCallId={} runId={}"
                                + " effectiveSeconds={} source={} valueOrigin={} overriddenValue={} origin={} error={}",
                        timeout ? "tool_forward_timeout" : "tool_forward_failed",
                        support.idOrDash(forwardWait.toolName()), support.idOrDash(forwardWait.toolCallId()),
                        support.idOrDash(forwardWait.runId()), forwardWait.seconds(), forwardWait.source(),
                        forwardWait.valueOrigin(),
                        forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                        timeout ? "self" : "unknown", e.getMessage());
            }
            logger.error("Remote MCP forward failed: wsId={} server={} method={}",
                    wsId, server.id(), method, e);
            audit.record(sessionId, method, "error", e.getMessage());
            return support.problem(HttpStatus.BAD_GATEWAY, "REMOTE_MCP_UNAVAILABLE", "Remote MCP request failed");
        }
    }
    public RemoteToolFetch fetchRemoteTools(
            String wsId, McpProxyCatalogService.RemoteServerView server, String sessionId, AccessContext access) {
        ResponseEntity<String> resp = forwardRemoteToRuntime(
                wsId, server, TOOLS_LIST_PROBE_BODY, new HttpHeaders(), sessionId, access);
        if (resp == null || !resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
            int status = resp == null ? 0 : resp.getStatusCode().value();
            logger.warn("Remote tools/list failed: wsId={} server={} status={}",
                    wsId, server.id(), resp == null ? "null" : resp.getStatusCode());
            if (resp == null) {
                DependencyFailure failure = support.dependencyFailure("runtime", "unreachable", true);
                return new RemoteToolFetch(Collections.emptyList(), failure,
                        new RemoteServerFailure(failure.reason(), null, failure.retryable()));
            }
            String reason = support.reasonFromRuntimeCode(support.runtimeProblemCode(resp.getBody()));
            if (reason != null) {
                Integer upstreamStatus = support.runtimeProblemUpstreamStatus(resp.getBody(), status);
                boolean retryable = support.retryableForReason(reason, upstreamStatus);
                DependencyFailure failure = support.dependencyFailure("runtime", reason, retryable, upstreamStatus);
                return new RemoteToolFetch(Collections.emptyList(), failure,
                        new RemoteServerFailure(reason, upstreamStatus, retryable));
            }
            DependencyFailure classified = support.classifyUpstreamStatus("runtime", status);
            return new RemoteToolFetch(Collections.emptyList(), classified,
                    new RemoteServerFailure(classified.reason(), status, classified.retryable()));
        }
        try {
            JsonNode root = objectMapper.readTree(resp.getBody());
            JsonNode tools = root.has("tools") ? root.get("tools") : root.path("result").path("tools");
            if (tools != null && tools.isArray()) {
                return new RemoteToolFetch(objectMapper.convertValue(tools, List.class), null, null);
            }
        } catch (Exception e) {
            logger.warn("Remote tools/list parse failed: wsId={} server={}: {}",
                    wsId, server.id(), e.getMessage());
            DependencyFailure failure = support.dependencyFailure("runtime", "upstream_error", true);
            return new RemoteToolFetch(Collections.emptyList(), failure,
                    new RemoteServerFailure(failure.reason(), null, failure.retryable()));
        }
        DependencyFailure failure = support.dependencyFailure("runtime", "upstream_error", true);
        return new RemoteToolFetch(Collections.emptyList(), failure,
                new RemoteServerFailure(failure.reason(), null, failure.retryable()));
    }
}
