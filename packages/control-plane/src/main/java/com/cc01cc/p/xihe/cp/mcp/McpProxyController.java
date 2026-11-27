package com.cc01cc.p.xihe.cp.mcp;

import org.slf4j.Logger;
import org.springframework.security.access.prepost.PreAuthorize;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import com.cc01cc.p.xihe.cp.chat.ToolRefusalCodes;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.service.SessionService;
import com.cc01cc.p.xihe.cp.skill.SkillReadService;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.status.BuildVersion;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

@RestController
public class McpProxyController {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);
    private final McpToolTimeoutService toolTimeoutService;
    /** PLAN-0691 T2.1: run-snapshot licence filter for plugin tools in {@code tools/list}. */
    private final com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter;
    private static final String CP_MCP_SERVER_ID = "__cp__";
    private static final String SPAWN_AGENT_TOOL = ChatSubmissionService.SPAWN_TOOL_NAME;
    /** PLAN-0497 M0 冻结：CP-owned credential delivery tool（face=credential_use）。 */
    private static final String ACQUIRE_CREDENTIAL_TOOL = "acquire_credential";
    /** PLAN-0628 M2b: read one bound skill's body — the third CP-owned tool (face=read). */
    private static final String SKILL_READ_TOOL = "skill_read";
    /**
     * PLAN-0686 G8: the three read-only Git tools (face=read, shape=STRUCTURED). They are CP-owned
     * because CP does the calling, not because CP does git work: the Runtime endpoints behind them
     * live on `/internal/v1`, so the model cannot reach them directly. `git_status` deliberately
     * reuses the same client call as the public workspace read (spec/protocol/mcp.md §3.5) — there
     * is no second implementation of "is this a repository, what is dirty".
     */
    private static final String GIT_STATUS_TOOL = "git_status";
    private static final String GIT_DIFF_TOOL = "git_diff";
    private static final String GIT_LOG_TOOL = "git_log";
    private static final Set<String> CP_OWNED_GIT_TOOLS =
            Set.of(GIT_STATUS_TOOL, GIT_DIFF_TOOL, GIT_LOG_TOOL);
    /** Runtime's own bound for `git_log`; the CP rejects out-of-window arguments before calling. */
    private static final int GIT_LOG_MIN_LIMIT = 1;
    private static final int GIT_LOG_MAX_LIMIT = 200;
    private static final int GIT_LOG_DEFAULT_LIMIT = 20;
    /** task-188 MVP⑤: the four CP-owned team-task board tools (face=TEAM_TASK_MANAGE, STRUCTURED). */
    private static final String TEAM_TASK_CREATE_TOOL = "team_task_create";
    private static final String TEAM_TASK_LIST_TOOL = "team_task_list";
    private static final String TEAM_TASK_GET_TOOL = "team_task_get";
    private static final String TEAM_TASK_UPDATE_TOOL = "team_task_update";
    private static final Set<String> CP_OWNED_TEAM_TASK_TOOLS = Set.of(
            TEAM_TASK_CREATE_TOOL, TEAM_TASK_LIST_TOOL, TEAM_TASK_GET_TOOL, TEAM_TASK_UPDATE_TOOL);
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
    private static final Set<String> AGENT_EXECUTION_CONTEXT_HEADERS = Set.of(
            "X-Chat-Run-Id", "X-Tool-Call-Id", "X-Mcp-Invocation-Id");

    private static final String REMOTE_SCOPE = "mcp:tools";
    /**
     * PLAN-0583：CP 自己发起的目录探测体（`populateSystemTools` 与未命中重建共用）。
     * 未命中重建发生在 `tools/call` 上下文里，必须显式换成 `tools/list` 才能拉目录。
     */
    private static final String TOOLS_LIST_PROBE_BODY =
            "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
    /** T1.7/T1.9 post-gate approval lifetime: the durable row expires after five minutes. */
    private static final long APPROVAL_REQUEST_TTL_SECONDS = ApprovalService.DEFAULT_GATE_TTL_SECONDS;
    /**
     * T1.9 answerer rejection: implementation-defined JSON-RPC error code (never {@code -32003}).
     * The Agent's gate classifier keys on {@code APPROVAL_REQUIRED}, so this denial follows the
     * normal fail-closed tool-error path instead of registering a waiter.
     */
    private static final int APPROVAL_REJECTED_JSONRPC_CODE = -32004;
    /** PLAN-0557: frozen diagnostic vocabulary for dependency failures.
     *  PLAN-0654 T2.2: extended with the remote-MCP split reasons. This set is the single
     *  definition of the vocabulary; unknown values from a newer Runtime pass through
     *  unchanged (see {@link #reasonFromRuntimeCode}). */
    private static final Set<String> DEPENDENCY_REASONS =
            Set.of("unreachable", "timeout", "auth_failed", "upstream_error",
                    "protocol_not_acceptable", "not_found", "dns_failed", "connect_refused",
                    "tls_failed", "invalid_response", "transport_failed");
    /** Safe wire code of an immediate answerer rejection (Agent audit/log correlation). */
    private static final String APPROVAL_REJECTED_CODE = "APPROVAL_REJECTED";
    /**
     * PLAN-0308 M2（决策 #34）：逻辑 MCP 的协议版本与语义固定为无会话世代——
     * 不透传调用方声明的版本（Agent 侧 SDK 目前只能声明 2025-11-25，会导致
     * Runtime 走有会话/可恢复路径并开启事件重放）。
     */
    private static final String STATELESS_PROTOCOL_VERSION = "2026-07-28";
    /** PLAN-0308（spec S2.2 规则 5 + 决策 #31）：只由 CP 写入的出站策略头。 */
    private static final List<String> OUTBOUND_POLICY_HEADERS = List.of(
            "X-Xihe-Tool-Timeout-S", "X-Xihe-Tool-Timeout-Origin", "X-Xihe-Tool-Output-Limit");
    /** PLAN-0344 T1.2：job 工具集（结果需同步到 job_state 档案）。 */
    private static final Set<String> JOB_TOOLS = Set.of(
            "start_background_process", "get_background_process", "cancel_background_process");
    /**
     * PLAN-0373 决策 #9（supersede #5「全 tools/call」字面）：job 时限注入面 =
     * 仅 {@code start_background_process}（job 工具面）每次覆写；其他工具完全不碰 body
     * （{@code execute_command}/{@code web_fetch} 共享 {@code timeout} 键会被注入改写语义，
     * remote MCP {@code additionalProperties:false} 可能拒收注入键）。
     */
    static final String JOB_TIMEOUT_TOOL = "start_background_process";
    /** PLAN-0373 (BL-22) job 运行时限配置域与键（决策 #7 命名冻结）。 */
    static final String JOB_POLICY_DOMAIN = "job-policy";
    static final String JOB_DEFAULT_TIMEOUT_KEY = "defaultTimeoutSecs";
    static final String JOB_MAX_TIMEOUT_KEY = "maxTimeoutSecs";
    /**
     * PLAN-0373 decision #8 代码默认（须与 {@code ConfigService.CODE_DEFAULTS} 的
     * job-policy 条目保持一致）：默认 3600s；上限 0 = 未设上限（不钳制）。
     */
    static final long JOB_CODE_DEFAULT_TIMEOUT_SECS = 3600L;
    static final long JOB_CODE_MAX_TIMEOUT_SECS = 0L;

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
    private static final Set<String> VIEWER_READ_ONLY_TOOLS = Set.of(
            "read_file", "read_file_range", "list_directory", "get_file_info",
            "glob", "grep", "watch_directory", "extract_pdf_text");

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

    private ResponseEntity<String> handleInitialize(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        String token = extractBearerToken(headers);
        if (token == null) {
            return problem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authorization required");
        }
        return forwardToRuntime(wsId, null, body, headers, sessionId, access);
    }

    private ResponseEntity<String> handleToolsList(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        Map<String, String> mapping = toolTimeoutService.mappingFor(wsId);

        try {
            // PLAN-0557/BL-109: an unreachable Runtime is not an empty catalog. Fail closed
            // instead of returning a partial 200 that silently drops every system tool.
            SystemToolSurface surface = populateSystemTools(wsId, headers, access);
            if (surface.failure() != null) {
                DependencyFailure failure = surface.failure();
                audit.record(sessionId, "tools/list", "dependency_unavailable",
                        failure.dependency() + ":" + failure.reason());
                return dependencyProblem(failure);
            }
            List<Map<String, Object>> allTools = new ArrayList<>(surface.tools());
            mapping = toolTimeoutService.mappingFor(wsId);

            // PLAN-0583 T1.1: stdio/remote 合并抽成 refreshToolMapping，与 tools/call 的
            // 未命中兜底共用**同一**合并例程（I1/I4：别名粘滞与 generation 只有一套实现）。
            MappingRefresh refresh =
                    refreshToolMapping(wsId, body, headers, sessionId, access, mapping, allTools);

            // PLAN-0691 T2.1 (design S4 / D-62): serve only the plugin tools the Run was admitted
            // with (chat_runs.plugin_snapshot via T1.6b); non-plugin items and their shape are
            // untouched, provenance fields pass through verbatim. A tools/list without a run
            // identity (workspace-scoped discovery) is a no-op, never a mass drop.
            com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter.FilterResult pluginSelection =
                    pluginToolCatalogFilter.apply(headers.getFirst("X-Chat-Run-Id"), allTools);
            allTools = new ArrayList<>(pluginSelection.tools());
            // task-870 / D-1921 §3.4: external server tools are visible only to a principal that
            // holds `read × mcp:<serverId>`. Built-in (`__system__`/`__cp__`) tools have no catalog
            // row and are untouched — this is the same face/criteria as tools/call, not a matrix.
            allTools = new ArrayList<>(filterToolsByMcpGrants(wsId, allTools,
                    toolTimeoutService.mappingFor(wsId), sessionId, access));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tools", allTools);
            // PLAN-0654 T2.1 (BL-新2): partial remote failures ride along as diagnostics so a
            // silently-shrunk tool face becomes observable. Additive; `tools` is unchanged.
            if (!refresh.remoteDiagnostics().isEmpty()) {
                result.put("diagnostics", refresh.remoteDiagnostics());
            }
            // 2026-07-28（modern）结果必填字段：客户端按协商版本做严格校验。
            result.put("resultType", "complete");
            result.put("cacheScope", "private");
            result.put("ttlMs", 0);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("jsonrpc", "2.0");
            response.put("result", result);
            response.put("id", readJsonRpcId(body));
            String mergedJson = objectMapper.writeValueAsString(response);
            return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(mergedJson);
        } catch (Exception e) {
            logger.error("tools/list merge failed: {}", e.getMessage(), e);
            return problem(HttpStatus.BAD_GATEWAY, "MCP_TOOLS_UNAVAILABLE", "MCP tools unavailable");
        }
    }

    /**
     * PLAN-0583 T1.1：把 stdio/remote 目录合并进工作区映射并整表固化。
     *
     * <p>`tools/list` 与 `tools/call` 的未命中兜底共用本方法——只有一套命名规则，
     * remote 别名粘滞（`mcp_tool_aliases`）与 `generation` 语义因此在两条入口上一致（I1/I4）。
     * 合并以**调用方持有的当前映射实例**为增量基础（不清表重建），因此
     * {@code populateSystemTools} 刚写入的 `__system__`/CP-owned 条目不会被丢掉。
     *
     * <p>返回本代的失败摘要：`tools/list` 沿用「部分失败照常合并、不整体 503」的既有语义；
     * `tools/call` 兜底据此把「重建期间依赖不可用」与「重建后确实缺席」分开（I2/V3/V4）。
     */
    private MappingRefresh refreshToolMapping(
            String wsId, String listBody, HttpHeaders headers, String sessionId, AccessContext access,
            Map<String, String> mapping, List<Map<String, Object>> allTools) {
        // 2. Call each STDIO server's tools/list
        Set<String> seenNames = new HashSet<>();
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            if ("__system__".equals(entry.getValue()) || CP_MCP_SERVER_ID.equals(entry.getValue())) {
                seenNames.add(entry.getKey());
            }
        }

        // PLAN-0307 decision #27: stdio carriers come from mcp_stdio_servers.
        int stdioMerged = 0;
        int stdioFailed = 0;
        DependencyFailure failure = null;
        List<McpProxyCatalogService.StdioServerView> stdio = new ArrayList<>();
        try {
            stdio.addAll(catalogService.listStdioServers(wsId));
        } catch (Exception e) {
            logger.warn("Stdio server list failed, skipping stdio merge: {}", e.getMessage());
        }
        for (McpProxyCatalogService.StdioServerView server : stdio) {
            if (!server.enabled()) {
                continue;
            }
            String serverId = server.name();
            ResponseEntity<String> stdioResp = forwardToRuntime(
                    wsId, serverId, listBody, headers, sessionId, access);
            if (stdioResp.getStatusCode().is2xxSuccessful()) {
                stdioMerged++;
            } else {
                stdioFailed++;
                if (failure == null) {
                    failure = dependencyFailureFromResponse(stdioResp);
                }
            }
            mergeStdioServerTools(wsId, serverId, stdioResp, mapping, allTools, seenNames);
        }

        // PLAN-242 M2: merge enabled remote servers (sorted for determinism),
        // then sticky-issue names and persist alias rows (never promoted).
        long generation = nextGeneration(wsId);
        Map<String, McpProxyCatalogService.ToolAliasView> known = new HashMap<>();
        try {
            for (McpProxyCatalogService.ToolAliasView alias : catalogService.listAliases(wsId)) {
                known.put(alias.serverId() + "\0" + alias.backendName(), alias);
            }
        } catch (Exception e) {
            logger.warn("Tool alias load failed, continuing without stickiness: {}", e.getMessage());
        }
        List<McpProxyCatalogService.RemoteServerView> remotes = new ArrayList<>();
        try {
            remotes.addAll(catalogService.listEnabledRemoteServers(wsId));
        } catch (Exception e) {
            logger.warn("Remote server list failed, skipping remote merge: {}", e.getMessage());
        }
        remotes.sort(Comparator.comparing(McpProxyCatalogService.RemoteServerView::id));
        int remoteFailed = 0;
        List<Map<String, Object>> remoteDiagnostics = new ArrayList<>();
        for (McpProxyCatalogService.RemoteServerView server : remotes) {
            RemoteToolFetch fetch = fetchRemoteTools(wsId, server, sessionId, access);
            if (fetch.failure() != null) {
                remoteFailed++;
                if (failure == null) {
                    failure = fetch.failure();
                }
                if (fetch.remoteFailure() != null) {
                    // PLAN-0654 T2.1: surface the per-server failure on the wire so agents
                    // (and the UI) can see *which* server was skipped and *why*, instead of
                    // silently merging a smaller tool face. Additive result field only.
                    RemoteServerFailure detail = fetch.remoteFailure();
                    Map<String, Object> diagnostic = new LinkedHashMap<>();
                    diagnostic.put("kind", "remote");
                    diagnostic.put("serverId", server.id());
                    diagnostic.put("serverName", server.name());
                    diagnostic.put("reason", detail.reason());
                    diagnostic.put("upstreamStatus", detail.upstreamStatus());
                    diagnostic.put("retryable", detail.retryable());
                    diagnostic.put("generation", generation);
                    remoteDiagnostics.add(diagnostic);
                }
            }
            for (Map<String, Object> tool : fetch.tools()) {
                String backend = (String) tool.get("name");
                if (backend == null || backend.isEmpty()) {
                    continue;
                }
                String key = server.id() + "\0" + backend;
                McpProxyCatalogService.ToolAliasView alias = known.get(key);
                String issued = alias == null ? null : alias.issuedName();
                // Sticky reuse only when the bare name is still ours; otherwise
                // re-issue (a newer stdio/system tool claimed the bare name).
                if (issued != null && !issued.contains("__")
                        && mapping.containsKey(issued) && !server.id().equals(mapping.get(issued))) {
                    issued = null;
                }
                if (issued == null) {
                    issued = stickyIssuedName(server.id(), backend, !seenNames.contains(backend));
                    try {
                        McpProxyCatalogService.ToolAliasView row = new McpProxyCatalogService.ToolAliasView(
                                wsId, issued, server.id(), backend, generation);
                        catalogService.saveAlias(row);
                        known.put(key, row);
                    } catch (Exception e) {
                        logger.warn("Tool alias persist failed, continuing in-memory: {}", e.getMessage());
                    }
                } else if (alias != null) {
                    try {
                        catalogService.saveAlias(new McpProxyCatalogService.ToolAliasView(
                                alias.workspaceId(), alias.issuedName(), alias.serverId(),
                                alias.backendName(), generation));
                    } catch (Exception e) {
                        logger.warn("Tool alias touch failed: {}", e.getMessage());
                    }
                }
                // The persisted mapping remembers aliases across requests, so
                // `mapping.containsKey(issued)` must not gate publication: on
                // the second and later tools/list calls the tool would vanish.
                if (!seenNames.contains(issued)) {
                    Map<String, Object> published = new HashMap<>(tool);
                    published.put("name", issued);
                    allTools.add(published);
                }
                if (!mapping.containsKey(issued)) {
                    mapping.put(issued, server.id());
                }
                seenNames.add(issued);
                seenNames.add(backend);
            }
        }

        toolTimeoutService.putMapping(wsId, mapping);
        return new MappingRefresh(generation, stdioMerged, stdioFailed, remoteFailed, failure,
                remoteDiagnostics);
    }

    /**
     * PLAN-0366 T1.2（Q7/决策 #10）：单个 stdio server 的 `tools/list` 合并。
     *
     * <p>非 2xx 时**移除该 serverId 的全部旧映射**（否则 `tools/call` 仍可能路由到
     * 不可用 server），warn 记录 wsId/serverId/status；按 server 独立处理，部分失败
     * 不得影响其他 server 的映射或工具合并（调用侧宁可「未知工具」，不误路由）。
     */
    void mergeStdioServerTools(String wsId, String serverId, ResponseEntity<String> stdioResp,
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

    /**
     * PLAN-0557/BL-109: load the system tool catalog without masking dependency failures.
     *
     * <p>A non-2xx upstream response, an unparsable body or a transport failure is a
     * {@link DependencyFailure}, never an empty catalog: callers must fail closed instead of
     * reporting {@code UNKNOWN_TOOL}. An empty {@code tools} array is a valid catalog.
     */
    private SystemToolSurface populateSystemTools(
            String wsId, HttpHeaders headers, AccessContext access) {
        Map<String, String> mapping = toolTimeoutService.mappingForUpdate(wsId);
        List<Map<String, Object>> result = new ArrayList<>();
        if (access != null && access.internalService()) {
            mapping.put(SPAWN_AGENT_TOOL, CP_MCP_SERVER_ID);
            result.add(spawnAgentToolDefinition());
            // PLAN-0497 T2.1: the credential delivery tool shares the CP-owned surface.
            mapping.put(ACQUIRE_CREDENTIAL_TOOL, CP_MCP_SERVER_ID);
            result.add(acquireCredentialToolDefinition());
            // PLAN-0628 M2b: skill body reader shares the same CP-owned surface.
            mapping.put(SKILL_READ_TOOL, CP_MCP_SERVER_ID);
            result.add(skillReadToolDefinition());
            // PLAN-0686 G8: the three read-only Git tools share it too; their Runtime endpoints
            // are `/internal/v1` reads, so the model can only reach them through this face.
            mapping.put(GIT_STATUS_TOOL, CP_MCP_SERVER_ID);
            result.add(gitStatusToolDefinition());
            mapping.put(GIT_DIFF_TOOL, CP_MCP_SERVER_ID);
            result.add(gitDiffToolDefinition());
            mapping.put(GIT_LOG_TOOL, CP_MCP_SERVER_ID);
            result.add(gitLogToolDefinition());
            // task-188 MVP5: the four team-task board tools share the CP-owned surface; the board
            // lives in CP (team_tasks table), so there is no Runtime endpoint behind them at all.
            mapping.put(TEAM_TASK_CREATE_TOOL, CP_MCP_SERVER_ID);
            result.add(teamTaskCreateToolDefinition());
            mapping.put(TEAM_TASK_LIST_TOOL, CP_MCP_SERVER_ID);
            result.add(teamTaskListToolDefinition());
            mapping.put(TEAM_TASK_GET_TOOL, CP_MCP_SERVER_ID);
            result.add(teamTaskGetToolDefinition());
            mapping.put(TEAM_TASK_UPDATE_TOOL, CP_MCP_SERVER_ID);
            result.add(teamTaskUpdateToolDefinition());
        }
        String listBody = TOOLS_LIST_PROBE_BODY;
        ResponseEntity<String> sysResp = forwardToRuntime(
                wsId, null, listBody, headers, access.auditSessionId(), access);
        if (!sysResp.getStatusCode().is2xxSuccessful()) {
            DependencyFailure failure = dependencyFailureFromResponse(sysResp);
            int evicted = evictSystemMappings(mapping);
            logger.warn("System tools/list failed: wsId={} status={} reason={} evicted={}",
                    wsId, sysResp.getStatusCode().value(), failure.reason(), evicted);
            return new SystemToolSurface(result, failure);
        }
        List<Map<String, Object>> sysTools = extractToolsFromResponse(sysResp.getBody());
        if (sysTools == null) {
            int evicted = evictSystemMappings(mapping);
            logger.warn("System tools/list returned an unparsable body: wsId={} status={} evicted={}",
                    wsId, sysResp.getStatusCode().value(), evicted);
            return new SystemToolSurface(result,
                    dependencyFailure("runtime", "upstream_error", true));
        }
        if (sysTools.isEmpty()) {
            logger.warn("System tools/list returned no tools: wsId={} status={}",
                    wsId, sysResp.getStatusCode().value());
        }
        for (Map<String, Object> tool : sysTools) {
            String name = (String) tool.get("name");
            if (SPAWN_AGENT_TOOL.equals(name) || ACQUIRE_CREDENTIAL_TOOL.equals(name)
                    || SKILL_READ_TOOL.equals(name) || CP_OWNED_GIT_TOOLS.contains(name)
                    || CP_OWNED_TEAM_TASK_TOOLS.contains(name)) {
                logger.warn("Runtime tool name '{}' is reserved by the CP-owned tool surface", name);
            } else if (name != null) {
                mapping.put(name, "__system__");
                result.add(tool);
            }
        }
        return new SystemToolSurface(result, null);
    }

    /** PLAN-0557: drop stale routing entries so a failed refresh cannot keep dispatching. */
    private static int evictSystemMappings(Map<String, String> mapping) {
        int removed = 0;
        for (Iterator<Map.Entry<String, String>> it = mapping.entrySet().iterator(); it.hasNext(); ) {
            if ("__system__".equals(it.next().getValue())) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    /**
     * PLAN-0557: classify a non-2xx system catalog response. A CP problem body from
     * {@link #forwardToRuntime} already carries the precise reason; anything else is an
     * upstream status.
     */
    private DependencyFailure dependencyFailureFromResponse(ResponseEntity<String> response) {
        if (response.getStatusCode() == HttpStatus.SERVICE_UNAVAILABLE && response.getBody() != null) {
            try {
                JsonNode body = objectMapper.readTree(response.getBody());
                String reason = body.path("reason").asText("");
                if ("RUNTIME_UNAVAILABLE".equals(body.path("code").asText())
                        && DEPENDENCY_REASONS.contains(reason)) {
                    return dependencyFailure("runtime", reason, body.path("retryable").asBoolean(true));
                }
            } catch (JsonProcessingException e) {
                logger.debug("Unable to inspect dependency problem body: {}", e.getMessage());
            }
        }
        return classifyUpstreamStatus("runtime", response.getStatusCode().value());
    }

    private static DependencyFailure classifyUpstreamStatus(String dependency, int status) {
        if (status == 401 || status == 403) {
            return dependencyFailure(dependency, "auth_failed", false, status);
        }
        if (status == 408 || status == 504) {
            return dependencyFailure(dependency, "timeout", true, status);
        }
        return dependencyFailure(dependency, "upstream_error", status >= 500, status);
    }

    /** PLAN-0557: transport failures are unreachable/timeout; never a caller error. */
    private static DependencyFailure classifyTransportFailure(String dependency, Exception error) {
        boolean timeout = error instanceof HttpTimeoutException;
        return dependencyFailure(dependency, timeout ? "timeout" : "unreachable", true);
    }

    private static DependencyFailure dependencyFailure(String dependency, String reason, boolean retryable) {
        return dependencyFailure(dependency, reason, retryable, null);
    }

    private static DependencyFailure dependencyFailure(
            String dependency, String reason, boolean retryable, Integer upstreamStatus) {
        boolean runtime = "runtime".equals(dependency);
        return new DependencyFailure(
                HttpStatus.SERVICE_UNAVAILABLE,
                runtime ? "RUNTIME_UNAVAILABLE" : "AGENT_UNAVAILABLE",
                dependency,
                reason,
                retryable,
                null,
                upstreamStatus);
    }

    /**
     * PLAN-0654 T2.2: map a Runtime remote-MCP problem code to the reason vocabulary.
     * Runtime codes are the uppercase form of these reasons with the {@code REMOTE_MCP_}
     * prefix; the prefix is stripped and the suffix lowercased. Unknown suffixes pass
     * through unchanged (normalized) so a newer Runtime never loses information here.
     */
    static String reasonFromRuntimeCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim();
        if (normalized.regionMatches(true, 0, "REMOTE_MCP_", 0, "REMOTE_MCP_".length())) {
            normalized = normalized.substring("REMOTE_MCP_".length());
        }
        return normalized.toLowerCase(java.util.Locale.ROOT);
    }

    private String runtimeProblemCode(String body) {
        try {
            JsonNode node = objectMapper.readTree(body);
            String code = node.path("code").asText(null);
            return code == null || code.isBlank() ? null : code;
        } catch (Exception e) {
            return null;
        }
    }

    private Integer runtimeProblemUpstreamStatus(String body, int fallbackStatus) {
        try {
            JsonNode node = objectMapper.readTree(body);
            if (node.has("upstreamStatus") && node.get("upstreamStatus").isNumber()) {
                return node.get("upstreamStatus").asInt();
            }
        } catch (Exception e) {
            // unparseable body: keep the status-based fallback
        }
        return fallbackStatus;
    }

    /** PLAN-0654: retryability by reason class, mirroring the existing status buckets. */
    private static boolean retryableForReason(String reason, Integer upstreamStatus) {
        return switch (reason) {
            case "timeout", "unreachable", "dns_failed", "connect_refused", "tls_failed",
                    "transport_failed" -> true;
            case "upstream_error" -> upstreamStatus == null || upstreamStatus >= 500;
            default -> false;
        };
    }


    /**
     * PLAN-0630 M4 T4.1: the description carries two stable phrases (frozen wording, mirrored by
     * {@code McpProxyControllerTest}'s schema snapshot) so the consumer model learns that the
     * delegation budget is enforced by CP and that a refused spawn must not be retried verbatim.
     */
    private static Map<String, Object> spawnAgentToolDefinition() {
        return Map.of(
                "name", SPAWN_AGENT_TOOL,
                "description", "Create a child Agent Session in the current Workspace. The child inherits a "
                        + "narrowed permission snapshot. 预算由 CP 强制（delegation budget enforced by CP）；"
                        + "被拒后不要原样重试同一子任务（do not retry the same subtask after a budget refusal）",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("prompt", Map.of(
                                "type", "string",
                                "minLength", 1,
                                "description", "The task for the child Agent")),
                        "required", List.of("prompt"),
                        "additionalProperties", false));
    }

    /** PLAN-0497 T2.1: one-shot credential delivery into Agent memory (I1/I5). */
    private static Map<String, Object> acquireCredentialToolDefinition() {
        return Map.of(
                "name", ACQUIRE_CREDENTIAL_TOOL,
                "description", "Fetch a lease-tier credential into this run's memory. The value is returned exactly once (single-use, five minute TTL) and must never be logged, persisted or echoed.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("credentialId", Map.of(
                                "type", "string",
                                "description", "The id of the credential to acquire")),
                        "required", List.of("credentialId"),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0628 M2b: read one bound skill's body.
     *
     * <p>The listing injected at admission only carries name/description; the body is the full
     * definition and is a different permission level — hence the tool checks that the caller is
     * <b>bound</b> to the skill, not merely that it exists (README D28-36/D28-38, design §2.5).</p>
     */
    private static Map<String, Object> skillReadToolDefinition() {
        return Map.of(
                "name", SKILL_READ_TOOL,
                "description", "Read the body of a skill bound to this run. Returns the current "
                        + "content plus its version and content hash; when the run's frozen listing "
                        + "recorded a different hash, the response says the skill changed. A skill "
                        + "that is invisible to the caller and one that does not exist are reported "
                        + "identically.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("skill", Map.of(
                                "type", "string",
                                "minLength", 1,
                                "description", "The skill's uuid, exactly the skillId shown in "
                                        + "this run's skill listing. Qualified names and bare "
                                        + "names are rejected.")),
                        "required", List.of("skill"),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: working-tree status of the workspace's own user repository.
     *
     * <p>Read-only and argument-free: the workspace is the call's context. A workspace directory
     * that is not a git repository answers {@code isRepository=false} — a success, not an error.</p>
     */
    private static Map<String, Object> gitStatusToolDefinition() {
        return Map.of(
                "name", GIT_STATUS_TOOL,
                "description", "List the uncommitted changes (status + path) of this workspace's git "
                        + "repository. Answers isRepository=false when the workspace is not a git "
                        + "repository. Read-only.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: bounded patch of the uncommitted changes.
     *
     * <p>{@code paths} is the same explicit workspace-relative narrowing the Runtime read accepts;
     * omitting it means the whole work tree. The Runtime caps the patch (256 KiB, UTF-8 boundary),
     * so {@code truncated=true} must be read as "more diff exists", never as completeness.</p>
     */
    private static Map<String, Object> gitDiffToolDefinition() {
        return Map.of(
                "name", GIT_DIFF_TOOL,
                "description", "Read the unified diff of uncommitted changes in this workspace's git "
                        + "repository, optionally restricted to workspace-relative paths. The patch "
                        + "is bounded: truncated=true means it was cut, not that the diff is complete.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("paths", Map.of(
                                "type", "array",
                                "items", Map.of("type", "string"),
                                "description", "Optional workspace-relative paths to diff; omit for "
                                        + "the whole work tree.")),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: bounded commit log, newest first.
     *
     * <p>{@code limit} mirrors the Runtime window (1..=200, default 20) and is validated CP-side so
     * an out-of-window value is a tool-result argument error rather than a Runtime round trip;
     * {@code truncated=true} only means "more commits matched than {@code limit}".</p>
     */
    private static Map<String, Object> gitLogToolDefinition() {
        return Map.of(
                "name", GIT_LOG_TOOL,
                "description", "Read the commit log of this workspace's git repository, newest first. "
                        + "truncated=true means more commits matched than `limit`.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "limit", Map.of(
                                        "type", "integer",
                                        "minimum", GIT_LOG_MIN_LIMIT,
                                        "maximum", GIT_LOG_MAX_LIMIT,
                                        "description", "Maximum commits to return (default "
                                                + GIT_LOG_DEFAULT_LIMIT + ")."),
                                "paths", Map.of(
                                        "type", "array",
                                        "items", Map.of("type", "string"),
                                        "description", "Optional workspace-relative paths to filter by."),
                                "range", Map.of(
                                        "type", "string",
                                        "description", "Optional two-dot commit range, e.g. main..HEAD.")),
                        "additionalProperties", false));
    }

    /**
     * task-188 MVP5: create one task on this tree's shared board. The board is keyed by the tree
     * root session (CP resolves it from the calling session) — the task is visible to every
     * member session of the same team.
     */
    private static Map<String, Object> teamTaskCreateToolDefinition() {
        return Map.of(
                "name", TEAM_TASK_CREATE_TOOL,
                "description", "Create a task on this team's shared task board. The board belongs to the"
                        + " tree's root session (CP resolves it from the calling session), so every member"
                        + " session of the same team sees the same board. subject is required (1..200 chars);"
                        + " description, blockedBy and writeScopes are optional.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "subject", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "maxLength", 200,
                                        "description", "The task subject (required)."),
                                "description", Map.of(
                                        "type", "string",
                                        "maxLength", 16384,
                                        "description", "Optional longer description."),
                                "blockedBy", teamTaskScopeListSchema("Optional task ids this task waits on."),
                                "writeScopes", teamTaskScopeListSchema("Optional advisory workspace-relative write scopes.")),
                        "required", List.of("subject"),
                        "additionalProperties", false));
    }

    /** task-188 MVP5: the whole board (tombstones included), in taskNo order. */
    private static Map<String, Object> teamTaskListToolDefinition() {
        return Map.of(
                "name", TEAM_TASK_LIST_TOOL,
                "description", "List every task of this team's shared board, including deleted"
                        + " tombstones, in task-number order. No arguments.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "additionalProperties", false));
    }

    /** task-188 MVP5: one board card by taskId. */
    private static Map<String, Object> teamTaskGetToolDefinition() {
        return Map.of(
                "name", TEAM_TASK_GET_TOOL,
                "description", "Read one task of this team's shared board by its taskId.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "taskId", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "description", "The task's uuid.")),
                        "required", List.of("taskId"),
                        "additionalProperties", false));
    }

    /**
     * task-188 MVP5: lifecycle transitions. expectedRevision is mandatory: it is checked against
     * the row's current revision and a mismatch answers 409 TEAM_TASK_CONFLICT, so re-read the row
     * (team_task_get / team_task_list) before every mutation.
     */
    private static Map<String, Object> teamTaskUpdateToolDefinition() {
        return Map.of(
                "name", TEAM_TASK_UPDATE_TOOL,
                "description", "Transition or edit one task. action is one of claim / complete /"
                        + " reopen / move / reassign / update_details. expectedRevision (the row's current"
                        + " revision) is REQUIRED on every call — a stale value answers 409"
                        + " TEAM_TASK_CONFLICT; re-read the task first. claim takes the unclaimed task for"
                        + " the calling session; complete / reopen / move / update_details require the"
                        + " caller to BE the task's owner session; reassign moves it to another session of"
                        + " the same tree and requires creator lineage.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "taskId", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "description", "The task's uuid."),
                                "action", Map.of(
                                        "type", "string",
                                        "enum", List.of("claim", "complete", "reopen", "move", "reassign", "update_details"),
                                        "description", "The lifecycle verb."),
                                "expectedRevision", Map.of(
                                        "type", "integer",
                                        "minimum", 0,
                                        "description", "The row's current revision (mandatory, advisory CAS)."),
                                "ownerSessionId", Map.of(
                                        "type", "string",
                                        "description", "reassign target session id (same tree); omit to release."),
                                "subject", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "maxLength", 200,
                                        "description", "update_details only: new subject."),
                                "description", Map.of(
                                        "type", "string",
                                        "maxLength", 16384,
                                        "description", "update_details only: new description."),
                                "status", Map.of(
                                        "type", "string",
                                        "description", "move only: the target status name."),
                                "blockedBy", teamTaskScopeListSchema("update_details only: new dependency list."),
                                "writeScopes", teamTaskScopeListSchema("update_details only: new advisory write scopes.")),
                        "required", List.of("taskId", "action", "expectedRevision"),
                        "additionalProperties", false));
    }

    /** The blockedBy / writeScopes argument shape: at most 50 entries of at most 512 chars each. */
    private static Map<String, Object> teamTaskScopeListSchema(String description) {
        return Map.of(
                "type", "array",
                "items", Map.of("type", "string", "maxLength", 512),
                "maxItems", 50,
                "description", description);
    }

    private ResponseEntity<String> handleToolsCall(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        String toolName = extractToolName(body);
        if (toolName == null) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Tool name is required");
        }

        if (access == null) {
            audit.record(sessionId, toolName, "caller_context_rejected", "missing authenticated caller");
            return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Tool execution is not permitted");
        }
        if (!access.internalService()) {
            if (!USER_WORKSPACE_FILE_TOOLS.contains(toolName) || hasAgentExecutionContext(headers)) {
                audit.record(sessionId, toolName, "caller_tool_denied", "user caller is outside workspace UI tool path");
                return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Tool execution is not permitted");
            }
        } else if (access.applicationSessionId() == null || access.applicationSessionId().isBlank()) {
            audit.record(sessionId, toolName, "agent_session_required", "Agent tools/call requires an application Session");
            return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Tool execution is not permitted");
        }

        Map<String, String> mapping = toolTimeoutService.mappingFor(wsId);
        String serverId = mapping.get(toolName);
        SystemToolSurface refreshed = null;

        if (serverId == null) {
            // PLAN-0557/BL-109: remember why the refresh failed. A dependency outage must
            // never be reported as an unknown tool.
            refreshed = populateSystemTools(wsId, headers, access);
            mapping = toolTimeoutService.mappingFor(wsId);
            serverId = mapping.get(toolName);
        }

        if (SPAWN_AGENT_TOOL.equals(toolName)) {
            if (!access.internalService()) {
                return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "This MCP tool is available only to Agent services");
            }
            serverId = CP_MCP_SERVER_ID;
        }

        if (ACQUIRE_CREDENTIAL_TOOL.equals(toolName)) {
            if (!access.internalService()) {
                return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "This MCP tool is available only to Agent services");
            }
            serverId = CP_MCP_SERVER_ID;
        }

        // PLAN-0628 M2b: the third CP-owned tool. Same shape as the two above — the route and its
        // handler are one edit on purpose: a routable tool without a handler reports "broken tool",
        // which is worse than a tool nobody can call (handoff-m2b §1).
        if (SKILL_READ_TOOL.equals(toolName)) {
            if (!access.internalService()) {
                return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "This MCP tool is available only to Agent services");
            }
            serverId = CP_MCP_SERVER_ID;
        }

        // task-188 MVP5: the four team-task board tools are Agent-surface only (a human Lead
        // drives the board through the UI read face + steer channel, D-1821). Same gate shape.
        if (CP_OWNED_TEAM_TASK_TOOLS.contains(toolName)) {
            if (!access.internalService()) {
                return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "This MCP tool is available only to Agent services");
            }
            serverId = CP_MCP_SERVER_ID;
        }

        if (serverId == null) {
            if (refreshed != null && refreshed.failure() != null) {
                DependencyFailure failure = refreshed.failure();
                audit.record(sessionId, toolName, "dependency_unavailable",
                        failure.dependency() + ":" + failure.reason());
                return dependencyProblem(failure);
            }
            // PLAN-0583 T1.2（决策 #2）：stdio/remote 名字只由合并例程写入，populateSystemTools
            // 只恢复 __system__/CP-owned。仍未命中 ⇒ 该 ws 的映射已被 TTL 清空或从未填充 →
            // 按 ws 单飞重建**一次**（每世代一次）。触发条件是「未命中」而非「已过期」：
            // tools/call 到达时过期标志已被 Run 派发的 refreshCacheIfNeeded 消费（见 m0-recon §T0.2）。
            logger.info("[LIFECYCLE] service=cp event=tool_map_miss wsId={} tool={}", wsId, toolName);
            RebuildOutcome rebuild = rebuildMappingOnMiss(wsId, toolName, headers, sessionId, access);
            serverId = rebuild.serverId();
            if (serverId == null && rebuild.failure() != null) {
                DependencyFailure failure = rebuild.failure();
                audit.record(sessionId, toolName, "dependency_unavailable",
                        failure.dependency() + ":" + failure.reason());
                return dependencyProblem(failure);
            }
            if (serverId == null) {
                audit.record(sessionId, toolName, "unknown_tool",
                        "after_refresh: tool absent from the rebuilt stdio/remote mapping ("
                                + "rebuilt=" + rebuild.rebuilt() + ")");
                return problem(HttpStatus.BAD_REQUEST, "UNKNOWN_TOOL",
                        "Requested tool is not available in this workspace");
            }
        }
        // PLAN-0463 T1.2/T1.3 (gate order): the agent-source invocation must exist
        // BEFORE grant context validation, so the new ChatRun+invocation verdict
        // never depends on an operation/item row. Creation is idempotent on
        // (runId, toolCallId); the SSE relay may win the same key earlier.
        // Without a caller-supplied tool-call key there is nothing stable to key
        // on (a body-derived id would not match the relay's derivation), so the
        // invocation is skipped and validation keeps the legacy path.
        String gateToolCallId = canonicalToolCallIdFromHeader(headers);
        if (access.internalService() && gateToolCallId != null) {
            mcpInvocationService.openAgentInvocation(
                    headers.getFirst("X-Chat-Run-Id"),
                    gateToolCallId,
                    toolName,
                    headers.getFirst("X-Request-Id"),
                    toolArgumentsPreview(body, objectMapper));
        }
        if (access.internalService() && !policy.hasCurrentAgentToolCall(
                access.userId(), wsId, access.applicationSessionId(),
                headers.getFirst("X-Chat-Run-Id"),
                canonicalToolCallId(headers, body), toolName)) {
            audit.record(sessionId, toolName, "agent_tool_call_context_rejected",
                    "durable Session/Run/Invocation/ToolCall mismatch");
            // Pre-dispatch refusal → tool-result envelope, same rule as the authorization/policy
            // gates below. Deliberately its own code: a context mismatch is not a permission problem
            // (retrying with the same run/tool-call ids cannot succeed — the context must be fixed),
            // so the caller must not be told to go ask for a grant.
            return cpToolErrorResponse(body, ToolRefusalCodes.TOOL_CONTEXT_MISMATCH);
        }
        boolean cpOwnedSpawn = CP_MCP_SERVER_ID.equals(serverId) && SPAWN_AGENT_TOOL.equals(toolName);
        boolean cpOwnedAcquire = CP_MCP_SERVER_ID.equals(serverId) && ACQUIRE_CREDENTIAL_TOOL.equals(toolName);
        boolean cpOwnedSkillRead = CP_MCP_SERVER_ID.equals(serverId) && SKILL_READ_TOOL.equals(toolName);
        boolean cpOwnedGit = CP_MCP_SERVER_ID.equals(serverId) && CP_OWNED_GIT_TOOLS.contains(toolName);
        ChatSubmissionService.SpawnInvocation spawnInvocation = null;
        if (cpOwnedSpawn) {
            try {
                spawnInvocation = agentSpawnExecutionService.prepareMcpInvocation(
                        body, headers, access.applicationSessionId(), access.userId(), wsId);
            } catch (CpApiException e) {
                audit.record(sessionId, toolName, "spawn_context_rejected", e.getCode());
                return cpToolErrorResponse(body, e.getCode());
            }
        }

        // PLAN-275 M1: All tools, including __system__, go through policy evaluation.
        // __system__ tools are auto_allow (read-only) or require_approval (mutations).
        // Unknown tools are deny (fail-closed).
        String rewritten = rewriter.rewrite(toolName, body, sessionId);
        // PLAN-0328 M1：闸门按分层 Verdict 判定（身份入参供 instance/user/workspace 层解析；
        // mode 传 null 表示由会话态决定）。硬保护/模式/命中层已在引擎内记录审计。
        // T1.15：同一次加载的 context 同时供 Verdict 与工具面解析使用（不二次加载）。
        PolicyContext policyContext = policy.loadContext(access.userId(), wsId, sessionId);
        boolean userPrincipalOnly = !access.internalService();
        // task-870 / D-1921: an external MCP server is a resource of its own. Append it to the
        // object resources so the grant intersection requires BOTH; never replace them. The
        // CP-owned ids (`__system__`/`__cp__`) are not servers and must stay out, or every agent
        // preset would fail the built-in file tools (task-853 regression).
        List<String> gatewayResources = mcpGatewayResources(wsId, serverId);
        if (gatewayResources == null) {
            audit.record(sessionId, toolName, "mcp_resource_unresolved",
                    "catalog server id cannot be canonicalized");
            return cpToolErrorResponse(body, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        // The 7-arg call is the exact pre-task-870 shape; use it when there is no gateway pair so
        // existing callers/wrappers see the same method they always did.
        boolean grantAllowed = gatewayResources.isEmpty()
                ? policy.allowsByGrant(policyContext, toolName, rewritten, sessionId,
                        access.userId(), wsId, userPrincipalOnly)
                : policy.allowsByGrant(policyContext, toolName, rewritten, sessionId,
                        access.userId(), wsId, userPrincipalOnly, gatewayResources);
        if (!grantAllowed) {
            sse.send(sessionId, "tool_exec_denied", Map.of("tool", toolName, "reason", "authorization grant denied"));
            audit.record(sessionId, toolName, "authorization_grant_denied", "no matching grant or workspace membership");
            // PLAN-0649 follow-up (2026-11-04): a pre-dispatch refusal must still answer with the
            // tool-result envelope. A bare 403 is turned by the MCP SDK into the generic
            // "Server returned an error response", so the model cannot classify the refusal and the
            // card carries no `refusalCode` — the opaque-failure shape 0649 exists to remove.
            return cpToolErrorResponse(body, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }
        PolicyVerdict verdict = gatewayResources.isEmpty()
                ? policy.evaluateVerdict(policyContext, toolName, rewritten, sessionId, null,
                        access.userId(), wsId)
                : policy.evaluateVerdict(policyContext, toolName, rewritten, sessionId, null,
                        access.userId(), wsId, gatewayResources);
        audit.record(sessionId, toolName, "request", rewritten);

        if (verdict.effect() == PolicyEffect.DENY) {
            sse.send(sessionId, "tool_exec_denied",
                Map.of("tool", toolName, "reason", verdict.reason()));
            audit.record(sessionId, toolName, "deny", verdict.reason());
            // Same envelope rule as the authorization deny above: a policy DENY is a CP decision, so
            // the model gets a coded tool result instead of an HTTP error.
            return cpToolErrorResponse(body, ToolRefusalCodes.TOOL_GRANT_DENIED);
        }

        boolean reusedSessionGrant = false;
        String deferredApprovalGrantId = null;
        if (verdict.effect() == PolicyEffect.ASK) {
            String grantId = headers.getFirst("X-Xihe-Approval-Request-Id");
            if (grantId != null && cpOwnedSpawn) {
                deferredApprovalGrantId = grantId;
            } else if (grantId != null && approvalService.consumeApprovedGrant(
                    grantId, access.userId(), wsId, sessionId, toolName, body)) {
                // T1.7 R7: approval_grant_consumed is audited inside the consume transaction.
            } else if (approvalService.tryReuseSessionGrant(sessionId, wsId, toolName, body)) {
                // T1.7: an exact session fingerprint authorizes this dispatch without a new
                // pending approval (audited as grant_reused scope=session by the service).
                reusedSessionGrant = true;
            } else if (isUserDirectMutation(headers, access) && isWorkspaceUserMutationTool(toolName)) {
                // PLAN-290 B2: user file-panel mutations are UI-confirmed, not Agent-gated.
                audit.record(sessionId, toolName, "user_direct_allow", "no agent grant required");
            } else {
                if (cpOwnedSpawn) {
                    // PLAN-0663 M1: the delegation budget is a "can this happen" fact, an approval is
                    // a "may this happen" decision. Check the budget BEFORE parking an approval
                    // request so a human is never asked to approve a spawn the current snapshot
                    // already forbids — and so the UI never opens a second modal for a spawn that
                    // cannot run (the BL-240 step4 residue). Read-only: the authoritative locked
                    // check still runs inside createSpawnFromParent (TOCTOU).
                    try {
                        delegationBudgetService.precheckBeforeApproval(
                                spawnInvocation.parentSessionId(), spawnInvocation.parentRunId(),
                                spawnInvocation.toolCallId());
                    } catch (com.cc01cc.p.xihe.cp.chat.DelegationRefusedException refused) {
                        // The refusal happens before any approval/dispatch transaction, so this is its
                        // durable home (INV-7). Detail carries phase=precheck; no prompt/arguments.
                        audit.recordDurableChange(access.userId(), wsId, "agent_spawn_refused",
                                "chat_session", sessionId, refused.auditDetail());
                        audit.record(sessionId, toolName, "tool_error", refused.getCode());
                        // PLAN-0649 envelope: a CP decision must reach the model as a coded tool
                        // result, otherwise the refusal is opaque and the card carries no refusalCode.
                        return cpToolErrorResponse(body, refused.getCode());
                    }
                }
                sse.send(sessionId, "tool_exec_approval_required",
                    Map.of("tool", toolName, "reason", verdict.reason()));
                audit.record(sessionId, toolName, "approval_required", verdict.reason());
                return approvalRequired(wsId, sessionId, toolName, body, headers, access);
            }
        }
        // ALLOW：引擎已记 policy_check / policy_verdict；模式放行另有 policy_allowed_by_mode。
        // PLAN-0328 T1.15：只为**实际派发**的调用构建安全 Verdict 快照（deny/未获批不落账本，
        // 也不得凭空造 Verdict）；快照随后挂到该次派发的既有账本条目上。
        // T1.7：会话指纹命中判为 reused=true（可审计），其余为 null（不适用）。
        ToolFaceRegistry.Face face = policy.faceOf(policyContext, toolName);
        // PLAN-0338：捕获改由 Run 终止触发（单次补拍）；派发前不再建立 checkpoint。
        String policySummary = SafePolicySummary.buildSnapshot(
                verdict, face, policyContext,
                reusedSessionGrant ? Boolean.TRUE : null).orElse(null);

        // PLAN-0510 T1.3: reserve checkpoint-lineage mutations after current
        // authorization/approval gates and before any CP-owned or Runtime dispatch.
        // The provider-originated ID is a separate opaque key from the existing
        // run-local UUID correlation header. It is consumed here and is never
        // forwarded to an MCP server or Runtime.
        LineageInvocationService.Reservation lineageReservation = null;
        if (access.internalService() && !ToolFaceRegistry.ACTION_READ.equals(face.actionClass())) {
            String runId = headers.getFirst("X-Chat-Run-Id");
            String runLocalToolCallId = canonicalToolCallIdFromHeader(headers);
            UUID mcpInvocationId = mcpInvocationService
                    .findAgentInvocation(runId, runLocalToolCallId).orElse(null);
            try {
                LineageInvocationService.ReservationDecision reservationDecision = lineageInvocationService.reserve(
                        runId, runLocalToolCallId, mcpInvocationId,
                        headers.getFirst("X-Originating-Tool-Call-Id"), toolName, body);
                switch (reservationDecision.kind()) {
                    case RESERVED -> lineageReservation = reservationDecision.reservation();
                    case NOT_LINEAGED -> { /* Existing non-checkpoint Runs keep their current behavior. */ }
                    case REPLAY_BLOCKED -> {
                        settleRejectedLineageInvocation(mcpInvocationId);
                        audit.record(sessionId, toolName, "lineage_invocation_replay_blocked",
                                "RECONCILIATION_REQUIRED");
                        return problem(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                                "Mutation result requires reconciliation");
                    }
                    case IDENTITY_CONFLICT -> {
                        settleRejectedLineageInvocation(mcpInvocationId);
                        audit.record(sessionId, toolName, "lineage_invocation_conflict",
                                "originating tool-call identity mismatch");
                        return problem(HttpStatus.CONFLICT, "LINEAGE_INVOCATION_CONFLICT",
                                "Tool-call identity conflicts with a prior mutation");
                    }
                }
            } catch (CpApiException e) {
                settleRejectedLineageInvocation(mcpInvocationId);
                throw e;
            }
        }

        if (cpOwnedAcquire) {
            // PLAN-0497 T2.1: gates above already ran the credential_use evaluation
            // (allow/ask on the extracted credential:<id> resource) and opened the
            // durable invocation — the handler now issues and delivers the lease.
            return dispatchCpOwnedAcquire(body, headers, sessionId, access, policySummary, lineageReservation);
        }

        if (cpOwnedSpawn) {
            return dispatchCpOwnedSpawn(body, headers, sessionId, access, spawnInvocation,
                    deferredApprovalGrantId, policySummary, lineageReservation);
        }

        if (cpOwnedSkillRead) {
            // PLAN-0628 M2b 收尾 A: validate the address form here, not inside the dispatch
            // handler. An invalid form must not open a dispatch attempt or touch the Run/service —
            // otherwise "qualified name" would still enter the dispatch path and be distinguishable
            // from the handler's own rejections.
            String skillId;
            try {
                skillId = extractSkillArgument(body);
            } catch (CpApiException e) {
                audit.record(sessionId, SKILL_READ_TOOL, "tool_error", e.getCode());
                return mcpJsonResponse(cpSkillReadErrorResult(body, e));
            }
            // PLAN-0628 M2b: the gates above already evaluated the `read` face (and skipped the
            // lineage reservation, which only applies to mutations) — the handler now resolves the
            // Run's frozen listing and returns current content.
            return dispatchCpOwnedSkillRead(body, headers, sessionId, access, policySummary,
                    lineageReservation, skillId);
        }

        if (cpOwnedGit) {
            // PLAN-0686 G8: argument validation happens here, before the dispatch attempt is
            // opened — an out-of-window `limit` or a non-string path must not look like a Runtime
            // failure, and must not touch the Runtime at all.
            GitToolArguments gitArguments;
            try {
                gitArguments = extractGitToolArguments(body, toolName);
            } catch (CpApiException e) {
                audit.record(sessionId, toolName, "tool_error", e.getCode());
                return cpToolErrorResponse(body, e.getCode());
            }
            return dispatchCpOwnedGit(body, headers, sessionId, access, wsId, toolName,
                    gitArguments, policySummary, lineageReservation);
        }

        boolean cpOwnedTeamTask = CP_MCP_SERVER_ID.equals(serverId)
                && CP_OWNED_TEAM_TASK_TOOLS.contains(toolName);
        if (cpOwnedTeamTask) {
            // task-188 MVP5: argument validation happens here, before the dispatch attempt is
            // opened — a missing taskId / action / expectedRevision or a wrong-typed argument
            // must read as a CP argument refusal (INVALID_ARGUMENTS), never as a board failure.
            TeamTaskToolArguments teamTaskArguments;
            try {
                teamTaskArguments = extractTeamTaskArguments(body, toolName);
            } catch (CpApiException e) {
                audit.record(sessionId, toolName, "tool_error", e.getCode());
                return cpToolErrorResponse(body, e.getCode());
            }
            return dispatchCpOwnedTeamTask(body, headers, sessionId, access, wsId, toolName,
                    teamTaskArguments, policySummary, lineageReservation);
        }

        // PLAN-0308 M1（spec S1/S2）：预算由 CP 唯一计算并下发；出站头只由 CP 写入，
        // 且先剥离上游同名头（信任边界）。此块位于 __system__ 分支之前——系统工具同样受管。
        String perCallRaw = headers.getFirst("X-Xihe-Tool-Timeout-Per-Call");
        Long perCallSeconds = null;
        if (perCallRaw != null && !perCallRaw.isBlank()) {
            perCallSeconds = toolTimeoutPolicy.parsePerCall(perCallRaw);
            if (perCallSeconds == null) {
                return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "per-call timeout must be a positive integer <= "
                                + ToolTimeoutPolicy.MAX_BUDGET_SECONDS);
            }
        }
        Integer configSeconds = toolTimeoutService.resolveConfigTimeoutSeconds(wsId, serverId, access.userId());
        ToolTimeoutPolicy.ToolWaits waits = toolTimeoutPolicy.resolve(
                perCallSeconds == null ? null : perCallSeconds.intValue(), configSeconds);
        HttpHeaders mutable = stripOutboundPolicyHeaders(headers);
        mutable.remove("X-Xihe-Tool-Timeout-Per-Call");
        mutable.set("X-Xihe-Tool-Timeout-S", String.valueOf(waits.runtimeSeconds()));
        mutable.set("X-Xihe-Tool-Timeout-Origin", waits.origin());
        // T3.4②（决策 #31）：输出上限授权（调用方只可收窄）；未配置时不下发该头。
        Long outputLimit = resolveConfigOutputLimit(wsId, access.userId());
        if (outputLimit != null) {
            mutable.set("X-Xihe-Tool-Output-Limit", String.valueOf(outputLimit));
        }
        headers = mutable;
        // PLAN-0308 M1 + PLAN-0407 T2.10（spec S2/S5.1）：三跳日志共用 LangChain tool
        // callback run_id; Agent and Runtime correlate through the canonical toolCallId.
        ForwardWait forwardWait = forwardWaitFor(waits, perCallSeconds);
        forwardWait = forwardWait.withIdentity(
                toolName, canonicalToolCallId(headers, body), headers.getFirst("X-Chat-Run-Id"));
        logger.info(
                "[LIFECYCLE] service=cp event=tool_timeout_budget tool={} toolCallId={} runId={}"
                        + " budget={}s valueOrigin={} cpWait={}s cpWaitSource={} cpOverriddenValue={} agentWait={}s outputLimit={} sessionId={}",
                toolName, idOrDash(forwardWait.toolCallId()), idOrDash(forwardWait.runId()),
                waits.runtimeSeconds(), waits.origin(), forwardWait.seconds(), forwardWait.source(),
                forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                waits.agentSeconds(),
                outputLimit == null ? "-" : outputLimit, sessionId);

        // PLAN-0373 T1.5 + 决策 #9（supersede #5 字面「全 tools/call」）：job 时限注入面
        // = 仅 start_background_process 每次覆写；其他工具（execute_command/web_fetch 等
        // 共享 timeout 键、remote MCP 严格 schema）完全不碰 body、不产 clamp 日志。
        // 注入点仍在 rewrite()/policy/approval 之后、路由分叉之前，且同时回写 body 与
        // rewritten 两变量，保证 job 工具三个出口携带同一覆写值：
        //   __system__ 转发原 body、remote 转发 rewritten 且在 forwardRemoteToRuntime
        //   重解析装 envelope、stdio 转发 rewritten。
        if (JOB_TIMEOUT_TOOL.equals(toolName)) {
            JobTimeoutConfig jobTimeout = resolveJobTimeoutConfig(wsId, access.userId());
            Long jobParam = extractJobTimeoutParam(body);
            long jobEffective = computeJobTimeoutValue(
                    jobParam, jobTimeout.defaultSecs(), jobTimeout.maxSecs());
            logger.info(
                    "[LIFECYCLE] service=cp event=job_timeout_clamp tool={} toolCallId={} runId={}"
                            + " param={} value={} valueOrigin={} max={} maxOrigin={} sessionId={}",
                    toolName, idOrDash(canonicalToolCallId(headers, body)),
                    idOrDash(headers.getFirst("X-Chat-Run-Id")),
                    jobParam == null ? "absent" : jobParam, jobEffective, jobTimeout.defaultOrigin(),
                    jobTimeout.maxSecs(), jobTimeout.maxOrigin(), sessionId);
            body = writeJobTimeoutArgument(body, jobEffective);
            rewritten = writeJobTimeoutArgument(rewritten, jobEffective);
        }

        if ("__system__".equals(serverId)) {
            return forwardToRuntime(wsId, null, body, headers, sessionId, access,
                    forwardWait, policySummary, lineageReservation);
        }

        // Policy already evaluated above for all tool types (including __system__).
        // Route by server type: remote or local (system).
        Optional<McpProxyCatalogService.RemoteServerView> remote = remoteServer(wsId, serverId);
        if (remote.isPresent()) {
            return forwardRemoteToRuntime(
                    wsId, remote.get(), rewritten, headers, sessionId, access,
                    forwardWait, policySummary, lineageReservation);
        }

        body = rewritten;
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access,
                forwardWait, policySummary, lineageReservation);
    }

    /**
     * PLAN-0583 T1.2（决策 #2/#3，I6）：`tools/call` 未命中的按工作区单飞重建。
     *
     * <p>三个判据同时成立才扇出，其余路径零额外请求：
     * <ol>
     *   <li>锁内双检——等待者可能已经是重建后的命中（`waiter_hit`）；</li>
     *   <li>同一映射世代只重建一次——目录刚重建过且名字仍缺席时直接放弃，抑制
     *       幻觉/误调工具名导致的「每次调用全量扇出 N 个 stdio + M 个 remote」（`skipped_same_epoch`）；</li>
     *   <li>重建复用 {@code tools/list} 的同一合并例程（别名粘滞、generation、`__system__` 条目全保留）。</li>
     * </ol>
     * 锁只覆盖「判定 + 一次扇出」，不引入固定等待；单次扇出时长仍受既有 `forwardTimeoutS` 约束。
     */
    private RebuildOutcome rebuildMappingOnMiss(
            String wsId, String toolName, HttpHeaders headers, String sessionId, AccessContext access) {
        long startedMs = System.currentTimeMillis();
        Object monitor = refreshMonitors.computeIfAbsent(wsId, key -> new Object());
        synchronized (monitor) {
            // 双检：持锁者刚完成重建时，等待者只读结果，不再扇出。
            Map<String, String> current = toolTimeoutService.mappingFor(wsId);
            String hit = current.get(toolName);
            if (hit != null) {
                logMappingRefresh(wsId, toolName, false, "waiter_hit", startedMs, null);
                return new RebuildOutcome(hit, false, null);
            }
            if (toolTimeoutService.rebuiltForCurrentEpoch(wsId)) {
                logMappingRefresh(wsId, toolName, false, "skipped_same_epoch", startedMs, null);
                return new RebuildOutcome(null, false, null);
            }
            MappingRefresh refresh = refreshToolMapping(wsId, TOOLS_LIST_PROBE_BODY, headers, sessionId,
                    access, current, new ArrayList<>());
            toolTimeoutService.markRebuiltForCurrentEpoch(wsId);
            Map<String, String> rebuilt = toolTimeoutService.mappingFor(wsId);
            String rebuiltHit = rebuilt.get(toolName);
            logMappingRefresh(wsId, toolName, true,
                    rebuiltHit == null ? "absent_after_refresh" : "routed", startedMs, refresh);
            return new RebuildOutcome(rebuiltHit, true, refresh.failure());
        }
    }

    /** PLAN-0583 T1.3（设计 §2.6）：未命中重建的结构化取证行，M2/E2E 断言的唯一入口。 */
    private void logMappingRefresh(String wsId, String toolName, boolean rebuilt, String outcome,
                                   long startedMs, MappingRefresh refresh) {
        logger.info("[LIFECYCLE] service=cp event=tool_map_refresh wsId={} tool={} rebuilt={} outcome={}"
                        + " durationMs={} epoch={} generation={} stdio={} stdioFailed={} remoteFailed={}"
                        + " dependency={}",
                wsId, toolName, rebuilt, outcome, System.currentTimeMillis() - startedMs,
                toolTimeoutService.mappingEpoch(wsId),
                refresh == null ? 0L : refresh.generation(),
                refresh == null ? 0 : refresh.stdioMerged(),
                refresh == null ? 0 : refresh.stdioFailed(),
                refresh == null ? 0 : refresh.remoteFailed(),
                refresh == null || refresh.failure() == null
                        ? "-" : refresh.failure().dependency() + ":" + refresh.failure().reason());
    }

    private ResponseEntity<String> dispatchCpOwnedSpawn(
            String body, HttpHeaders headers, String sessionId, AccessContext access,
            ChatSubmissionService.SpawnInvocation invocation, String approvalGrantId, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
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
            responseBody = cpToolResult(body, output, null);
            audit.record(sessionId, SPAWN_AGENT_TOOL, "allow",
                    "childRunId=" + child.runId() + " childSessionId=" + child.sessionId());
        } catch (CpApiException e) {
            responseBody = cpToolResult(body, null, e.getCode());
            audit.record(sessionId, SPAWN_AGENT_TOOL, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=spawn_mcp_dispatch_failed sessionId={} runId={} invocationId={} failureType={}",
                    sessionId, invocation.parentRunId(), invocation.mcpInvocationId(),
                    e.getClass().getSimpleName(), e);
            responseBody = cpToolResult(body, null, ToolRefusalCodes.SPAWN_EXECUTION_FAILED);
            audit.record(sessionId, SPAWN_AGENT_TOOL, "tool_error", ToolRefusalCodes.SPAWN_EXECUTION_FAILED);
        }

        finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    private ResponseEntity<String> cpToolErrorResponse(String body, String code) {
        return mcpJsonResponse(cpToolResult(body, null, code));
    }

    /**
     * task-188 MVP5: CP-owned dispatch for the four team_task_* tools.
     *
     * <p>The outer MCP gate already evaluated the TEAM_TASK_MANAGE face through the normal grant
     * path (no role special-casing — the face lookup is the authorization); the service entry then
     * re-checks the same atom through its own grant path and applies the row-local rules
     * (ownership, creator lineage, advisory CAS). Identity is the calling session's: the board is
     * keyed by the tree root resolved from the X-Session-Id context (DelegationChainWalker), and
     * the session owner is the grant principal — the same resolution every internal MCP mouth
     * uses, no new identity mechanism. structuredContent is the canonical TeamTaskView wire row
     * (15 fields) for create/get/update and a tasks array for list, so the Agent adapter shares
     * one shape with the UI read face.</p>
     */
    private ResponseEntity<String> dispatchCpOwnedTeamTask(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String wsId,
            String toolName, TeamTaskToolArguments arguments, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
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
            responseBody = cpToolResult(body, output, null);
            audit.record(sessionId, toolName, "allow",
                    "sessionId=" + callerSessionId + " taskId=" + arguments.taskId());
        } catch (CpApiException e) {
            responseBody = cpToolResult(body, null, e.getCode());
            audit.record(sessionId, toolName, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=team_task_dispatch_failed sessionId={} tool={} failureType={}",
                    sessionId, toolName, e.getClass().getSimpleName(), e);
            responseBody = cpToolResult(body, null, "TEAM_TASK_DISPATCH_FAILED");
            audit.record(sessionId, toolName, "tool_error", "TEAM_TASK_DISPATCH_FAILED");
        }
        finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    /** The extracted and type-checked arguments of one team_task_* call (null = absent). */
    private record TeamTaskToolArguments(
            String taskId, String action, Long expectedRevision,
            String ownerSessionId, String subject, String description, String status,
            List<String> blockedBy, List<String> writeScopes) {
    }

    /**
     * task-188 MVP5: validate the arguments of one team_task_* call before any dispatch is opened.
     * A missing / wrongly-typed required argument is INVALID_ARGUMENTS (the MCP-layer convention
     * the sibling CP-owned tools use); service-level validation (subject length, action enum,
     * dependency closure) stays in TeamTaskService and answers with its own frozen codes.
     */
    private TeamTaskToolArguments extractTeamTaskArguments(String body, String toolName) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode args = root.path("params").path("arguments");
            if (!args.isObject() && !args.isMissingNode()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        toolName + " arguments must be a JSON object");
            }
            TeamTaskToolArguments extracted = new TeamTaskToolArguments(
                    optionalText(args, "taskId", toolName),
                    optionalText(args, "action", toolName),
                    requiredRevision(args, toolName),
                    optionalText(args, "ownerSessionId", toolName),
                    optionalText(args, "subject", toolName),
                    optionalText(args, "description", toolName),
                    optionalText(args, "status", toolName),
                    optionalStringList(args, "blockedBy", toolName),
                    optionalStringList(args, "writeScopes", toolName));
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

    private static String optionalText(JsonNode args, String key, String toolName) {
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

    private static Long requiredRevision(JsonNode args, String toolName) {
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

    private static List<String> optionalStringList(JsonNode args, String key, String toolName) {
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

    /**
     * PLAN-0497 T2.1 (contract: 0497 design §方案 2, I1/I2/I5/I6): CP-owned dispatch
     * for {@code acquire_credential} — the gates above already performed the
     * credential_use evaluation, the optional ask branch and the durable invocation
     * open; this handler binds the run/session context, issues the single-use lease
     * (tier/status/revision fences inside {@link CredentialLeaseService#acquire})
     * and returns the plaintext exactly once in the MCP content. The value never
     * enters the audit stream, the dispatch ledger (verdict only) or any durable
     * projection — the Agent keeps it out of model history per
     * {@code spec/agent/context-tool.md} rule 5.
     */
    private ResponseEntity<String> dispatchCpOwnedAcquire(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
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
            CredentialLeaseService.AcquiredCredential acquired = credentialLeaseService.acquire(
                    credentialId, principalId, access.applicationSessionId(), runId, access.workspaceId());
            responseBody = cpToolResult(body, Map.of(
                    "value", acquired.plaintext(),
                    "expiresAt", acquired.expiresAt().toString(),
                    "leaseId", acquired.leaseId()), null);
            // Identifiers only — never the value (0497 I5).
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "allow",
                    "credentialId=" + credentialId + " leaseId=" + acquired.leaseId());
        } catch (CpApiException e) {
            responseBody = cpToolResult(body, null, e.getCode());
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "tool_error", e.getCode());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=credential_acquire_failed sessionId={} failureType={}",
                    sessionId, e.getClass().getSimpleName(), e);
            responseBody = cpToolResult(body, null, ToolRefusalCodes.ACQUIRE_EXECUTION_FAILED);
            audit.record(sessionId, ACQUIRE_CREDENTIAL_TOOL, "tool_error", ToolRefusalCodes.ACQUIRE_EXECUTION_FAILED);
        }
        finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    /** PLAN-0497 T2.1: {@code params.arguments.credentialId} must be a non-blank id. */
    private String extractCredentialIdArgument(String body) {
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

    /**
     * PLAN-0628 M2b: CP-owned dispatch for {@code skill_read}.
     *
     * <p>The whole authorization decision is delegated: {@link com.cc01cc.p.xihe.cp.skill.SkillReadService}
     * treats the Run's frozen {@code skills_snapshot} as the read credential (a Run may read exactly
     * the skills it was admitted with) and then returns <b>current</b> content plus the difference
     * between the two facts. Keeping the decision there rather than here is what stops the MCP tool
     * and the public skill API from growing two different ideas of "visible".</p>
     *
     * <p><b>No {@code TenantContext} is fabricated anywhere in this path.</b> The MCP logical entry
     * point has no HTTP request context (DEV-016), so {@code SkillAccessGuard}/{@code SkillLibraryService}
     * are deliberately not used: they resolve the caller from {@code TenantContext}, and populating
     * it here would be forging an authorization input. The legacy fallback instead calls the same
     * scope resolution with explicit principal/user/workspace arguments — reuse through arguments,
     * not through a faked request.</p>
     */
    private ResponseEntity<String> dispatchCpOwnedSkillRead(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String policySummary,
            LineageInvocationService.Reservation lineageReservation, String skillId) {
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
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
                            uuidOrNull(principalId), skillId));
            responseBody = cpToolResult(body, read.toMap(), null);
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
        finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    /**
     * PLAN-0686 G8: CP-owned dispatch for {@code git_status} / {@code git_diff} / {@code git_log}.
     *
     * <p>CP does no git work here — {@code git_status} calls exactly the client method the public
     * workspace read uses ({@code RuntimeCheckpointClient.workspaceGitStatus}, spec §3.5), and the
     * other two call the Runtime reads G8 opened. What CP owns is the <b>failure shape</b>, because
     * a read tool that answers "nothing" when its dependency is down is worse than one that fails:</p>
     *
     * <ul>
     *   <li><b>Runtime unreachable / timed out</b> → the same {@code RUNTIME_UNAVAILABLE} 503
     *       dependency problem every other Runtime read returns ({@code dependency=runtime},
     *       {@code reason=unreachable}, retryable). It must never degrade to an empty diff/log.</li>
     *   <li><b>Runtime answered and refused</b> (git missing / too old / failed / unknown
     *       workspace) → an {@code isError} tool-result carrying the Runtime's own {@code reason}.
     *       A tool-result rather than an HTTP error because the model is the consumer of that
     *       reason, and the reason vocabulary belongs to the Runtime — no new
     *       {@code ToolRefusalCodes} entry, since nothing here is a CP refusal.</li>
     *   <li><b>Runtime rejected the arguments</b> (400) → {@code INVALID_ARGUMENTS} tool-result.</li>
     *   <li><b>Not a repository</b> is not a failure at all: {@code isRepository=false} rides a
     *       normal success result.</li>
     * </ul>
     */
    private ResponseEntity<String> dispatchCpOwnedGit(
            String body, HttpHeaders headers, String sessionId, AccessContext access, String wsId,
            String toolName, GitToolArguments arguments, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
        RuntimeCheckpointClient.Outcome outcome;
        Map<String, Object> output = null;
        String reason = null;
        if (GIT_STATUS_TOOL.equals(toolName)) {
            RuntimeCheckpointClient.GitStatusResult result =
                    runtimeCheckpointClient.workspaceGitStatus(wsId);
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = gitStatusOutput(result);
            }
        } else if (GIT_DIFF_TOOL.equals(toolName)) {
            RuntimeCheckpointClient.GitDiffResult result =
                    runtimeCheckpointClient.workspaceGitDiff(wsId, arguments.paths());
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = gitDiffOutput(result);
            }
        } else {
            RuntimeCheckpointClient.GitLogResult result = runtimeCheckpointClient.workspaceGitLog(
                    wsId, arguments.limit(), arguments.paths(), arguments.range());
            outcome = result.outcome();
            reason = result.reason();
            if (outcome == RuntimeCheckpointClient.Outcome.OK) {
                output = gitLogOutput(result);
            }
        }
        if (outcome == RuntimeCheckpointClient.Outcome.TRANSPORT) {
            DependencyFailure failure = dependencyFailure("runtime", "unreachable", true);
            audit.record(sessionId, toolName, "dependency_unavailable", "runtime:unreachable");
            finishMcpDispatchAttempt(dispatch, failure.status().value(), failure.code(), null);
            return dependencyProblem(failure);
        }
        String responseBody;
        if (outcome == RuntimeCheckpointClient.Outcome.OK) {
            responseBody = cpToolResult(body, output, null);
            // Shape facts only — the patch body and commit subjects never enter the audit stream.
            audit.record(sessionId, toolName, "allow", "isRepository=" + output.get("isRepository")
                    + " truncated=" + output.getOrDefault("truncated", false));
        } else {
            String code = outcome == RuntimeCheckpointClient.Outcome.INVALID_REQUEST
                    ? "INVALID_ARGUMENTS" : null;
            responseBody = cpGitToolErrorResult(body, code, reason);
            audit.record(sessionId, toolName, "tool_error", reason);
        }
        finishMcpDispatchAttempt(dispatch, 200, null, responseBody);
        return mcpJsonResponse(responseBody);
    }

    /**
     * PLAN-0686 G8: the Git tools' failure envelope — {@code isError=true} plus the Runtime's own
     * {@code reason} in the structured content and in the model-visible text, so "git unavailable"
     * can never be read as "no changes". {@code code} appears only when CP itself rejected the call
     * (argument validation); it is a literal, never a new {@code ToolRefusalCodes} entry.
     */
    private String cpGitToolErrorResult(String requestBody, String code, String reason) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", objectMapper.valueToTree(readJsonRpcId(requestBody)));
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

    private static Map<String, Object> gitStatusOutput(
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

    private static Map<String, Object> gitDiffOutput(RuntimeCheckpointClient.GitDiffResult result) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("isRepository", result.isRepository());
        output.put("patch", result.patch());
        output.put("truncated", result.truncated());
        output.put("patchBytes", result.patchBytes());
        return output;
    }

    private static Map<String, Object> gitLogOutput(RuntimeCheckpointClient.GitLogResult result) {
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

    /**
     * PLAN-0686 G8: parse and validate the Git tools' arguments before any dispatch attempt is
     * opened. The Runtime would also reject these, but a 400 round trip through the Runtime for a
     * malformed `limit` is both slower and indistinguishable from "the Runtime refused the read".
     */
    private GitToolArguments extractGitToolArguments(String body, String toolName) {
        JsonNode arguments;
        try {
            arguments = objectMapper.readTree(body).path("params").path("arguments");
        } catch (JsonProcessingException e) {
            throw gitInvalidArguments("Tool arguments must be valid JSON", e);
        }
        if (!arguments.isObject() && !arguments.isMissingNode()) {
            throw gitInvalidArguments("Tool arguments must be a JSON object", null);
        }
        if (GIT_STATUS_TOOL.equals(toolName)) {
            return new GitToolArguments(List.of(), GIT_LOG_DEFAULT_LIMIT, null);
        }
        List<String> paths = extractGitPaths(arguments);
        if (GIT_DIFF_TOOL.equals(toolName)) {
            return new GitToolArguments(paths, GIT_LOG_DEFAULT_LIMIT, null);
        }
        return new GitToolArguments(paths, extractGitLimit(arguments), extractGitRange(arguments));
    }

    private static List<String> extractGitPaths(JsonNode arguments) {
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

    private static int extractGitLimit(JsonNode arguments) {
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

    private static String extractGitRange(JsonNode arguments) {
        JsonNode range = arguments.path("range");
        if (range.isMissingNode() || range.isNull()) {
            return null;
        }
        if (!range.isTextual() || range.textValue().isBlank()) {
            throw gitInvalidArguments("range must be a non-empty commit range", null);
        }
        return range.textValue();
    }

    private static CpApiException gitInvalidArguments(String detail, Throwable cause) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS", detail, cause);
    }

    /**
     * PLAN-0628 M2b 收尾 A: {@code params.arguments.skill} must be the canonical uuid shown as
     * {@code skillId} in this run's listing.
     *
     * <p>This validation lives at the tool boundary, before {@code dispatchCpOwnedSkillRead}, so a
     * qualified name cannot become a second address form that bypasses a policy rule written
     * against {@code skill:<uuid>}. The listing already carries the id, so the model never has to
     * guess one.</p>
     */
    private String extractSkillArgument(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode skill = root.path("params").path("arguments").path("skill");
            if (!skill.isTextual() || skill.textValue().isBlank()) {
                throw invalidSkillArgument();
            }
            return SkillReadService.requireSkillIdArgument(skill.textValue()).toString();
        } catch (JsonProcessingException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    SkillReadService.INVALID_ARGUMENTS,
                    "Tool arguments must be valid JSON", e);
        }
    }

    private static CpApiException invalidSkillArgument() {
        return new CpApiException(HttpStatus.BAD_REQUEST, SkillReadService.INVALID_ARGUMENTS,
                "skill_read requires the skill's uuid — use the skillId shown for this run's "
                        + "skill listing; qualified names and bare names are not accepted");
    }

    /**
     * PLAN-0628 M2b: the tool-error envelope for {@code skill_read}.
     *
     * <p>Deliberately richer than {@link #cpToolResult}'s {@code "Tool error: <code>"}: the three
     * absence paths (invisible / not bound to this Run / nonexistent) must be <b>byte-identical</b>,
     * and {@code code} alone is not enough — a differing {@code detail} would re-open the existence
     * oracle the shared code closed (design §2.5, Lead 2026-11-03). Carrying code, detail and the
     * model-visible text in one shape makes that identity something a test can actually assert.</p>
     */
    private String cpSkillReadErrorResult(String requestBody, CpApiException failure) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", objectMapper.valueToTree(readJsonRpcId(requestBody)));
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

    private String cpToolResult(String requestBody, Map<String, Object> output, String errorCode) {
        return cpToolResult(objectMapper, requestBody, output, errorCode);
    }

    /**
     * PLAN-0649 M2 (T2.1): the tool-result envelope builder, extracted so the wire shape is
     * unit-testable without a Spring context. Every CP-owned tool call site (spawn / acquire /
     * generic {@code cpToolErrorResponse}) funnels through this one method.
     */
    static String cpToolResult(ObjectMapper mapper, String requestBody, Map<String, Object> output,
                               String errorCode) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", mapper.valueToTree(readJsonRpcId(mapper, requestBody)));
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

    private ResponseEntity<String> mcpJsonResponse(String body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header("MCP-Protocol-Version", STATELESS_PROTOCOL_VERSION)
                .body(body);
    }

    /**
     * PLAN-0510 A类修复：把 Runtime remote-mcp 的裸 MCP {@code result} 本体包装成 Agent 侧
     * JSON-RPC 2.0 响应（回显调用方 {@code id}），并补齐 2026-07-28 必填的
     * {@code resultType}（缺省按 {@code complete}；SDK 对该字段做严格校验）。
     * 已是 JSON-RPC 消息或非 2xx 的正文原样返回。
     */
    private String jsonRpcEnvelope(int status, String requestBody, String upstreamBody) {
        if (status < 200 || status >= 300 || upstreamBody == null || upstreamBody.isBlank()) {
            return upstreamBody;
        }
        try {
            JsonNode parsed = objectMapper.readTree(upstreamBody);
            if (!parsed.isObject() || parsed.has("jsonrpc")) {
                return upstreamBody;
            }
            ObjectNode result = (ObjectNode) parsed;
            if (!result.has("resultType")) {
                // Spec 2026-07-28: modern `Result.resultType` is required (servers MUST include it).
                result.put("resultType", "complete");
            }
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("jsonrpc", "2.0");
            envelope.set("id", objectMapper.valueToTree(readJsonRpcId(requestBody)));
            envelope.set("result", result);
            return envelope.toString();
        } catch (Exception e) {
            logger.debug("Remote MCP body is not a JSON result to envelope: {}", e.getMessage());
            return upstreamBody;
        }
    }

    /**
     * 一次 tools/call 转发的等待署名（spec S5）。
     *
     * @param seconds  本跳生效等待秒数
     * @param source   {@code env}（本跳 ENV 显式，压制派生值）| {@code cp}（用派生值 B+2）
     * @param valueOrigin 预算的性质（per-call | config）
     * @param overriddenValue 本跳被忽略的值（ENV 生效时 = 派生值；per-call 压制 ENV 时 = ENV 值）
     */
    record ForwardWait(
            long seconds, String source, String valueOrigin, Long overriddenValue,
            String toolName, String toolCallId, String runId) {

        ForwardWait withIdentity(String toolName, String toolCallId, String runId) {
            return new ForwardWait(seconds, source, valueOrigin, overriddenValue, toolName, toolCallId, runId);
        }
    }

    private static String idOrDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    /** CP 本跳 ENV 是否显式设置（`XIHE_MCP_FORWARD_TIMEOUT_S` / 同名配置项）。 */
    private boolean forwardEnvExplicit() {
        return environment != null
                && environment.containsProperty("xihe.mcp.forward-timeout-s");
    }

    /**
     * CP 自用转发等待（三条判断，决策 #27）：per-call 存在 → 用派生值（ENV 被压制）；
     * 否则本跳 ENV 显式 → 用 ENV（压制派生值）；否则用派生值 B+2。
     */
    private ForwardWait forwardWaitFor(ToolTimeoutPolicy.ToolWaits waits, Long perCallSeconds) {
        boolean perCall = perCallSeconds != null && perCallSeconds > 0;
        boolean envExplicit = forwardEnvExplicit() && forwardTimeoutS > 0;
        if (perCall) {
            return new ForwardWait(waits.cpSeconds(), "cp", waits.origin(),
                    envExplicit ? forwardTimeoutS : null, null, null, null);
        }
        if (envExplicit) {
            return new ForwardWait(forwardTimeoutS, "env", waits.origin(), waits.cpSeconds(),
                    null, null, null);
        }
        return new ForwardWait(waits.cpSeconds(), "cp", waits.origin(), null, null, null, null);
    }

    /**
     * 输出上限授权（决策 #31②）：config 键 {@code agent-runtime.toolOutputLimitBytes}；
     * 未配置 → null（不下发头，Runtime 侧沿用调用方值 / 沙盒默认）。
     */
    private Long resolveConfigOutputLimit(String wsId, String userId) {
        try {
            String raw = configService.resolve(
                    ToolTimeoutPolicy.SYSTEM_TOOL_DOMAIN,
                    ToolTimeoutPolicy.OUTPUT_LIMIT_KEY,
                    uuidOrNull(userId),
                    uuidOrNull(wsId));
            return toolTimeoutPolicy.parsePositiveLong(raw);
        } catch (Exception e) {
            logger.warn("tool output limit config unavailable: {}", e.getMessage());
            return null;
        }
    }

    /** PLAN-0373 job 时限配置解析结果 + 各键四级来源（env/workspace/user/instance/default）。 */
    record JobTimeoutConfig(long defaultSecs, long maxSecs, String defaultOrigin, String maxOrigin) {}

    /**
     * PLAN-0373 T1.3/T1.5：按 ConfigService 四级解析链读取 job-policy 默认值与硬上限
     * （env 覆盖优先，决策 #7/#8）；解析失败回落代码默认并署名 {@code default}。
     */
    private JobTimeoutConfig resolveJobTimeoutConfig(String wsId, String userId) {
        UUID user = uuidOrNull(userId);
        UUID ws = uuidOrNull(wsId);
        String defaultRaw;
        String maxRaw;
        try {
            defaultRaw = configService.resolve(JOB_POLICY_DOMAIN, JOB_DEFAULT_TIMEOUT_KEY, user, ws);
            maxRaw = configService.resolve(JOB_POLICY_DOMAIN, JOB_MAX_TIMEOUT_KEY, user, ws);
        } catch (Exception e) {
            logger.warn("job timeout config unavailable, falling back to code defaults: {}",
                    e.getMessage());
            return new JobTimeoutConfig(JOB_CODE_DEFAULT_TIMEOUT_SECS,
                    JOB_CODE_MAX_TIMEOUT_SECS, "default", "default");
        }
        long defaultSecs = parseJobTimeoutSeconds(
                defaultRaw, JOB_CODE_DEFAULT_TIMEOUT_SECS, JOB_DEFAULT_TIMEOUT_KEY);
        long maxSecs = parseJobTimeoutSeconds(
                maxRaw, JOB_CODE_MAX_TIMEOUT_SECS, JOB_MAX_TIMEOUT_KEY);
        return new JobTimeoutConfig(defaultSecs, maxSecs,
                jobTimeoutOrigin(JOB_DEFAULT_TIMEOUT_KEY, user, ws),
                jobTimeoutOrigin(JOB_MAX_TIMEOUT_KEY, user, ws));
    }

    /** 配置字符串 → 秒数；空/非法/负值告警一次并回落代码默认（schema 侧已拦常规非法写入）。 */
    private long parseJobTimeoutSeconds(String raw, long fallback, String key) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value < 0) {
                logger.warn("job timeout config {}={} is negative; falling back to {}",
                        key, value, fallback);
                return fallback;
            }
            return value;
        } catch (NumberFormatException e) {
            logger.warn("job timeout config {}={} is not a number; falling back to {}",
                    key, raw, fallback);
            return fallback;
        }
    }

    /**
     * 单键来源回填（P4 四级：env / workspace / instance / 默认；user 层镜像解析链但
     * job-policy 不在 USER_WRITABLE，实际不可达）——与 {@code ConfigService.resolve}
     * 的判定顺序一致，用于 job_timeout_clamp 日志署名。
     */
    private String jobTimeoutOrigin(String key, UUID userId, UUID ws) {
        try {
            if (configService.envOverriddenKeys(JOB_POLICY_DOMAIN).contains(key)) {
                return "env";
            }
            if (ws != null
                    && configService.layerEntries("workspace", JOB_POLICY_DOMAIN, null, ws)
                            .containsKey(key)) {
                return "workspace";
            }
            if (userId != null
                    && configService.layerEntries("user", JOB_POLICY_DOMAIN, userId, null)
                            .containsKey(key)) {
                return "user";
            }
            if (configService.layerEntries("instance", JOB_POLICY_DOMAIN, null, null)
                    .containsKey(key)) {
                return "instance";
            }
        } catch (Exception e) {
            logger.warn("job timeout origin unavailable for {}: {}", key, e.getMessage());
        }
        return "default";
    }

    /**
     * PLAN-0373 P2 钳制矩阵（决策 #2/#8，纯函数供单测）：
     * 未传/负值 → 默认（上限已设时 {@code min(默认, 上限)}，保住硬上限不变式）；
     * {@code >0} → {@code min(参数, 上限)}（上限 0 = 不钳）；显式 {@code 0} → 钳到上限
     * （上限 0 时 = 0 = 不限，即决策 #8「上限未设」语义）。
     */
    static long computeJobTimeoutValue(Long paramSecs, long defaultSecs, long maxSecs) {
        if (paramSecs == null || paramSecs < 0) {
            return maxSecs > 0 ? Math.min(defaultSecs, maxSecs) : defaultSecs;
        }
        if (paramSecs == 0L) {
            return maxSecs;
        }
        return maxSecs > 0 ? Math.min(paramSecs, maxSecs) : paramSecs;
    }

    /** 从原始 tools/call body 提取模型参数 {@code timeout}（缺失/非数值 → null）。 */
    private Long extractJobTimeoutParam(String body) {
        try {
            JsonNode args = objectMapper.readTree(body).path("params").path("arguments");
            if (!args.isObject()) {
                return null;
            }
            JsonNode node = args.path("timeout");
            if (node.isNumber()) {
                return node.asLong();
            }
            if (node.isTextual()) {
                try {
                    return Long.parseLong(node.asText().trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract job timeout param: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 把覆写值写回 {@code params.arguments.timeout} 并重序列化；解析失败或形状不符时
     * 原样返回（不阻断派发，job_timeout_clamp 日志已记录生效值）。
     */
    private String writeJobTimeoutArgument(String payload, long value) {
        try {
            JsonNode parsed = objectMapper.readTree(payload);
            JsonNode paramsNode = parsed.get("params");
            if (!(paramsNode instanceof ObjectNode params)) {
                return payload;
            }
            JsonNode argsNode = params.get("arguments");
            ObjectNode args;
            if (argsNode instanceof ObjectNode existing) {
                args = existing;
            } else if (argsNode == null || argsNode.isNull() || argsNode.isMissingNode()) {
                args = objectMapper.createObjectNode();
                params.set("arguments", args);
            } else {
                logger.warn("tools/call arguments is not an object; skipping job timeout override");
                return payload;
            }
            args.put("timeout", value);
            return parsed.toString();
        } catch (Exception e) {
            logger.warn("Job timeout override failed, forwarding unchanged: {}", e.getMessage());
            return payload;
        }
    }

    private static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * PLAN-0308 M2（决策 #34②）：把 Runtime 的 SSE 应答解包为纯 JSON。
     *
     * <p>MCP streamable-HTTP 允许服务端以 SSE 帧应答 POST；本代理是同步请求/响应代理，
     * 向下游只呈现 JSON，使调用方（Python SDK 1.x）走最简单的 JSON 路径，
     * 不触发 SSE 解析、Last-Event-ID 与事件重放语义（该语义是本 PLAN 实测挂起的成因）。
     * 非 SSE 应答原样返回；多事件流取其中最后一个 JSON-RPC 响应/错误。
     */
    private String unwrapSseToJson(String body) {
        if (body == null || body.isBlank() || !body.stripLeading().startsWith("data:")) {
            return body;
        }
        String candidate = null;
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("data:")) {
                continue;
            }
            String payload = trimmed.substring("data:".length()).trim();
            if (payload.isEmpty()) {
                continue;
            }
            try {
                JsonNode node = objectMapper.readTree(payload);
                if (node.has("result") || node.has("error")) {
                    candidate = payload;
                }
            } catch (Exception e) {
                logger.debug("Ignoring non-JSON SSE data line: {}", e.getMessage());
            }
        }
        if (candidate == null) {
            logger.warn("SSE response without a JSON-RPC result/error payload; returning raw body");
            return body;
        }
        return candidate;
    }

    /** 剥离上游传入的 CP 出站策略头（信任边界 spec S2.2 规则 5；只保留 CP 写入的值）。 */    private static HttpHeaders stripOutboundPolicyHeaders(HttpHeaders headers) {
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

    /** 把 CP 计算好的出站策略头附到 Runtime 转发请求上（入站头不会到达此处，见 proxy()）。 */
    private static void copyOutboundPolicyHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        for (String headerName : OUTBOUND_POLICY_HEADERS) {
            String value = headers.getFirst(headerName);
            if (value != null && !value.isBlank()) {
                builder.header(headerName, value);
            }
        }
    }

    private ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access, (ForwardWait) null, null);
    }

    private ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access, forwardWait, null);
    }

    private ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary) {
        return forwardToRuntime(wsId, serverId, body, headers, sessionId, access,
                forwardWait, policySummary, null);
    }

    private ResponseEntity<String> forwardToRuntime(
            String wsId, String serverId, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        long waitSeconds = forwardWait == null
                ? forwardTimeoutS
                : (forwardWait.seconds() > 0 ? forwardWait.seconds() : forwardTimeoutS);
        long startedMs = System.currentTimeMillis();
        McpDispatch dispatch = null;
        try {
            // PLAN-242 M2: McpServer rows win over stdio config keys. A serverId
            // present in the table is a remote MCP server, never a bridge.
            if (serverId != null) {
                Optional<McpProxyCatalogService.RemoteServerView> remote = remoteServer(wsId, serverId);
                if (remote.isPresent()) {
                    return forwardRemoteToRuntime(
                            wsId, remote.get(), body, headers, sessionId, access,
                            forwardWait, policySummary, lineageReservation);
                }
            }
            dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
            attachPolicySummary(dispatch, policySummary);
            String path;
            if (serverId == null) {
                path = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
            } else {
                path = "/internal/v1/runtime/workspaces/" + wsId + "/mcp/stdio/" + serverId;
            }

            // PLAN-0308 M2（决策 #34）：上游按 MCP 规范**同时**声明两种 Accept
            // （rmcp 对只声明 application/json 的请求回 406 Not Acceptable），
            // 但下游由 CP 把 SSE 应答解包成纯 JSON（unwrapSseToJson）——调用方只见 JSON，
            // 不触发 SSE 解析与可恢复（Last-Event-ID）语义；协议会话亦不下发/不转发。
            var requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(runtimeBaseUrl + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", STATELESS_PROTOCOL_VERSION)
                .header("Authorization", "Bearer " + runtimeServiceToken);

            requestBuilder.header("X-Workspace-Id", wsId);
            copyDomainCorrelationHeaders(headers, requestBuilder);
            copyOutboundPolicyHeaders(headers, requestBuilder);
            String outboundToolCallId = dispatch == null ? null : dispatch.toolCallId();
            if (outboundToolCallId == null) {
                outboundToolCallId = canonicalToolCallId(headers, body);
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

            String requestMethod = extractMethod(body);
            if (requestMethod != null && !requestMethod.isEmpty()) {
                requestBuilder.header("Mcp-Method", requestMethod);
            }
            if ("tools/call".equals(requestMethod)) {
                String toolName = extractToolName(body);
                if (toolName != null && !toolName.isEmpty()) {
                    requestBuilder.header("Mcp-Name", toolName);
                }
            }

            HttpRequest forwardRequest = requestBuilder
                .POST(HttpRequest.BodyPublishers.ofString(normalizeRuntimeBody(body, STATELESS_PROTOCOL_VERSION)))
                .timeout(Duration.ofSeconds(waitSeconds > 0 ? waitSeconds : 30))
                .build();

            HttpResponse<String> response = httpClient.send(forwardRequest, HttpResponse.BodyHandlers.ofString());

            // 决策 #34②：下游只见 JSON——SSE 应答在此解包（客户端不接触 SSE 帧与可恢复语义）。
            String responseBody = unwrapSseToJson(response.body());
            boolean unwrapped = responseBody != response.body();

            finishMcpDispatchAttempt(dispatch, response.statusCode(), null, responseBody);
            recordJobState(dispatch, wsId, headers, sessionId, access, body, responseBody);

            audit.record(sessionId, extractMethod(body), "allow", responseBody);

            HttpHeaders responseHeaders = new HttpHeaders();
            // 决策 #34：不再签发/回传 mcp-session-id（无会话语义），也不回传可恢复相关头。
            String contentType = unwrapped
                    ? MediaType.APPLICATION_JSON_VALUE
                    : response.headers().firstValue("content-type").orElse(MediaType.APPLICATION_JSON_VALUE);
            responseHeaders.set("Content-Type", contentType);
            // task-785: the response header must echo the version carried by THIS body.
            // `initialize` negotiates `2025-11-25` (the 2026-07-28 generation has no
            // handshake), while `server/discover` advertises `2026-07-28`; a fixed
            // generation constant made the header contradict the body.
            String negotiatedVersion = negotiatedProtocolVersion(responseBody);
            responseHeaders.set("MCP-Protocol-Version",
                    negotiatedVersion != null ? negotiatedVersion : STATELESS_PROTOCOL_VERSION);
            if (forwardWait != null) {
                // 转发结果署名的“下游”侧：状态码由 Runtime 给出（spec S5.1 的 origin 仅标注到界方）。
                logger.info(
                        "[LIFECYCLE] service=cp event=tool_forward_result tool={} toolCallId={} runId={}"
                                + " outcome={} status={} durationMs={} origin={}",
                        idOrDash(forwardWait.toolName()), idOrDash(forwardWait.toolCallId()),
                        idOrDash(forwardWait.runId()),
                        response.statusCode() >= 400 ? "error" : "ok", response.statusCode(),
                        System.currentTimeMillis() - startedMs,
                        response.statusCode() >= 400 ? "downstream" : "-");
            }
            return new ResponseEntity<>(responseBody, responseHeaders, HttpStatus.valueOf(response.statusCode()));

        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // A transport failure after dispatch cannot prove whether the tool ran.
            finishMcpDispatchAttempt(dispatch, 502, "MCP_FORWARD_UNKNOWN", null);
            DependencyFailure failure = classifyTransportFailure("runtime", e);
            if (forwardWait != null) {
                boolean timeout = "timeout".equals(failure.reason());
                logger.error(
                        "[LIFECYCLE] service=cp event={} layer=cp_forward tool={} toolCallId={} runId={}"
                                + " effectiveSeconds={} source={} valueOrigin={} overriddenValue={} origin={} error={}",
                        timeout ? "tool_forward_timeout" : "tool_forward_failed",
                        idOrDash(forwardWait.toolName()), idOrDash(forwardWait.toolCallId()),
                        idOrDash(forwardWait.runId()), forwardWait.seconds(), forwardWait.source(),
                        forwardWait.valueOrigin(),
                        forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                        timeout ? "self" : "unknown", e.getMessage());
            }
            logger.error("MCP forward failed: wsId={} serverId={} method={} reason={}",
                    wsId, serverId, extractMethod(body), failure.reason(), e);
            audit.record(sessionId, extractMethod(body), "error", failure.reason());
            return dependencyProblem(failure);
        }
    }

    /**
     * Synchronize start/get/cancel tool results to the owning Workspace Job row.
     * best-effort（JobStateService 内部兜底异常），不影响工具派发链路。
     */
    private void recordJobState(McpDispatch dispatch, String wsId, HttpHeaders headers,
                                String sessionId, AccessContext access, String requestBody,
                                String responseBody) {
        if (responseBody == null) {
            return;
        }
        String toolName = extractToolName(requestBody);
        if (toolName == null || !JOB_TOOLS.contains(toolName)) {
            return;
        }
        String runId = headers == null ? null : headers.getFirst("X-Chat-Run-Id");
        String toolCallId = dispatch == null ? canonicalToolCallId(headers, requestBody)
                : dispatch.toolCallId();
        jobStateService.applyToolResult(
                new JobStateService.ToolJobProvenance(wsId,
                        access == null ? null : access.userId(),
                        sessionId, runId, toolCallId),
                toolName, responseBody);
    }

    private static boolean isUserDirectMutation(HttpHeaders headers, AccessContext access) {
        if (access == null || access.internalService()) {
            return false;
        }
        String runId = headers.getFirst("X-Chat-Run-Id");
        return runId == null || runId.isBlank();
    }

    private static boolean hasAgentExecutionContext(HttpHeaders headers) {
        return AGENT_EXECUTION_CONTEXT_HEADERS.stream()
                .map(headers::getFirst)
                .anyMatch(value -> value != null && !value.isBlank());
    }

    private static boolean isWorkspaceUserMutationTool(String toolName) {
        // PLAN-292 T4: write_file_binary removed — Gateway never exposes it,
        // so a user-direct MCP call with that name cannot exist.
        return switch (toolName) {
            case "write_file", "edit_file", "delete_file",
                 "delete_directory", "move_file", "copy_file", "mkdir" -> true;
            default -> false;
        };
    }

    /**
     * T1.7/T1.9 post-gate approval: create or reuse the durable pending row for this exact
     * invocation, push the approval card to the session SSE, and answer with the JSON-RPC error
     * frame the MCP SDK can actually surface ({@code error.data}). Without a run-scoped context
     * the gate keeps the legacy fail-closed problem response (no extension, no Agent waiter).
     *
     * <p>An answerer-rejected ask is terminal from creation: there is no card to push and no
     * waiter anybody could answer, so the gate answers with a plain JSON-RPC denial the Agent
     * maps to a normal fail-closed tool error — never the {@code -32003} approval signal.</p>
     */
    private ResponseEntity<String> approvalRequired(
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
            return problem(HttpStatus.CONFLICT, "APPROVAL_REQUIRED",
                    "Tool execution requires approval before dispatch");
        }
        ChatApproval row = outcome.row();
        if (!outcome.parked()) {
            return approvalRejectedFrame(body, toolName, row);
        }
        sse.send(applicationSessionId, "approval_request", approvalService.livePayload(row));
        return approvalRequiredFrame(body, toolName, runId, row);
    }

    /**
     * JSON-RPC error frame carrying the safe approval extension (HTTP 409). A problem+json body is
     * discarded by the MCP client transport, so the extension travels as {@code error.data}.
     */
    private ResponseEntity<String> approvalRequiredFrame(String body, String toolName,
                                                         String runId, ChatApproval row) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", readJsonRpcId(body));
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
            return problem(HttpStatus.CONFLICT, "APPROVAL_REQUIRED",
                    "Tool execution requires approval before dispatch");
        }
    }

    /**
     * JSON-RPC error frame for an answerer-rejected ask (HTTP 403): a terminal denial, not an
     * approval signal. The MCP transport discards problem+json bodies, so the code travels as
     * {@code error.message}/{@code error.data}; the Agent only treats {@code APPROVAL_REQUIRED}
     * frames as gate signals and surfaces this one as an ordinary failed tool call.
     */
    private ResponseEntity<String> approvalRejectedFrame(String body, String toolName, ChatApproval row) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", readJsonRpcId(body));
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
            return problem(HttpStatus.FORBIDDEN, APPROVAL_REJECTED_CODE,
                    "Tool execution was rejected by the approval chain");
        }
    }

    private McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access) {
        return startMcpDispatch(body, headers, sessionId, access, null);
    }

    private McpDispatch startMcpDispatch(String body, HttpHeaders headers, String sessionId, AccessContext access,
                                        LineageInvocationService.Reservation lineageReservation) {
        if (!"tools/call".equals(extractMethod(body))) {
            return null;
        }
        String toolName = extractToolName(body);
        if (toolName == null || toolName.isBlank()) {
            return null;
        }
        String toolCallId = canonicalToolCallId(headers, body);
        if (toolCallId == null) {
            return null;
        }
        String requestId = headers.getFirst("X-Request-Id");
        UUID invocationId = lineageReservation == null ? null : lineageReservation.mcpInvocationId();
        if (lineageReservation != null
                && !lineageReservation.runLocalToolCallId().toString().equals(toolCallId)) {
            throw new CpApiException(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                    "Reserved mutation identity no longer matches the dispatch");
        }
        if (invocationId == null && isUserDirectMutation(headers, access) && isWorkspaceUserMutationTool(toolName)) {
            invocationId = mcpInvocationService.openDirectUserInvocation(
                    sessionId, com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspaceId(),
                    com.cc01cc.p.xihe.cp.config.TenantContext.getUserId(), toolCallId, toolName,
                    requestId, safePreview(body)).orElse(null);
        } else if (invocationId == null) {
            invocationId = mcpInvocationService.findAgentInvocation(
                    headers.getFirst("X-Chat-Run-Id"), toolCallId).orElse(null);
        }
        UUID dispatchAttemptId = startAgentDispatchAttempt(invocationId, requestId);
        if (lineageReservation != null && (invocationId == null || dispatchAttemptId == null)) {
            throw new CpApiException(HttpStatus.CONFLICT, "RECONCILIATION_REQUIRED",
                    "Mutation dispatch provenance is unavailable");
        }
        return new McpDispatch(toolCallId, invocationId, dispatchAttemptId, lineageReservation);
    }

    // Three-tier MCP dispatch settlement:
    //   HTTP 2xx + MCP result.isError=false → completed
    //   HTTP 2xx + MCP result.isError=true  → failed (detail=mcp_is_error)
    //   unparseable body / non-2xx / transport error → undecidable or failed attempt.
    private void finishMcpDispatchAttempt(McpDispatch dispatch, int httpStatus,
                                          String errorCode, String responseBody) {
        if (dispatch == null) {
            return;
        }
        McpResult mcpResult = parseMcpResult(responseBody);
        McpInvocationService.McpDispatchVerdict verdict =
                mcpResult == null ? McpInvocationService.McpDispatchVerdict.UNDECIDABLE
                        : switch (mcpResult.kind()) {
                            case TOOL_ERROR -> McpInvocationService.McpDispatchVerdict.TOOL_ERROR;
                            case PROTOCOL_ERROR -> McpInvocationService.McpDispatchVerdict.PROTOCOL_ERROR;
                            case COMPLETED -> McpInvocationService.McpDispatchVerdict.COMPLETED;
                        };
        if (dispatch.invocationId() != null && dispatch.dispatchAttemptId() != null) {
            try {
                mcpInvocationService.finishDispatchAttempt(dispatch.invocationId(),
                        dispatch.dispatchAttemptId(), httpStatus, errorCode, verdict);
            } catch (RuntimeException e) {
                logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_attempt_finish_failed invocationId={} attemptId={} failureType={}",
                        dispatch.invocationId(), dispatch.dispatchAttemptId(),
                        e.getClass().getName(), e);
            }
        }
        if (dispatch.lineageReservation() != null) {
            // Only a complete, parseable MCP success is a completed invocation.
            // Tool/protocol errors, non-2xx, and transport-unknown responses may
            // still follow a partial side effect, so they remain fail-closed.
            String lineageStatus = httpStatus >= 200 && httpStatus < 300
                    && errorCode == null && mcpResult != null && mcpResult.kind() == McpResultKind.COMPLETED
                    ? com.cc01cc.p.xihe.cp.entity.AgentLineageInvocation.STATUS_COMPLETED
                    : com.cc01cc.p.xihe.cp.entity.AgentLineageInvocation.STATUS_AMBIGUOUS;
            try {
                lineageInvocationService.settle(dispatch.lineageReservation(), lineageStatus);
            } catch (RuntimeException e) {
                logger.error("[LIFECYCLE] service=cp event=lineage_invocation_settle_failed failureType={}",
                        e.getClass().getName(), e);
            }
        }
    }

    /**
     * PLAN-0346 (gap A) four-way MCP tools/call verdict from a 2xx body:
     * completed / tool error ({@code result.isError=true}) / protocol error
      * (JSON-RPC {@code error} object; detail = {@code error.code} only, message
      * text is never persisted) / {@code null} = undecidable (unparseable body).
     */
    private McpResult parseMcpResult(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            var root = objectMapper.readTree(responseBody);
            var error = root.path("error");
            if (error.isObject()) {
                String suffix = error.hasNonNull("code") ? ":" + error.get("code").asInt() : "";
                return new McpResult(McpResultKind.PROTOCOL_ERROR, "MCP_PROTOCOL_ERROR" + suffix);
            }
            var result = root.path("result");
            if (result.isMissingNode() || !result.isObject()) {
                return null;
            }
            return result.path("isError").asBoolean(false)
                    ? new McpResult(McpResultKind.TOOL_ERROR, "MCP_RESULT_IS_ERROR")
                    : new McpResult(McpResultKind.COMPLETED, null);
        } catch (Exception e) {
            return null;
        }
    }

    private enum McpResultKind { COMPLETED, TOOL_ERROR, PROTOCOL_ERROR }

    private record McpResult(McpResultKind kind, String errorCode) {}

    /** Attach the safe policy snapshot to its MCP invocation when one exists. */
    private void attachPolicySummary(McpDispatch dispatch, String policySummary) {
        if (policySummary == null || policySummary.isBlank()) {
            return;
        }
        if (dispatch == null || dispatch.invocationId() == null) {
            return;
        }
        try {
            mcpInvocationService.attachPolicySummary(dispatch.invocationId(), policySummary);
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=mcp_invocation_policy_summary_failed invocationId={} failureType={}",
                    dispatch.invocationId(), e.getClass().getName());
        }
    }

    private String safePreview(String body) {
        String preview = body == null ? "" : body;
        return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? preview
                : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }

    /**
     * BL-220: {@code mcp_invocations.arguments_preview} 的形状约定是「纯参数对象」，与 Agent
     * 事件侧（{@code McpRelayToolRecorder} 写 {@code payload.arguments}）一致。这里曾把整条
     * JSON-RPC 信封写进 preview（两条写入路径双形状），spawn 的 {@code deriveSpawnContent}
     * 只认纯参数 ⇒ 预算闸永远到不了。解析不出 {@code params.arguments} 时退回原文（读侧同时
     * 容忍信封，双保险）。static + 包级可见以便单测直接钉形状。
     */
    static String toolArgumentsPreview(String body, ObjectMapper mapper) {
        JsonNode arguments = readToolArguments(body, mapper);
        if (arguments != null && arguments.isObject()) {
            String preview = arguments.toString();
            return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                    ? preview
                    : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
        }
        String preview = body == null ? "" : body;
        return preview.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? preview
                : preview.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }

    private static JsonNode readToolArguments(String body, ObjectMapper mapper) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(body);
            JsonNode params = node == null ? null : node.get("params");
            return params == null || !params.isObject() ? null : params.get("arguments");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * CP and Runtime use one deterministic MCP tool-call correlation key.
     */
    private String canonicalToolCallId(String raw, String body) {
        if (raw == null || raw.isBlank()) {
            return UUID.nameUUIDFromBytes(body.getBytes(StandardCharsets.UTF_8)).toString();
        }
        try {
            return UUID.fromString(raw).toString();
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
        }
    }

    private String canonicalToolCallIdFromHeader(HttpHeaders headers) {
        String raw = headers.getFirst("X-Tool-Call-Id");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return canonicalToolCallId(raw.trim(), null);
    }

    /** Header-first key; falls back to the body-derived id (legacy behavior). */
    private String canonicalToolCallId(HttpHeaders headers, String body) {
        String fromHeader = canonicalToolCallIdFromHeader(headers);
        return fromHeader != null ? fromHeader
                : UUID.nameUUIDFromBytes(body.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private void copyDomainCorrelationHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        for (String headerName : List.of(
                "X-Tool-Call-Id", "X-Mcp-Invocation-Id", "X-Job-Id",
                "X-Request-Id", "X-Chat-Run-Id")) {
            String value = headers.getFirst(headerName);
            if (value != null && !value.isBlank()) {
                builder.header(headerName, value);
            }
        }
    }

    private UUID startAgentDispatchAttempt(UUID invocationId, String requestId) {
        if (invocationId == null) {
            return null;
        }
        try {
            return mcpInvocationService.startDispatchAttempt(invocationId, requestId).orElse(null);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_attempt_start_failed invocationId={} failureType={}",
                    invocationId, e.getClass().getName(), e);
            return null;
        }
    }

    /** Record a CP-side fail-closed rejection on the already-open Run invocation. */
    private void settleRejectedLineageInvocation(UUID invocationId) {
        if (invocationId == null) {
            return;
        }
        try {
            mcpInvocationService.startDispatchAttempt(invocationId, null).ifPresent(attemptId ->
                    mcpInvocationService.finishDispatchAttempt(invocationId, attemptId, 409,
                            "LINEAGE_INVOCATION_REJECTED",
                            McpInvocationService.McpDispatchVerdict.PROTOCOL_ERROR));
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=lineage_invocation_rejection_record_failed failureType={}",
                    e.getClass().getName(), e);
        }
    }

    /**
     * PLAN-0463: dispatch tracking is owned by the MCP execution domain.
     * {@code invocationId}/{@code dispatchAttemptId} are null when the invocation
     * or attempt could not be recorded; there is no Ledger fallback.
     */
    private record McpDispatch(String toolCallId, UUID invocationId, UUID dispatchAttemptId,
                               LineageInvocationService.Reservation lineageReservation) {}

    private long nextGeneration(String wsId) {
        return toolGenerations.computeIfAbsent(wsId, key -> new AtomicLong()).incrementAndGet();
    }

    private long currentGeneration(String wsId) {
        AtomicLong generation = toolGenerations.get(wsId);
        return generation == null ? 0L : generation.get();
    }

    private String aliasDetail(String serverId, String backendName, long generation) {
        return "serverId=" + serverId + " backendName=" + backendName + " generation=" + generation;
    }

    /** PLAN-242 M2: a serverId backed by an enabled McpServer row is remote. */
    private Optional<McpProxyCatalogService.RemoteServerView> remoteServer(String wsId, String serverId) {
        try {
            return catalogService.findEnabledRemoteServer(wsId, serverId);
        } catch (Exception e) {
            logger.warn("Remote server lookup failed, falling back to stdio: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * task-870 / D-1921: the {@code mcp:} resources a gateway call must also hold, or {@code null}
     * when the id cannot be resolved and the call must fail closed.
     *
     * <p>Positive enumeration: only a server that resolves to a catalog row is appended. The
     * CP-owned ids have no row, so they are excluded structurally; so is a stale mapping entry
     * whose row no longer exists (it cannot be produced by a catalog refresh, and forwarding to it
     * fails). A resolvable id whose canonical form is unusable fails closed.</p>
     */
    private List<String> mcpGatewayResources(String wsId, String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return List.of();
        }
        if (ResourceNamespaces.isBuiltinMcpServerId(serverId)) {
            return List.of();
        }
        if (!catalogService.isCatalogServer(wsId, serverId)) {
            return List.of();
        }
        String resource = ResourceNamespaces.mcpServerResource(serverId);
        return resource == null ? null : List.of(resource);
    }

    /**
     * Filters {@code tools/list} by the same {@code read × mcp:<serverId>} criterion as the call
     * gate. Each distinct server is evaluated once per request; built-in entries pass through.
     */
    private List<Map<String, Object>> filterToolsByMcpGrants(
            String wsId, List<Map<String, Object>> tools, Map<String, String> mapping,
            String sessionId, AccessContext access) {
        Map<String, Boolean> visible = new LinkedHashMap<>();
        PolicyContext context = null;
        for (Map<String, Object> tool : tools) {
            Object name = tool.get("name");
            if (!(name instanceof String toolName)) {
                continue;
            }
            String serverId = mapping.get(toolName);
            if (serverId == null || visible.containsKey(serverId)) {
                continue;
            }
            if (ResourceNamespaces.isBuiltinMcpServerId(serverId)) {
                visible.put(serverId, true);
                continue;
            }
            List<String> resources = mcpGatewayResources(wsId, serverId);
            if (resources == null) {
                visible.put(serverId, false);
                continue;
            }
            if (resources.isEmpty()) {
                // No catalog row: not an external server resource, same as the call path.
                visible.put(serverId, true);
                continue;
            }
            if (context == null) {
                context = policy.loadContext(access.userId(), wsId, sessionId);
            }
            visible.put(serverId, policy.allowsResource(context, ToolFaceRegistry.ACTION_READ,
                    resources.get(0), sessionId, access.userId(), wsId, !access.internalService()));
        }
        if (visible.isEmpty()) {
            return tools;
        }
        List<Map<String, Object>> kept = new ArrayList<>(tools.size());
        int hidden = 0;
        for (Map<String, Object> tool : tools) {
            Object name = tool.get("name");
            String serverId = name instanceof String toolName ? mapping.get(toolName) : null;
            if (serverId != null && Boolean.FALSE.equals(visible.get(serverId))) {
                hidden++;
                continue;
            }
            kept.add(tool);
        }
        if (hidden > 0) {
            audit.record(sessionId, "tools/list", "visibility_filtered", "hidden=" + hidden);
        }
        return kept;
    }

    /** Sticky issue policy: bare name when free, else server-qualified. Pure, unit-tested. */
    static String stickyIssuedName(String serverId, String backendName, boolean bareFree) {
        // PLAN-242 M2: ToolNameRewriter wired as the conflict-only naming policy.
        return bareFree ? backendName : new ToolNameRewriter().addPrefix(serverId, backendName);
    }

    /** Resolve an issued name back to its backend tool name. Pure, unit-tested. */
    static String backendFromIssued(String issuedName) {
        if (issuedName == null) {
            return null;
        }
        return new ToolNameRewriter().removePrefix(issuedName)[1];
    }

    private ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access) {
        return forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access, (ForwardWait) null, null);
    }

    private ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary) {
        return forwardRemoteToRuntime(wsId, server, body, headers, sessionId, access,
                forwardWait, policySummary, null);
    }

    private ResponseEntity<String> forwardRemoteToRuntime(
            String wsId, McpProxyCatalogService.RemoteServerView server, String body, HttpHeaders headers,
            String sessionId, AccessContext access, ForwardWait forwardWait, String policySummary,
            LineageInvocationService.Reservation lineageReservation) {
        long waitSeconds = forwardWait == null
                ? forwardTimeoutS
                : (forwardWait.seconds() > 0 ? forwardWait.seconds() : forwardTimeoutS);
        long startedMs = System.currentTimeMillis();
        String method = extractMethod(body);
        McpDispatch dispatch = startMcpDispatch(body, headers, sessionId, access, lineageReservation);
        attachPolicySummary(dispatch, policySummary);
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
                String issued = extractToolName(body);
                if (issued == null || issued.isEmpty()) {
                    return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Tool name is required");
                }
                String backend = catalogService.findAliasByIssuedName(wsId, issued)
                        .map(McpProxyCatalogService.ToolAliasView::backendName)
                        .orElseGet(() -> backendFromIssued(issued));
                JsonNode params;
                try {
                    params = objectMapper.readTree(body).path("params");
                } catch (Exception parseError) {
                    return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid tools/call body");
                }
                JsonNode args = params.path("arguments");
                request.put("tool", backend);
                request.set("arguments",
                        args.isMissingNode() || args.isNull() ? objectMapper.createObjectNode() : args);
                request.put("listTools", false);
            } else {
                return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Remote MCP servers support tools/list and tools/call only");
            }

            String target = runtimeBaseUrl + "/internal/v1/runtime/remote-mcp/"
                    + wsId + "/" + server.id() + "/call";
            HttpRequest.Builder forwardBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(target))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + runtimeServiceToken)
                    .header("X-Workspace-Id", wsId);
            copyDomainCorrelationHeaders(headers, forwardBuilder);
            copyOutboundPolicyHeaders(headers, forwardBuilder);
            String remoteToolCallId = dispatch != null ? dispatch.toolCallId()
                    : canonicalToolCallId(headers, body);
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
            // PLAN-0510 A类修复：Runtime 的 remote-mcp/call 契约返回的是 MCP `result` 对象本体
            // （runtime `remote_call_reaches_fake_without_container` 断言 result.content[0].text）。
            // CP 是 Agent 侧逻辑 MCP 端点的协议 owner，必须补齐 JSON-RPC 2.0 信封并回显调用方 id，
            // 否则官方 MCP 客户端把裸 result 当非法 JSON-RPC 消息拒收（xc-cross-cutting-checklist
            // §响应合成点：id 回显 + 协议必填字段）。非 2xx 仍走 problem 透传，不包装。
            String agentBody = jsonRpcEnvelope(response.statusCode(), body, response.body());
            finishMcpDispatchAttempt(dispatch, response.statusCode(), null, agentBody);
            HttpHeaders responseHeaders = new HttpHeaders();
            responseHeaders.set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            audit.record(sessionId, method, "allow",
                    aliasDetail(server.id(), request.path("tool").asText(""), currentGeneration(wsId)));
            if (forwardWait != null) {
                logger.info(
                        "[LIFECYCLE] service=cp event=tool_forward_result tool={} toolCallId={} runId={}"
                                + " outcome={} status={} durationMs={} origin={}",
                        idOrDash(forwardWait.toolName()), idOrDash(forwardWait.toolCallId()),
                        idOrDash(forwardWait.runId()),
                        response.statusCode() >= 400 ? "error" : "ok", response.statusCode(),
                        System.currentTimeMillis() - startedMs,
                        response.statusCode() >= 400 ? "downstream" : "-");
            }
            return new ResponseEntity<>(agentBody, responseHeaders,
                    HttpStatus.valueOf(response.statusCode()));
        } catch (Exception e) {
            // A transport failure after dispatch cannot prove whether the tool ran.
            finishMcpDispatchAttempt(dispatch, 502, "REMOTE_MCP_UNKNOWN", null);
            if (forwardWait != null) {
                boolean timeout = e instanceof java.net.http.HttpTimeoutException;
                logger.error(
                        "[LIFECYCLE] service=cp event={} layer=cp_forward tool={} toolCallId={} runId={}"
                                + " effectiveSeconds={} source={} valueOrigin={} overriddenValue={} origin={} error={}",
                        timeout ? "tool_forward_timeout" : "tool_forward_failed",
                        idOrDash(forwardWait.toolName()), idOrDash(forwardWait.toolCallId()),
                        idOrDash(forwardWait.runId()), forwardWait.seconds(), forwardWait.source(),
                        forwardWait.valueOrigin(),
                        forwardWait.overriddenValue() == null ? "-" : forwardWait.overriddenValue(),
                        timeout ? "self" : "unknown", e.getMessage());
            }
            logger.error("Remote MCP forward failed: wsId={} server={} method={}",
                    wsId, server.id(), method, e);
            audit.record(sessionId, method, "error", e.getMessage());
            return problem(HttpStatus.BAD_GATEWAY, "REMOTE_MCP_UNAVAILABLE", "Remote MCP request failed");
        }
    }

    /**
     * PLAN-0583 T1.1：remote 目录读取。失败时返回 {@code failure}（供 `tools/call` 兜底判定
     * 依赖不可用），工具列表仍为空——`tools/list` 既有「跳过该 server」语义不变。
     */
    @SuppressWarnings("unchecked")
    private RemoteToolFetch fetchRemoteTools(
            String wsId, McpProxyCatalogService.RemoteServerView server, String sessionId, AccessContext access) {
        ResponseEntity<String> resp = forwardRemoteToRuntime(
                wsId, server, TOOLS_LIST_PROBE_BODY, new HttpHeaders(), sessionId, access);
        if (resp == null || !resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
            int status = resp == null ? 0 : resp.getStatusCode().value();
            logger.warn("Remote tools/list failed: wsId={} server={} status={}",
                    wsId, server.id(), resp == null ? "null" : resp.getStatusCode());
            if (resp == null) {
                DependencyFailure failure = dependencyFailure("runtime", "unreachable", true);
                return new RemoteToolFetch(Collections.emptyList(), failure,
                        new RemoteServerFailure(failure.reason(), null, failure.retryable()));
            }
            // PLAN-0654 T2.1/T2.2: prefer the Runtime problem body's code (single vocabulary,
            // unknown codes pass through); fall back to status bucketing when unparsable.
            String reason = reasonFromRuntimeCode(runtimeProblemCode(resp.getBody()));
            if (reason != null) {
                Integer upstreamStatus = runtimeProblemUpstreamStatus(resp.getBody(), status);
                boolean retryable = retryableForReason(reason, upstreamStatus);
                DependencyFailure failure = dependencyFailure("runtime", reason, retryable, upstreamStatus);
                return new RemoteToolFetch(Collections.emptyList(), failure,
                        new RemoteServerFailure(reason, upstreamStatus, retryable));
            }
            DependencyFailure classified = classifyUpstreamStatus("runtime", status);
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
            DependencyFailure failure = dependencyFailure("runtime", "upstream_error", true);
            return new RemoteToolFetch(Collections.emptyList(), failure,
                    new RemoteServerFailure(failure.reason(), null, failure.retryable()));
        }
        DependencyFailure failure = dependencyFailure("runtime", "upstream_error", true);
        return new RemoteToolFetch(Collections.emptyList(), failure,
                new RemoteServerFailure(failure.reason(), null, failure.retryable()));
    }

    private String normalizeRuntimeBody(String body, String protocolVersion) {
        try {
            JsonNode parsed = objectMapper.readTree(body);
            if (!(parsed instanceof ObjectNode request)) {
                return body;
            }
            String method = request.path("method").asText();
            if ("initialize".equals(method) || "server/discover".equals(method)) {
                return body;
            }

            ObjectNode params = request.get("params") instanceof ObjectNode existing
                ? existing
                : objectMapper.createObjectNode();
            ObjectNode meta = params.get("_meta") instanceof ObjectNode existing
                ? existing
                : objectMapper.createObjectNode();
            if (!meta.has("io.modelcontextprotocol/protocolVersion")) {
                meta.put("io.modelcontextprotocol/protocolVersion", protocolVersion);
            }
            meta.set("io.modelcontextprotocol/clientInfo", objectMapper.valueToTree(
                Map.of("name", "xihe-cp-gateway", "version", buildVersion.versionOrUnknown())));
            meta.set("io.modelcontextprotocol/clientCapabilities", objectMapper.createObjectNode());
            params.set("_meta", meta);
            request.set("params", params);
            return objectMapper.writeValueAsString(request);
        } catch (Exception e) {
            logger.warn("Failed to normalize MCP request metadata: {}", e.getMessage());
            return body;
        }
    }

    /**
     * 回显调用方的 JSON-RPC id 作为合并响应 id。
     *
     * 无会话世代（2026-07-28）客户端在**同一连接内逐请求递增 id**（tools/call=1、
     * 校验补发的 tools/list=2…）；此前硬编码 {@code "id": 1} 只适用于每请求 id 恒为 1
     * 的 1.x 会话模型，modern 客户端会把该响应按「未知/迟到 id」丢弃，等待者永久挂起。
     */
    private JsonNode readJsonRpcId(String body) {
        return readJsonRpcId(objectMapper, body);
    }

    /** PLAN-0649 M2: mapper-explicit form so the envelope builder stays context-free (see above). */
    private static JsonNode readJsonRpcId(ObjectMapper mapper, String body) {
        try {
            JsonNode id = mapper.readTree(body).get("id");
            if (id != null && !id.isNull() && !id.isMissingNode()) {
                return id;
            }
        } catch (Exception e) {
            logger.warn("Failed to read JSON-RPC id from request: {}", e.getMessage());
        }
        return mapper.getNodeFactory().numberNode(1);
    }

    /**
     * Resolve the request subject before any workspace-scoped MCP operation.
     * User JWTs provide the user and workspace; the internal Agent principal
     * provides neither, so its workspace is resolved to the persisted owner.
     *
     * <p>PLAN-0537: the logical MCP is stateless (PLAN-0308 决策 #34) and CP no
     * longer issues {@code mcp-session-id}. Any inbound value is a protocol
     * error, so it fails closed before identity resolution instead of being
     * silently ignored.
     */
    private AuthorizationResult authorize(HttpHeaders headers, String body) {
        if (headerValue(headers, "mcp-session-id") != null) {
            return AuthorizationResult.failure(problem(
                    HttpStatus.FORBIDDEN, "MCP_SESSION_INVALID",
                    "The logical MCP endpoint is stateless and does not accept mcp-session-id"));
        }

        String headerWorkspaceId = headerValue(headers, "X-Workspace-Id");
        String bodyWorkspaceId = bodyValue(body, "workspaceId");
        if (conflicts(headerWorkspaceId, bodyWorkspaceId)) {
            return AuthorizationResult.failure(problem(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace context does not match MCP session"));
        }

        String applicationSessionId = firstNonBlank(
                headerValue(headers, "X-Session-Id"), bodyValue(body, "sessionId"));
        UUID applicationSessionUuid = null;
        if (applicationSessionId != null) {
            try {
                applicationSessionUuid = UUID.fromString(applicationSessionId);
                if (!applicationSessionUuid.toString().equalsIgnoreCase(applicationSessionId)) {
                    throw new IllegalArgumentException("Session ID is not a canonical UUID");
                }
            } catch (IllegalArgumentException e) {
                logger.warn("MCP request rejected: malformed application Session ID requestId={}",
                        MDC.get(RequestIdFilter.MDC_KEY));
                return AuthorizationResult.failure(problem(
                        HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
            }
        }
        String claimedUserId = firstNonBlank(
                headerValue(headers, "X-User-Id"), bodyValue(body, "userId"));
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean internalService = isInternalService(authentication);

        String workspaceId;
        String userId;
        if (internalService) {
            // task-1231: the credential is the identity; a contradicting claim is refused, not overridden.
            var runContext = com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication.contextOf(authentication);
            String declaredWorkspaceId = firstNonBlank(headerWorkspaceId, bodyWorkspaceId);
            if (runContext.isPresent() && !runContext.orElseThrow().covers(declaredWorkspaceId, applicationSessionId)) {
                return AuthorizationResult.failure(problem(HttpStatus.FORBIDDEN, "RUN_CONTEXT_MISMATCH", "Request context does not match the run credential"));
            }
            workspaceId = runContext.map(com.cc01cc.p.xihe.cp.auth.RunTokenContext::workspaceText).orElse(declaredWorkspaceId);
            if (workspaceId == null) {
                return AuthorizationResult.failure(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Workspace context is required"));
            }

            Workspace workspace;
            try {
                workspace = workspaceService.requireActiveWorkspace(workspaceId);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return AuthorizationResult.failure(problem(e.getStatus(), e.getCode(), e.getMessage()));
            }

            if (applicationSessionId != null) {
                Optional<String> sessionOwner = sessionService.findMcpSessionOwner(
                        applicationSessionUuid, workspaceId, null);
                if (sessionOwner.isEmpty()) {
                    return AuthorizationResult.failure(problem(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
                }
                if (claimedUserId != null && !claimedUserId.equals(sessionOwner.orElseThrow())) {
                    return AuthorizationResult.failure(problem(
                            HttpStatus.FORBIDDEN, "FORBIDDEN", "Session owner does not match user context"));
                }
                userId = sessionOwner.orElseThrow();
            } else {
                if (claimedUserId != null) {
                    return AuthorizationResult.failure(problem(
                            HttpStatus.FORBIDDEN, "FORBIDDEN", "User context requires an owned session"));
                }
                // PLAN-0610 W4b: the owner is the WS_OWNER binding (workspaces.owner_id is gone).
                userId = workspaceService.ownerIdOf(workspace.getId());
                if (userId == null) {
                    return AuthorizationResult.failure(problem(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace has no owner"));
                }
            }
        } else {
            userId = TenantContext.getUserId();
            // PLAN-0559: the tenant comes from the request context resolved by
            // TenantContextInterceptor (header → legacy claim → default), not
            // from a workspace claim on the user-level access token.
            String effectiveWorkspaceId = TenantContext.getWorkspaceId();
            if (userId == null || effectiveWorkspaceId == null) {
                return AuthorizationResult.failure(problem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authorization required"));
            }
            if (conflicts(effectiveWorkspaceId, headerWorkspaceId)
                    || conflicts(effectiveWorkspaceId, bodyWorkspaceId)) {
                return AuthorizationResult.failure(problem(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace context does not match user context"));
            }
            workspaceId = effectiveWorkspaceId;
            if (claimedUserId != null && !claimedUserId.equals(userId)) {
                return AuthorizationResult.failure(problem(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "User context does not match authenticated user"));
            }
            if (applicationSessionId != null) {
                if (sessionService.findMcpSessionOwner(applicationSessionUuid, workspaceId, userId).isEmpty()) {
                    return AuthorizationResult.failure(problem(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
                }
            }
            if ("tools/call".equals(extractMethod(body))
                    && !WorkspaceRole.canWrite(TenantContext.getWorkspaceRole())
                    && !VIEWER_READ_ONLY_TOOLS.contains(extractToolName(body))) {
                return AuthorizationResult.failure(problem(
                        HttpStatus.FORBIDDEN, "WORKSPACE_READ_ONLY", "Viewer cannot call this tool"));
            }
        }

        if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
            return AuthorizationResult.failure(problem(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));
        }

        return AuthorizationResult.success(new AccessContext(
                workspaceId, userId, applicationSessionId, internalService));
    }

    private boolean isInternalService(Authentication authentication) {
        return CapabilityAuthorities.hasCapability(authentication,
                CapabilityAuthorities.CAP_INTERNAL_SERVICE);
    }

    private String headerValue(HttpHeaders headers, String name) {
        return firstNonBlank(headers.getFirst(name), null);
    }

    private String bodyValue(String body, String field) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode value = root == null ? null : root.get(field);
            return value != null && value.isTextual() ? firstNonBlank(value.asText(), null) : null;
        } catch (Exception e) {
            logger.debug("Failed to parse MCP request metadata field {}: {}", field, e.getMessage());
            return null;
        }
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private boolean conflicts(String first, String second) {
        return first != null && second != null && !first.equals(second);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractToolsFromResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(extractJsonPayload(responseBody));
            JsonNode result = root.get("result");
            if (result != null && result.has("tools")) {
                return objectMapper.convertValue(result.get("tools"), List.class);
            }
        } catch (Exception e) {
            logger.debug("Failed to extract tools from response: {}", e.getMessage());
        }
        return null;
    }

    private String extractJsonPayload(String body) {
        if (body == null) {
            return "{}";
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        for (String line : trimmed.split("\n")) {
            if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (data.startsWith("{")) {
                    return data;
                }
            }
        }
        return trimmed;
    }

    private String extractMethod(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            return root.path("method").asText();
        } catch (Exception e) {
            logger.debug("Failed to parse MCP method: {}", e.getMessage());
            return "";
        }
    }

    private String extractToolName(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            String method = root.path("method").asText();
            if ("tools/call".equals(method)) {
                return root.path("params").path("name").asText();
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract tool name: {}", e.getMessage());
            return null;
        }
    }

    private String extractProtocolVersion(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if ("initialize".equals(root.path("method").asText())) {
                String version = root.path("params").path("protocolVersion").asText();
                return version.isEmpty() ? null : version;
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract protocol version: {}", e.getMessage());
            return null;
        }
    }

    /**
     * task-785: read the protocol version the response body actually carries, so the
     * {@code MCP-Protocol-Version} response header and the JSON-RPC result cannot disagree.
     *
     * <p>{@code initialize} answers with {@code result.protocolVersion} (rmcp 3.7.0 negotiates
     * {@code 2025-11-25}; the {@code 2026-07-28} generation has no handshake). {@code
     * server/discover} has no single negotiated version — its {@code DiscoverResult} advertises
     * {@code result.supportedVersions} newest-first, so the first entry is the generation the
     * server serves. Every other method carries no version in the body; the caller falls back to
     * {@link #STATELESS_PROTOCOL_VERSION}.</p>
     */
    private String negotiatedProtocolVersion(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode result = objectMapper.readTree(responseBody).path("result");
            JsonNode explicit = result.path("protocolVersion");
            if (explicit.isTextual() && !explicit.asText().isBlank()) {
                return explicit.asText();
            }
            JsonNode supported = result.path("supportedVersions");
            if (supported.isArray() && !supported.isEmpty()) {
                JsonNode newest = supported.get(0);
                if (newest.isTextual() && !newest.asText().isBlank()) {
                    return newest.asText();
                }
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to read negotiated protocol version: {}", e.getMessage());
            return null;
        }
    }

    private String extractBearerToken(HttpHeaders headers) {
        String auth = headers.getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7);
        }
        return null;
    }

    private record AccessContext(
            String workspaceId, String userId, String applicationSessionId,
            boolean internalService) {
        String auditSessionId() {
            return applicationSessionId == null ? "mcp-init" : applicationSessionId;
        }
    }

    /** PLAN-0557: dependency outage facts carried into a Problem Details response.
     *  PLAN-0654: {@code upstreamStatus} carries the upstream HTTP status when known
     *  (null for transport classes); the upstream response body is never copied. */
    private record DependencyFailure(
            HttpStatus status, String code, String dependency, String reason,
            boolean retryable, String detail, Integer upstreamStatus) {
    }

    /**
     * PLAN-0686 G8: the validated arguments of one Git tool call. Missing fields carry their
     * defaults, so the dispatch handler never re-checks presence: {@code paths} is empty (not null)
     * when unspecified, {@code limit} is already inside 1..=200 (default 20), {@code range} is null
     * when unspecified.
     */
    private record GitToolArguments(List<String> paths, int limit, String range) {
    }

    /** PLAN-0557: either a usable catalog or the reason it could not be loaded. */
    private record SystemToolSurface(List<Map<String, Object>> tools, DependencyFailure failure) {
    }

    /**
     * PLAN-0583 T1.1：一次目录重建的摘要。{@code failure} 只用于 `tools/call` 兜底分流
     * （重建期间依赖不可用 → 503 族），`tools/list` 仍按既有语义部分失败照常合并。
     * PLAN-0654 T2.1: {@code remoteDiagnostics} 把每个失败 remote server 的事实带出 wire。
     */
    private record MappingRefresh(
            long generation, int stdioMerged, int stdioFailed, int remoteFailed,
            DependencyFailure failure, List<Map<String, Object>> remoteDiagnostics) {
    }

    /** PLAN-0654 T2.1: per-remote-server failure fact, assembled into a diagnostic entry. */
    private record RemoteServerFailure(String reason, Integer upstreamStatus, boolean retryable) {
    }

    /** PLAN-0583：remote 目录读取结果（工具面 + 依赖失败事实）。 */
    private record RemoteToolFetch(List<Map<String, Object>> tools, DependencyFailure failure,
                                   RemoteServerFailure remoteFailure) {
    }

    /** PLAN-0583：未命中重建结果（命中到的 serverId + 是否真的重建过 + 依赖失败事实）。 */
    private record RebuildOutcome(String serverId, boolean rebuilt, DependencyFailure failure) {
    }

    private record AuthorizationResult(AccessContext context, ResponseEntity<String> failure) {
        static AuthorizationResult success(AccessContext context) {
            return new AuthorizationResult(context, null);
        }

        static AuthorizationResult failure(ResponseEntity<String> failure) {
            return new AuthorizationResult(null, failure);
        }

        boolean allowed() {
            return context != null;
        }
    }

    private ResponseEntity<String> problem(HttpStatus status, String code, String detail) {
        return problem(status, code, detail, Map.of());
    }

    private ResponseEntity<String> dependencyProblem(DependencyFailure failure) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("dependency", failure.dependency());
        extra.put("reason", failure.reason());
        extra.put("retryable", failure.retryable());
        return problem(failure.status(), failure.code(), failure.detail(), extra);
    }

    private ResponseEntity<String> problem(
            HttpStatus status, String code, String detail, Map<String, Object> extra) {
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        ObjectNode problem = objectMapper.createObjectNode();
        problem.put("type", "https://xihe.dev/problems/" + code.toLowerCase(Locale.ROOT));
        problem.put("title", "Request failed");
        problem.put("status", status.value());
        problem.put("code", code);
        problem.put("detail", detail == null ? "Request failed" : detail);
        for (Map.Entry<String, Object> entry : extra.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Boolean bool) {
                problem.put(entry.getKey(), bool);
            } else if (value instanceof Integer number) {
                problem.put(entry.getKey(), number);
            } else {
                problem.put(entry.getKey(), String.valueOf(value));
            }
        }
        problem.put("requestId", requestId);
        String body;
        try {
            body = objectMapper.writeValueAsString(problem);
        } catch (JsonProcessingException e) {
            logger.error("MCP Problem Details serialization failed code={} requestId={}", code, requestId, e);
            throw new IllegalStateException("Failed to serialize MCP Problem Details", e);
        }
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .header(RequestIdFilter.HEADER, requestId)
                .body(body);
    }
}
