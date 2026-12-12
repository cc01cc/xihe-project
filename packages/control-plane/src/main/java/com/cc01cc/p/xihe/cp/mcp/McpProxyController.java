package com.cc01cc.p.xihe.cp.mcp;

import org.slf4j.Logger;
import org.springframework.security.access.prepost.PreAuthorize;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.status.BuildVersion;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.AuthorizationResult;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAuth;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyInvoke;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyApproval;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyCatalog;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAttempt;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTransport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.GitToolArguments;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.TeamTaskToolArguments;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@RestController
public class McpProxyController extends McpProxyControllerRules {
    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);
    private final McpToolTimeoutService toolTimeoutService;
    private final com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter;
    private static final Set<String> USER_WORKSPACE_FILE_TOOLS = Set.of(
            "list_directory", "read_file", "read_file_range", "get_file_info", "write_file",
            "delete_file", "move_file", "copy_file", "mkdir");
    private static final List<String> OUTBOUND_POLICY_HEADERS = List.of(
            "X-Xihe-Tool-Timeout-S", "X-Xihe-Tool-Timeout-Origin", "X-Xihe-Tool-Output-Limit",
            "X-Xihe-Web-Fetch-Allowed-Hosts");
    private final HttpClient httpClient;
    @org.springframework.beans.factory.annotation.Value("${xihe.mcp.forward-timeout-s:30}")
    private long forwardTimeoutSeconds;
    private final RequestRewriter rewriter;
    private final PolicyEngine policy;
    private final AuditLogger audit;
    private final ApprovalService approvalService;
    private final ObjectMapper objectMapper;
    private final SseEmitterManager sse;
    private final McpProxyCatalogService catalogService;
    private final ConfigService configService;
    private final ToolTimeoutPolicy toolTimeoutPolicy;
    private final org.springframework.core.env.Environment environment;
    private final Map<String, AtomicLong> toolGenerations = new ConcurrentHashMap<>();
    private final Map<String, Object> refreshMonitors = new ConcurrentHashMap<>();
    @Value("${cp.mcp.runtime-url:http://localhost:12633}")
    private String runtimeBaseUrl;
    private com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy outboundUrlPolicy;
    @Value("${cp.runtime-inbound-token:}")
    private String runtimeInboundToken;
    private final WorkspaceService workspaceService;
    private final SessionService sessionService;
    private final com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService;
    private final JobStateService jobStateService;
    private final AgentSpawnExecutionService agentSpawnExecutionService;
    private final com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService;
    private final McpInvocationService mcpInvocationService;
    private final LineageInvocationService lineageInvocationService;
    private final CredentialLeaseService credentialLeaseService;
    private final com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService;
    private final RuntimeCheckpointClient runtimeCheckpointClient;
    private final com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService;
    private final com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService scratchpadService;
    private final BuildVersion buildVersion;
    public McpProxyController(
            RequestRewriter rewriter,
            PolicyEngine policy,
            AuditLogger audit,
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            SseEmitterManager sse,
            McpProxyCatalogService catalogService,
            WorkspaceService workspaceService,
            SessionService sessionService,
            JobStateService jobStateService,
            ConfigService configService,
            ToolTimeoutPolicy toolTimeoutPolicy,
            org.springframework.core.env.Environment environment,
            AgentSpawnExecutionService agentSpawnExecutionService,
            McpInvocationService mcpInvocationService,
            LineageInvocationService lineageInvocationService,
            McpToolTimeoutService toolTimeoutService,
            CredentialLeaseService credentialLeaseService,
            com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService,
            BuildVersion buildVersion,
            com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService,
            com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService,
            RuntimeCheckpointClient runtimeCheckpointClient,
            com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService,
            com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService scratchpadService,
            com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter) {
        this(rewriter, policy, audit, approvalService, objectMapper, sse, catalogService,
                workspaceService, sessionService, jobStateService, configService, toolTimeoutPolicy,
                environment, agentSpawnExecutionService, mcpInvocationService, lineageInvocationService,
                McpBudgetChargeService.noOp(), toolTimeoutService, credentialLeaseService,
                skillReadService, buildVersion, delegationBudgetService, chatRunStatusReadService,
                runtimeCheckpointClient, teamTaskService, scratchpadService, pluginToolCatalogFilter);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public McpProxyController(
            RequestRewriter rewriter,
            PolicyEngine policy,
            AuditLogger audit,
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            SseEmitterManager sse,
            McpProxyCatalogService catalogService,
            WorkspaceService workspaceService,
            SessionService sessionService,
            JobStateService jobStateService,
            ConfigService configService,
            ToolTimeoutPolicy toolTimeoutPolicy,
            org.springframework.core.env.Environment environment,
            AgentSpawnExecutionService agentSpawnExecutionService,
            McpInvocationService mcpInvocationService,
            LineageInvocationService lineageInvocationService,
            McpBudgetChargeService mcpBudgetChargeService,
            McpToolTimeoutService toolTimeoutService,
            CredentialLeaseService credentialLeaseService,
            com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService,
            BuildVersion buildVersion,
            com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService,
            com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService,
            RuntimeCheckpointClient runtimeCheckpointClient,
            com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService,
            com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService scratchpadService,
            com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter) {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .proxy(java.net.ProxySelector.of(null))
                .build();
        this.rewriter = rewriter;
        this.policy = policy;
        this.audit = audit;
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
        this.sse = sse;
        this.catalogService = catalogService;
        this.workspaceService = workspaceService;
        this.sessionService = sessionService;
        this.chatRunStatusReadService = chatRunStatusReadService;
        this.jobStateService = jobStateService;
        this.configService = configService;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
        this.environment = environment;
        this.agentSpawnExecutionService = agentSpawnExecutionService;
        this.mcpInvocationService = mcpInvocationService;
        this.lineageInvocationService = lineageInvocationService;
        this.toolTimeoutService = toolTimeoutService;
        this.credentialLeaseService = credentialLeaseService;
        this.skillReadService = skillReadService;
        this.buildVersion = buildVersion;
        this.delegationBudgetService = delegationBudgetService;
        this.runtimeCheckpointClient = runtimeCheckpointClient;
        this.teamTaskService = teamTaskService;
        this.scratchpadService = scratchpadService;
        this.pluginToolCatalogFilter = pluginToolCatalogFilter;
        this.support = new McpProxySupport(objectMapper, configService, toolTimeoutPolicy, environment);
        this.protocol = new McpProxyProtocol(objectMapper);
        this.auth = new McpProxyAuth(objectMapper, workspaceService, sessionService, this.support);
        this.invoke = new McpProxyInvoke(
                toolTimeoutService,
                rewriter,
                policy,
                audit,
                approvalService,
                objectMapper,
                sse,
                toolTimeoutPolicy,
                agentSpawnExecutionService,
                delegationBudgetService,
                mcpInvocationService,
                lineageInvocationService,
                mcpBudgetChargeService,
                this.support, this.auth, this);
        this.invoke.wireResponder(chatRunStatusReadService);
        this.approval = new McpProxyApproval(policy, approvalService, objectMapper, sse, this.support);
        this.dispatch = new McpProxyDispatch(
                audit,
                objectMapper,
                chatRunStatusReadService,
                agentSpawnExecutionService,
                credentialLeaseService,
                skillReadService,
                runtimeCheckpointClient,
                teamTaskService,
                scratchpadService,
                this.support);
        this.catalog = new McpProxyCatalog(toolTimeoutService, pluginToolCatalogFilter, policy, audit, objectMapper, catalogService, this.support, this.auth, this);
        this.attempt = new McpProxyAttempt(objectMapper, mcpInvocationService, lineageInvocationService, this.support, this.auth);
        this.transport = new McpProxyTransport(httpClient, audit, objectMapper, catalogService, jobStateService, buildVersion, this.support, this.auth, this);
        bind(this.support, this.auth, this.protocol, this.catalog, this.invoke, this.dispatch,
                this.attempt, this.transport, this.approval, audit, policy, objectMapper,
                catalogService, toolTimeoutService, toolTimeoutPolicy, agentSpawnExecutionService,
                mcpInvocationService, lineageInvocationService, environment);
        wireSegments();
    }
    private void wireSegments() {
        transport.wire(attempt);
        transport.wire(catalog);
        transport.wire(dispatch);
        catalog.wire(transport);
        attempt.wire(dispatch);
        dispatch.wire(transport);
        dispatch.wire(attempt);
        approval.wire(transport);
        invoke.wire(transport);
        invoke.wire(attempt);
        invoke.wire(catalog);
        invoke.wire(dispatch);
        invoke.wire(approval);
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCredentialTokenSubstitutionService(CredentialTokenSubstitutionService service) {
        if (invoke != null) {
            invoke.wireCredentialTokenSubstitution(service);
        }
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSessionToolGrantGate(SessionToolGrantGate gate) {
        if (gate == null) {
            return;
        }
        if (catalog != null) {
            catalog.wire(gate);
        }
        if (dispatch != null) {
            dispatch.wire(gate);
        }
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setToolRuntimeSettings(com.cc01cc.p.xihe.cp.mcp.ToolRuntimeSettings settings) {
        if (settings == null) {
            return;
        }
        if (catalog != null) {
            catalog.wire(settings);
        }
        if (dispatch != null) {
            dispatch.wire(settings);
        }
    }
    @Override
    protected String buildVersionOf() {
        return buildVersion == null ? "unknown" : buildVersion.versionOrUnknown();
    }
    @Override
    public long forwardTimeoutS() {
        return forwardTimeoutSeconds;
    }
    public String runtimeBaseUrl() {
        return runtimeBaseUrl;
    }
    public String runtimeInboundToken() {
        return runtimeInboundToken;
    }
    public java.util.List<String> webFetchAllowedHosts() {
        return outboundUrlPolicy == null ? List.of() : outboundUrlPolicy.webFetchAllowedHosts();
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setOutboundUrlPolicy(
            com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy outboundUrlPolicy) {
        this.outboundUrlPolicy = outboundUrlPolicy;
    }
    public Map<String, AtomicLong> toolGenerations() {
        return toolGenerations;
    }
    public Map<String, Object> refreshMonitors() {
        return refreshMonitors;
    }
    public static Set<String> userWorkspaceFileTools() {
        return USER_WORKSPACE_FILE_TOOLS;
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/mcp")
    public ResponseEntity<String> proxy(
            @RequestBody String body,
            @RequestHeader HttpHeaders headers) {
        headers = stripOutboundPolicyHeaders(headers);
        String method = extractMethod(body);
        AuthorizationResult authorization = authorize(headers, body);
        if (!authorization.allowed()) {
            return authorization.failure();
        }
        AccessContext access = authorization.context();
        String sessionId = access.auditSessionId();
        String wsId = access.workspaceId();
        if ("initialize".equals(method)) {
            return handleInitialize(wsId, body, headers, sessionId, access);
        }
        if ("tools/list".equals(method)) {
            return handleToolsList(wsId, body, headers, sessionId, access);
        }
        if ("tools/call".equals(method)) {
            return handleToolsCall(wsId, body, headers, sessionId, access);
        }
        return forwardToRuntime(wsId, null, body, headers, sessionId, access);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/mcp")
    public ResponseEntity<String> stream(@RequestHeader HttpHeaders headers) {
        AuthorizationResult authorization = authorize(headers, null);
        if (!authorization.allowed()) {
            return authorization.failure();
        }
        audit.record(authorization.context().auditSessionId(), "mcp/stream", "reject",
                "stateless logical MCP: no server-initiated stream");
        return problem(HttpStatus.METHOD_NOT_ALLOWED, "MCP_STREAM_NOT_SUPPORTED",
                "The logical MCP endpoint is stateless and does not serve a server-initiated stream");
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/v1/mcp")
    public ResponseEntity<String> disconnect(@RequestHeader HttpHeaders headers) {
        AuthorizationResult authorization = authorize(headers, null);
        if (!authorization.allowed()) {
            return authorization.failure();
        }
        audit.record(authorization.context().auditSessionId(), "mcp/disconnect", "reject",
                "stateless logical MCP: no protocol session");
        return problem(HttpStatus.METHOD_NOT_ALLOWED, "MCP_SESSION_NOT_SUPPORTED",
                "The logical MCP endpoint is stateless; there is no protocol session to terminate");
    }
    public void mergeStdioServerTools(String wsId, String serverId, ResponseEntity<String> stdioResp,
                               Map<String, String> mapping, List<Map<String, Object>> allTools,
                               Set<String> seenNames) {
        if (!stdioResp.getStatusCode().is2xxSuccessful()) {
            int removed = 0;
            for (Iterator<Map.Entry<String, String>> it = mapping.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, String> entry = it.next();
                if (serverId.equals(entry.getValue())) {
                    it.remove();
                    removed++;
                }
            }
            logger.warn("Stdio tools/list failed, evicted stale mappings: wsId={} serverId={} status={} evicted={}",
                    wsId, serverId, stdioResp.getStatusCode().value(), removed);
            return;
        }
        List<Map<String, Object>> stdioTools = extractToolsFromResponse(stdioResp.getBody());
        if (stdioTools == null) {
            return;
        }
        McpProxyCatalogService.StdioServerView policy =
                catalogService.findStdioServer(wsId, serverId).orElse(null);
        String prefix = policy == null || policy.toolPrefix() == null ? "" : policy.toolPrefix();
        Set<String> allowed = policy == null || policy.toolAllowlist() == null
                ? null : Set.copyOf(policy.toolAllowlist());
        for (Map<String, Object> tool : stdioTools) {
            String backendName = (String) tool.get("name");
            if (backendName == null || backendName.isBlank()) {
                continue;
            }
            if (allowed != null && !allowed.contains(backendName)) {
                logger.debug("Tool '{}' from server '{}' is outside the catalog allowlist, skipped",
                        backendName, serverId);
                continue;
            }
            String name = prefix + backendName;
            if (!seenNames.contains(name)) {
                mapping.put(name, serverId);
                Map<String, Object> published = new HashMap<>(tool);
                published.put("name", name);
                allTools.add(published);
                seenNames.add(name);
            } else {
                logger.warn("Tool '{}' from server '{}' conflicts with another tool, skipped",
                        name, serverId);
            }
        }
    }
    static Map<String, Object> spawnAgentToolDefinition() {
        return McpProxyCatalog.spawnAgentToolDefinition();
    }
    ResponseEntity<String> dispatchCpOwnedSpawn(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            ChatSubmissionService.SpawnInvocation invocation,
            String approvalGrantId,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return dispatch.dispatchCpOwnedSpawn(body, headers, sessionId, access, invocation, approvalGrantId, policySummary, lineageReservation);
    }
    ResponseEntity<String> dispatchCpOwnedTeamTask(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            String wsId,
            String toolName,
            TeamTaskToolArguments arguments,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return dispatch.dispatchCpOwnedTeamTask(body, headers, sessionId, access, wsId, toolName, arguments, policySummary, lineageReservation);
    }
    ResponseEntity<String> dispatchCpOwnedAcquire(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return dispatch.dispatchCpOwnedAcquire(body, headers, sessionId, access, policySummary, lineageReservation);
    }
    ResponseEntity<String> dispatchCpOwnedSkillRead(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation,
            String skillId) {
        return dispatch.dispatchCpOwnedSkillRead(body, headers, sessionId, access, policySummary, lineageReservation, skillId);
    }
    ResponseEntity<String> dispatchCpOwnedGit(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            String wsId,
            String toolName,
            GitToolArguments arguments,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return dispatch.dispatchCpOwnedGit(body, headers, sessionId, access, wsId, toolName, arguments, policySummary, lineageReservation);
    }
    public static HttpHeaders stripOutboundPolicyHeaders(HttpHeaders headers) {
        boolean present = OUTBOUND_POLICY_HEADERS.stream()
                .anyMatch(name -> headers.getFirst(name) != null);
        if (!present) {
            return headers;
        }
        HttpHeaders sanitized = new HttpHeaders();
        sanitized.addAll(headers);
        OUTBOUND_POLICY_HEADERS.forEach(sanitized::remove);
        return sanitized;
    }
    ResponseEntity<String> forwardToRuntime(
            String wsId,
            String serverId,
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            ForwardWait forwardWait,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return transport.forwardToRuntime(wsId, serverId, body, headers, sessionId, access, forwardWait, policySummary, lineageReservation);
    }
    ResponseEntity<String> forwardRemoteToRuntime(
            String wsId,
            McpProxyCatalogService.RemoteServerView server,
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            ForwardWait forwardWait,
            String policySummary) {
        return transport.forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access, forwardWait, policySummary);
    }
    ResponseEntity<String> forwardRemoteToRuntime(
            String wsId,
            McpProxyCatalogService.RemoteServerView server,
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            ForwardWait forwardWait,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return transport.forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access, forwardWait, policySummary, lineageReservation);
    }
    @SuppressWarnings("unchecked")
    String extractMethod(String body) {
        return auth.extractMethod(body);
    }
    String extractToolName(String body) {
        return auth.extractToolName(body);
    }
    public record ForwardWait(
            long seconds, String source, String valueOrigin, Long overriddenValue,
            String toolName, String toolCallId, String runId) {
        public ForwardWait withIdentity(String toolName, String toolCallId, String runId) {
            return new ForwardWait(seconds, source, valueOrigin, overriddenValue, toolName, toolCallId, runId);
        }
    }
    public record AccessContext(
            String workspaceId, String userId, String applicationSessionId,
            boolean internalService) {
        public String auditSessionId() {
            return applicationSessionId == null ? "mcp-init" : applicationSessionId;
        }
    }
}
