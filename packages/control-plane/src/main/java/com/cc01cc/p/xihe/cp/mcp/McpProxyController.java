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
            "X-Xihe-Tool-Timeout-S", "X-Xihe-Tool-Timeout-Origin", "X-Xihe-Tool-Output-Limit",
            "X-Xihe-Web-Fetch-Allowed-Hosts");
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
    /** task-1264 刀 3：横切支撑（问题响应 / 等待与时限 / 调用 id 归一 / 预览）与入站鉴权。 */
    // 父类字段：support
    // 父类字段：auth
    // 父类字段：protocol

    // 父类字段：invoke

    // 父类字段：approval

    // 父类字段：dispatch

    // 父类字段：catalog

    // 父类字段：attempt

    // 父类字段：transport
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
    private com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy outboundUrlPolicy;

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
    private final com.cc01cc.p.xihe.cp.scratchpad.ScratchpadService scratchpadService;
    private final BuildVersion buildVersion;

    /**
     * Test/caller overload without the budget bean; the inert charger keeps hand-built
     * controllers compiling while production uses the annotated constructor below.
     */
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
                // CP -> Runtime is an internal hop and must never inherit a host proxy.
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
        // task-1264：段间协作者在全部构造完成后统一注入（构造环不可解）
        bind(this.support, this.auth, this.protocol, this.catalog, this.invoke, this.dispatch,
                this.attempt, this.transport, this.approval, audit, policy, objectMapper,
                catalogService, toolTimeoutService, toolTimeoutPolicy, agentSpawnExecutionService,
                mcpInvocationService, lineageInvocationService, environment);
        wireSegments();
    }

    /**
     * task-1356：把段与段之间的协作者真正接上。
     *
     * <p>{@code bind(...)} 只填了本类持有的字段，**没有**调用各段的 {@code wire(...)}；
     * 于是 {@code McpProxyInvoke.catalog} / {@code McpProxyApproval.transport} 等引用一直是 null，
     * 第一次 {@code tools/call} 就在 {@code McpProxyInvoke:165} 抛
     * {@code NullPointerException: ... because "this.catalog" is null}，对外表现为
     * {@code POST /api/v1/mcp} 500、{@code /api/v1/approvals/pending} 502。
     *
     * <p>顺序按依赖方向固定：transport → catalog → attempt → dispatch → approval → invoke。
     * 这些是纯 setter，顺序本身不会失败；固定它只是为了让「谁先依赖谁」在代码里可读，
     * 并让后加入的段有一个明确的插入点。
     */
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

    /**
     * task-1737: the credential-variable service is optional for hand-built
     * unit fixtures, but Spring always provides it in production.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCredentialTokenSubstitutionService(CredentialTokenSubstitutionService service) {
        if (invoke != null) {
            invoke.wireCredentialTokenSubstitution(service);
        }
    }

    /**
     * task-2207: the Session grant gate is optional for hand-built fixtures. In production Spring
     * supplies it and every segment that can see or call a tool receives the same instance.
     */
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

    /** task-2207: the tool descriptor's runtime half (enabled + effectiveValues). */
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

    /** task-1264：拆分后的 proxy 段只读访问器 —— 这些状态必须只有一个来源（本类）。 */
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

    public String runtimeServiceToken() {
        return runtimeServiceToken;
    }

    public java.util.List<String> webFetchAllowedHosts() {
        return outboundUrlPolicy == null ? List.of() : outboundUrlPolicy.webFetchAllowedHosts();
    }

    /** task-1736: the single configured policy source; absent in hand-built fixtures = fail closed. */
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

    /** The extracted and type-checked arguments of one team_task_* call (null = absent). */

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

    /**
     * 一次 tools/call 转发的等待署名（spec S5）。
     *
     * @param seconds  本跳生效等待秒数
     * @param source   {@code env}（本跳 ENV 显式，压制派生值）| {@code cp}（用派生值 B+2）
     * @param valueOrigin 预算的性质（per-call | config）
     * @param overriddenValue 本跳被忽略的值（ENV 生效时 = 派生值；per-call 压制 ENV 时 = ENV 值）
     */

    /** PLAN-0373 job 时限配置解析结果 + 各键四级来源（env/workspace/user/instance/default）。 */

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

    // Three-tier MCP dispatch settlement:
    //   HTTP 2xx + MCP result.isError=false → completed
    //   HTTP 2xx + MCP result.isError=true  → failed (detail=mcp_is_error)
    //   unparseable body / non-2xx / transport error → undecidable or failed attempt.

    /**
     * PLAN-0463: dispatch tracking is owned by the MCP execution domain.
     * {@code invocationId}/{@code dispatchAttemptId} are null when the invocation
     * or attempt could not be recorded; there is no operation-record fallback.
     */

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

}
