package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.DependencyFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.MappingRefresh;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RebuildOutcome;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RemoteServerFailure;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RemoteToolFetch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.SystemToolSurface;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.CP_MCP_SERVER_ID;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SPAWN_AGENT_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.ACQUIRE_CREDENTIAL_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SKILL_READ_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_STATUS_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_DIFF_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.GIT_LOG_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.CP_OWNED_GIT_TOOLS;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_CREATE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_LIST_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_GET_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TEAM_TASK_UPDATE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.CP_OWNED_TEAM_TASK_TOOLS;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SCRATCHPAD_WRITE_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SCRATCHPAD_READ_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.SCRATCHPAD_SEARCH_TOOL;
import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.TOOLS_LIST_PROBE_BODY;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.mcp.ToolNameRewriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;

/** task-1264：discover 段 —— initialize / tools-list / 目录重建 / 工具别名与映射世代。 */
public class McpProxyCatalog {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyCatalog.class);

    private final McpToolTimeoutService toolTimeoutService;
    private final com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter;
    final PolicyEngine policy;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final McpProxyCatalogService catalogService;
    private final McpProxySupport support;
    private final McpProxyAuth auth;
    private final McpProxyCatalogVisibility visibility = new McpProxyCatalogVisibility(this);
    private McpProxyTransport transport;
    private final McpProxyController host;

    public McpProxyCatalog(
            McpToolTimeoutService toolTimeoutService,
            com.cc01cc.p.xihe.cp.plugin.PluginToolCatalogFilter pluginToolCatalogFilter,
            PolicyEngine policy,
            AuditLogger audit,
            ObjectMapper objectMapper,
            McpProxyCatalogService catalogService,
            McpProxySupport support,
            McpProxyAuth auth,
            McpProxyController host) {
        this.toolTimeoutService = toolTimeoutService;
        this.pluginToolCatalogFilter = pluginToolCatalogFilter;
        this.policy = policy;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.catalogService = catalogService;
        this.support = support;
        this.auth = auth;
        this.host = host;
    }

    /** The projected stdio row plus its instance-owned tool policy, when this is a stdio route. */
    public Optional<McpProxyCatalogService.StdioServerView> findStdioServer(
            String workspaceId, String serverId) {
        return catalogService.findStdioServer(workspaceId, serverId);
    }

    /** 段间协作者后注入（构造环不可解）。 */
    public void wire(McpProxyTransport transport) {
        this.transport = transport;
    }

    public ResponseEntity<String> handleInitialize(
            String wsId, String body, HttpHeaders headers, String sessionId, AccessContext access) {
        String token = auth.extractBearerToken(headers);
        if (token == null) {
            return support.problem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authorization required");
        }
        return transport.forwardToRuntime(wsId, null, body, headers, sessionId, access);
    }

    public ResponseEntity<String> handleToolsList(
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
                return support.dependencyProblem(failure);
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
            response.put("id", transport.readJsonRpcId(body));
            String mergedJson = objectMapper.writeValueAsString(response);
            return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(mergedJson);
        } catch (Exception e) {
            logger.error("tools/list merge failed: {}", e.getMessage(), e);
            return support.problem(HttpStatus.BAD_GATEWAY, "MCP_TOOLS_UNAVAILABLE", "MCP tools unavailable");
        }
    }

    public MappingRefresh refreshToolMapping(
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
            ResponseEntity<String> stdioResp = transport.forwardToRuntime(
                    wsId, serverId, listBody, headers, sessionId, access);
            if (stdioResp.getStatusCode().is2xxSuccessful()) {
                stdioMerged++;
            } else {
                stdioFailed++;
                if (failure == null) {
                    failure = support.dependencyFailureFromResponse(stdioResp);
                }
            }
            host.mergeStdioServerTools(wsId, serverId, stdioResp, mapping, allTools, seenNames);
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
            RemoteToolFetch fetch = transport.fetchRemoteTools(wsId, server, sessionId, access);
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

    public SystemToolSurface populateSystemTools(
            String wsId, HttpHeaders headers, AccessContext access) {
        Map<String, String> mapping = toolTimeoutService.mappingForUpdate(wsId);
        List<Map<String, Object>> result = new ArrayList<>();
        if (access != null && access.internalService()) {
            mapping.put(SPAWN_AGENT_TOOL, CP_MCP_SERVER_ID);
            result.add(spawnAgentToolDefinition());
            // PLAN-0497 T2.1: the credential delivery tool shares the CP-owned surface.
            mapping.put(ACQUIRE_CREDENTIAL_TOOL, CP_MCP_SERVER_ID);
            result.add(com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.acquireCredential());
            // PLAN-0628 M2b: skill body reader shares the same CP-owned surface.
            mapping.put(SKILL_READ_TOOL, CP_MCP_SERVER_ID);
            result.add(com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.skillRead());
            // PLAN-0686 G8: these read-only Git tools share the CP-owned surface.
            mapping.put(GIT_STATUS_TOOL, CP_MCP_SERVER_ID);
            result.add(com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.gitStatus());
            mapping.put(GIT_DIFF_TOOL, CP_MCP_SERVER_ID);
            result.add(com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.gitDiff());
            mapping.put(GIT_LOG_TOOL, CP_MCP_SERVER_ID);
            result.add(com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.gitLog());
            // task-188 MVP5: team-task tools use the CP-owned board without a Runtime endpoint.
            mapping.putAll(Map.of(TEAM_TASK_CREATE_TOOL, CP_MCP_SERVER_ID, TEAM_TASK_LIST_TOOL, CP_MCP_SERVER_ID, TEAM_TASK_GET_TOOL, CP_MCP_SERVER_ID, TEAM_TASK_UPDATE_TOOL, CP_MCP_SERVER_ID));
            result.addAll(List.of(ToolDefinitions.teamTaskCreate(), ToolDefinitions.teamTaskList(),
                    ToolDefinitions.teamTaskGet(), ToolDefinitions.teamTaskUpdate()));
            mapping.putAll(Map.of(SCRATCHPAD_WRITE_TOOL, CP_MCP_SERVER_ID,
                    SCRATCHPAD_READ_TOOL, CP_MCP_SERVER_ID, SCRATCHPAD_SEARCH_TOOL, CP_MCP_SERVER_ID));
            result.addAll(List.of(ToolDefinitions.scratchpadWrite(), ToolDefinitions.scratchpadRead(),
                    ToolDefinitions.scratchpadSearch()));
        }
        String listBody = TOOLS_LIST_PROBE_BODY;
        ResponseEntity<String> sysResp = transport.forwardToRuntime(
                wsId, null, listBody, headers, access.auditSessionId(), access);
        if (!sysResp.getStatusCode().is2xxSuccessful()) {
            DependencyFailure failure = support.dependencyFailureFromResponse(sysResp);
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
                    support.dependencyFailure("runtime", "upstream_error", true));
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

    public static int evictSystemMappings(Map<String, String> mapping) {
        int removed = 0;
        for (Iterator<Map.Entry<String, String>> it = mapping.entrySet().iterator(); it.hasNext(); ) {
            if ("__system__".equals(it.next().getValue())) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    public static Map<String, Object> spawnAgentToolDefinition() {
        return com.cc01cc.p.xihe.cp.mcp.proxy.ToolDefinitions.spawnAgent();
    }

    public RebuildOutcome rebuildMappingOnMiss(
            String wsId, String toolName, HttpHeaders headers, String sessionId, AccessContext access) {
        long startedMs = System.currentTimeMillis();
        Object monitor = host.refreshMonitors().computeIfAbsent(wsId, key -> new Object());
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

    public void logMappingRefresh(String wsId, String toolName, boolean rebuilt, String outcome,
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





    public List<Map<String, Object>> filterToolsByMcpGrants(
            String wsId, List<Map<String, Object>> tools, Map<String, String> mapping,
            String sessionId, AccessContext access) {
        Map<String, Boolean> visible = visibility.visibleServers(wsId, tools, mapping, sessionId, access,
                new LinkedHashMap<>(), null);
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

    public static String stickyIssuedName(String serverId, String backendName, boolean bareFree) {
        // PLAN-242 M2: ToolNameRewriter wired as the conflict-only naming policy.
        return bareFree ? backendName : new ToolNameRewriter().addPrefix(serverId, backendName);
    }

    public static String backendFromIssued(String issuedName) {
        return McpProxyProtocol.backendFromIssued(issuedName);
    }

    public List<Map<String, Object>> extractToolsFromResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(auth.extractJsonPayload(responseBody));
            JsonNode result = root.get("result");
            if (result != null && result.has("tools")) {
                return objectMapper.convertValue(result.get("tools"), List.class);
            }
        } catch (Exception e) {
            logger.debug("Failed to extract tools from response: {}", e.getMessage());
        }
        return null;
    }
    public long nextGeneration(String wsId) {
        return host.toolGenerations().computeIfAbsent(wsId, key -> new AtomicLong()).incrementAndGet();
    }

    public Optional<McpProxyCatalogService.RemoteServerView> remoteServer(String wsId, String serverId) {
        try {
            return catalogService.findEnabledRemoteServer(wsId, serverId);
        } catch (Exception e) {
            logger.warn("Remote server lookup failed; trying the stdio catalog: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public List<String> mcpGatewayResources(String wsId, String serverId) {
        if (serverId == null || serverId.isBlank()
                || ResourceNamespaces.isBuiltinMcpServerId(serverId)
                || !catalogService.isCatalogServer(wsId, serverId)) {
            return List.of();
        }
        String resource = ResourceNamespaces.mcpServerResource(serverId);
        return resource == null ? null : List.of(resource);
    }
}
