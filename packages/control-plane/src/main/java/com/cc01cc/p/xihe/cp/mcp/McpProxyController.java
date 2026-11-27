package com.cc01cc.p.xihe.cp.mcp;

import org.slf4j.Logger;
import org.springframework.security.access.prepost.PreAuthorize;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.service.SessionService;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.status.BuildVersion;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.AuthorizationResult;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAuth;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyInvoke;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyApproval;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyCatalog;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAttempt;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTransport;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyArgs;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyProtocol;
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

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.UUID;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.security.core.Authentication;

@RestController
public class McpProxyController {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);
    private final McpToolTimeoutService toolTimeoutService;
    /** PLAN-0691 T2.1: run-snapshot licence filter for plugin tools in {@code tools/list}. */
    private final com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter;
    /** PLAN-0497 M0 冻结：CP-owned credential delivery tool（face=credential_use）。 */
    /** PLAN-0628 M2b: read one bound skill's body — the third CP-owned tool (face=read). */
    /**
     * PLAN-0686 G8: the three read-only Git tools (face=read, shape=STRUCTURED). They are CP-owned
     * because CP does the calling, not because CP does git work: the Runtime endpoints behind them
     * live on `/internal/v1`, so the model cannot reach them directly. `git_status` deliberately
     * reuses the same client call as the public workspace read (spec/protocol/mcp.md §3.5) — there
     * is no second implementation of "is this a repository, what is dirty".
     */
    /** Runtime's own bound for `git_log`; the CP rejects out-of-window arguments before calling. */
    /** task-188 MVP⑤: the four CP-owned team-task board tools (face=TEAM_TASK_MANAGE, STRUCTURED). */
    /**
     * task-86: the tools a USER token may call directly on a workspace (the file panel surface).
     *
     * <p>`get_file_info` belongs here for the same reason `read_file` does: it is a read-only
     * metadata probe, and it was already classified read-only on BOTH other axes —
     * {@link #VIEWER_READ_ONLY_TOOLS} below admits it, and the runtime gateway
     * (`GATEWAY_PUBLIC_TOOLS`, PLAN-290 M0.2) carries it. Only this user-facing gate omitted it,
     * so a UI metadata read came back 403 "Tool execution is not permitted" while
     * `list_directory` on the very same token and envelope returned 200 (measured on a real
     * stack, ui-7 task-78 ④). The three lists disagreeing is the defect; this closes it.</p>
     *
     * <p>Scope is deliberately one tool. `glob`, `grep`, `watch_directory` and
     * `extract_pdf_text` are read-only as well and are NOT added: `glob`/`grep` can walk a whole
     * workspace tree, `watch_directory` holds a long-lived subscription, and each needs its own
     * security adjudication rather than riding along with a metadata probe. The frozen set
     * below is asserted exactly by `McpProxyTest`, so any future addition fails a test and has
     * to be argued for on the card instead of slipping in.</p>
     */
    private static final Set<String> USER_WORKSPACE_FILE_TOOLS = Set.of(
            "list_directory", "read_file", "read_file_range", "get_file_info", "write_file",
            "delete_file", "move_file", "copy_file", "mkdir");
    /** An invocation without a ChatRun is a direct-user MCP call. */

    /**
     * PLAN-0583：CP 自己发起的目录探测体（`populateSystemTools` 与未命中重建共用）。
     * 未命中重建发生在 `tools/call` 上下文里，必须显式换成 `tools/list` 才能拉目录。
     */
    /** T1.7/T1.9 post-gate approval lifetime: the durable row expires after five minutes. */
    /**
     * T1.9 answerer rejection: implementation-defined JSON-RPC error code (never {@code -32003}).
     * The Agent's gate classifier keys on {@code APPROVAL_REQUIRED}, so this denial follows the
     * normal fail-closed tool-error path instead of registering a waiter.
     */
    /** PLAN-0557: frozen diagnostic vocabulary for dependency failures.
     *  PLAN-0654 T2.2: extended with the remote-MCP split reasons. This set is the single
     *  definition of the vocabulary; unknown values from a newer Runtime pass through
     *  unchanged (see {@link #reasonFromRuntimeCode}). */
    /** Safe wire code of an immediate answerer rejection (Agent audit/log correlation). */
    /**
     * PLAN-0308 M2（决策 #34）：逻辑 MCP 的协议版本与语义固定为无会话世代——
     * 不透传调用方声明的版本（Agent 侧 SDK 目前只能声明 2025-11-25，会导致
     * Runtime 走有会话/可恢复路径并开启事件重放）。
     */
    /** PLAN-0308（spec S2.2 规则 5 + 决策 #31）：只由 CP 写入的出站策略头。 */
    private static final List<String> OUTBOUND_POLICY_HEADERS = List.of(
            "X-Xihe-Tool-Timeout-S", "X-Xihe-Tool-Timeout-Origin", "X-Xihe-Tool-Output-Limit");
    /** PLAN-0344 T1.2：job 工具集（结果需同步到 job_state 档案）。 */
    /**
     * PLAN-0373 决策 #9（supersede #5「全 tools/call」字面）：job 时限注入面 =
     * 仅 {@code start_background_process}（job 工具面）每次覆写；其他工具完全不碰 body
     * （{@code execute_command}/{@code web_fetch} 共享 {@code timeout} 键会被注入改写语义，
     * remote MCP {@code additionalProperties:false} 可能拒收注入键）。
     */
    /** PLAN-0373 (BL-22) job 运行时限配置域与键（决策 #7 命名冻结）。 */
    /**
     * PLAN-0373 decision #8 代码默认（须与 {@code ConfigService.CODE_DEFAULTS} 的
     * job-policy 条目保持一致）：默认 3600s；上限 0 = 未设上限（不钳制）。
     */

    private final HttpClient httpClient;

    // PLAN-301 M1: forward-hop timeout, decoupled from the agent-side tool
    // execution timeout (semantically different layers: CP waiting on the
    // upstream vs the tool actually running). Env-configurable so cold
    // proxies can be given room without a recompile.
    @org.springframework.beans.factory.annotation.Value("${xihe.mcp.forward-timeout-s:30}")
    private long forwardTimeoutS;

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
    /** task-1264 刀 3：横切支撑（问题响应 / 等待与时限 / 调用 id 归一 / 预览）与入站鉴权。 */
    private final McpProxySupport support;
    private final McpProxyAuth auth;
    private final McpProxyProtocol protocol;

    private final McpProxyInvoke invoke;

    private final McpProxyApproval approval;

    private final McpProxyDispatch dispatch;

    private final McpProxyCatalog catalog;

    private final McpProxyAttempt attempt;

    private final McpProxyTransport transport;
    private final Map<String, AtomicLong> toolGenerations = new ConcurrentHashMap<>();
    /**
     * PLAN-0583 T1.2：per-workspace 重建监视器（`ConcurrentHashMap` 取 key + `synchronized`
     * + 双检，对齐 {@code WorkspaceEventManager} 的按 key 加锁惯例；不新建通用 single-flight 类）。
     */
    private final Map<String, Object> refreshMonitors = new ConcurrentHashMap<>();

    /**
     * PLAN-0559: VIEWER may call read-only tools (file tree, previews) but not
     * mutating tools. Keep this list aligned with the runtime read-only set.
     */

    @Value("${cp.mcp.runtime-url:http://localhost:12633}")
    private String runtimeBaseUrl;

    @Value("${cp.agent-api-token:dev-token-not-secure}")
    private String runtimeServiceToken;

    private final WorkspaceService workspaceService;
    private final SessionService sessionService;
    /** PLAN-0689 A3b (design §3-A): run-scoped reads take this run's own principal stamp. */
    private final com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService chatRunStatusReadService;
    private final JobStateService jobStateService;
    private final AgentSpawnExecutionService agentSpawnExecutionService;
    /**
     * PLAN-0663: pre-approval delegation budget precheck. Used only where an approval request is
     * about to be created (see the ASK branch); the authoritative locked check stays in
     * {@code ChatSubmissionService.createSpawnFromParent}.
     */
    private final com.cc01cc.p.xihe.cp.chat.DelegationBudgetService delegationBudgetService;
    private final McpInvocationService mcpInvocationService;
    private final LineageInvocationService lineageInvocationService;
    private final CredentialLeaseService credentialLeaseService;
    private final com.cc01cc.p.xihe.cp.skill.SkillReadService skillReadService;
    /** PLAN-0686 G8: the Runtime read client the three CP-owned Git tools dispatch through. */
    private final RuntimeCheckpointClient runtimeCheckpointClient;
    /** task-188 MVP⑤: the team-task board the four CP-owned team_task_* tools dispatch through. */
    private final com.cc01cc.p.xihe.cp.chat.TeamTaskService teamTaskService;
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
            com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter) {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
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
                this.support,
                this.auth,
                this);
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
                this.support);
        this.catalog = new McpProxyCatalog(toolTimeoutService, pluginToolCatalogFilter, policy, audit, objectMapper, catalogService, this.support, this.auth, this);
        this.attempt = new McpProxyAttempt(objectMapper, mcpInvocationService, lineageInvocationService, this.support, this.auth);
        this.transport = new McpProxyTransport(httpClient, audit, objectMapper, catalogService, jobStateService, buildVersion, this.support, this.auth, this);
        // task-1264：段间协作者在全部构造完成后统一注入（构造环不可解）
    }

    /** task-1264：拆分后的 proxy 段只读访问器 —— 这些状态必须只有一个来源（本类）。 */
    public String runtimeBaseUrl() {
        return runtimeBaseUrl;
    }

    public String runtimeServiceToken() {
        return runtimeServiceToken;
    }

    public long forwardTimeoutS() {
        return forwardTimeoutS;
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

        // PLAN-0308 M1（spec S2.2 规则 5 信任边界）：`-S`/`-Origin` 两个出站头只由 CP 设置——
        // 入站一律先剥离上游同名头（含伪造值），随后仅 handleToolsCall 按预算重新写入。
        // 入站 per-call 头不在此剥离：它是合法的调用方请求，由 handleToolsCall 校验后采纳。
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

    /**
     * PLAN-0308 M2（决策 #34）：逻辑 MCP 按**无会话**语义服务（2026-07-28 世代）。
     * 服务端主动推送（GET SSE）在本代理上不存在——直接拒绝，不再转发 Runtime。
     * 客户端若因旧版本协商期待该通道，会得到明确的 405 而不是被挂住的空流。
     */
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

    /** 决策 #34：无会话 ⇒ 没有可终止的协议会话，DELETE 同样明确拒绝。 */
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

    ResponseEntity<String> handleInitialize( String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return catalog.handleInitialize(wsId, body, headers, sessionId, access);
    }

    ResponseEntity<String> handleToolsList( String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return catalog.handleToolsList(wsId, body, headers, sessionId, access);
    }

    MappingRefresh refreshToolMapping( String wsId, String listBody, HttpHeaders headers, String sessionId, AccessContext access, Map<String, String> mapping, List<Map<String, Object>> allTools) {
        return catalog.refreshToolMapping(wsId, listBody, headers, sessionId, access, mapping, allTools);
    }

    /**
     * PLAN-0366 T1.2（Q7/决策 #10）：单个 stdio server 的 `tools/list` 合并。
     *
     * <p>非 2xx 时**移除该 serverId 的全部旧映射**（否则 `tools/call` 仍可能路由到
     * 不可用 server），warn 记录 wsId/serverId/status；按 server 独立处理，部分失败
     * 不得影响其他 server 的映射或工具合并（调用侧宁可「未知工具」，不误路由）。
     */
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
        for (Map<String, Object> tool : stdioTools) {
            String name = (String) tool.get("name");
            if (name != null && !seenNames.contains(name)) {
                mapping.put(name, serverId);
                allTools.add(tool);
                seenNames.add(name);
            } else if (name != null && seenNames.contains(name)) {
                logger.warn("Tool '{}' from server '{}' conflicts with built-in, skipped", name, serverId);
            }
        }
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

    static Map<String, Object> spawnAgentToolDefinition() {
        return McpProxyCatalog.spawnAgentToolDefinition();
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

    ResponseEntity<String> cpToolErrorResponse(String body, String code) {
        return dispatch.cpToolErrorResponse(body, code);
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

    /** The extracted and type-checked arguments of one team_task_* call (null = absent). */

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

    ResponseEntity<String> dispatchCpOwnedAcquire(
            String body,
            HttpHeaders headers,
            String sessionId,
            AccessContext access,
            String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        return dispatch.dispatchCpOwnedAcquire(body, headers, sessionId, access, policySummary, lineageReservation);
    }

    String extractCredentialIdArgument(String body) {
        return dispatch.extractCredentialIdArgument(body);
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

    /**
     * 一次 tools/call 转发的等待署名（spec S5）。
     *
     * @param seconds  本跳生效等待秒数
     * @param source   {@code env}（本跳 ENV 显式，压制派生值）| {@code cp}（用派生值 B+2）
     * @param valueOrigin 预算的性质（per-call | config）
     * @param overriddenValue 本跳被忽略的值（ENV 生效时 = 派生值；per-call 压制 ENV 时 = ENV 值）
     */

    static String idOrDash(String value) {
        return McpProxySupport.idOrDash(value);
    }

    boolean forwardEnvExplicit() {
        return support.forwardEnvExplicit();
    }

    public ForwardWait forwardWaitFor(ToolTimeoutPolicy.ToolWaits waits, Long perCallSeconds) {
        return support.forwardWaitFor(waits, perCallSeconds, forwardTimeoutS);
    }

    Long resolveConfigOutputLimit(String wsId, String userId) {
        return support.resolveConfigOutputLimit(wsId, userId);
    }

    /** PLAN-0373 job 时限配置解析结果 + 各键四级来源（env/workspace/user/instance/default）。 */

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

    /** 剥离上游传入的 CP 出站策略头（信任边界 spec S2.2 规则 5；只保留 CP 写入的值）。 */    public static HttpHeaders stripOutboundPolicyHeaders(HttpHeaders headers) {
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

    // Three-tier MCP dispatch settlement:
    //   HTTP 2xx + MCP result.isError=false → completed
    //   HTTP 2xx + MCP result.isError=true  → failed (detail=mcp_is_error)
    //   unparseable body / non-2xx / transport error → undecidable or failed attempt.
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

    /**
     * PLAN-0463: dispatch tracking is owned by the MCP execution domain.
     * {@code invocationId}/{@code dispatchAttemptId} are null when the invocation
     * or attempt could not be recorded; there is no Ledger fallback.
     */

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

    RemoteToolFetch fetchRemoteTools( String wsId, McpProxyCatalogService.RemoteServerView server, String sessionId, AccessContext access) {
        return transport.fetchRemoteTools(wsId, server, sessionId, access);
    }

    String normalizeRuntimeBody(String body, String protocolVersion) {
        return protocol.normalizeRuntimeBody(body, protocolVersion, buildVersion.versionOrUnknown());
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

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> extractToolsFromResponse(String responseBody) {
        return catalog.extractToolsFromResponse(responseBody);
    }

    String extractJsonPayload(String body) {
        return auth.extractJsonPayload(body);
    }

    String extractMethod(String body) {
        return auth.extractMethod(body);
    }

    String extractToolName(String body) {
        return auth.extractToolName(body);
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

    /**
     * PLAN-301 M1 forward-hop wait: the seconds budget plus where each number came from.
     *
     * <p>Stays in this class (not {@code proxy/McpProxyTypes}) because {@code McpProxyTest}
     * names the type as {@code McpProxyController.ForwardWait} — a compile-time reference, so
     * moving it would break the test build even though the accessors are what the test uses.</p>
     */
    public record ForwardWait(
            long seconds, String source, String valueOrigin, Long overriddenValue,
            String toolName, String toolCallId, String runId) {

        public ForwardWait withIdentity(String toolName, String toolCallId, String runId) {
            return new ForwardWait(seconds, source, valueOrigin, overriddenValue, toolName, toolCallId, runId);
        }
    }

    /**
     * PLAN-0537 调用上下文：一次 MCP 请求的身份事实（工作区 / 用户 / 应用会话 / 是否内部服务）。
     *
     * <p>Stays in this class (not {@code proxy/McpProxyTypes}) because eight test classes reach
     * it by binary name, {@code Class.forName("...McpProxyController$AccessContext")}. Moving the
     * record keeps {@code javac} green (the lookup is a string) and only fails at run time, so the
     * split has to treat that form of reference as a pin.</p>
     */
    public record AccessContext(
            String workspaceId, String userId, String applicationSessionId,
            boolean internalService) {

        public String auditSessionId() {
            return applicationSessionId == null ? "mcp-init" : applicationSessionId;
        }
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
