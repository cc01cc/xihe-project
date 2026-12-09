package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.MappingRefresh;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.RebuildOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;

import java.util.ArrayList;
import java.util.Map;

/** task-1264: the single-flight rebuild of one workspace's tool mapping on a call miss. */
public final class McpProxyMappingRebuilder {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyMappingRebuilder.class);

    private final McpProxyCatalog catalog;
    private final McpToolTimeoutService toolTimeoutService;
    private final McpProxyController host;

    public McpProxyMappingRebuilder(McpProxyCatalog catalog, McpToolTimeoutService toolTimeoutService,
                                    McpProxyController host) {
        this.catalog = catalog;
        this.toolTimeoutService = toolTimeoutService;
        this.host = host;
    }

    public RebuildOutcome rebuild(String wsId, String toolName, HttpHeaders headers, String sessionId,
                                  McpProxyController.AccessContext access) {
        long startedMs = System.currentTimeMillis();
        Object monitor = host.refreshMonitors().computeIfAbsent(wsId, key -> new Object());
        synchronized (monitor) {
            Map<String, String> current = toolTimeoutService.mappingFor(wsId);
            String hit = current.get(toolName);
            if (hit != null) {
                log(wsId, toolName, false, "waiter_hit", startedMs, null);
                return new RebuildOutcome(hit, false, null);
            }
            if (toolTimeoutService.rebuiltForCurrentEpoch(wsId)) {
                log(wsId, toolName, false, "skipped_same_epoch", startedMs, null);
                return new RebuildOutcome(null, false, null);
            }
            MappingRefresh refresh = catalog.refreshToolMapping(wsId, McpProxyConstants.TOOLS_LIST_PROBE_BODY,
                    headers, sessionId, access, current, new ArrayList<>());
            toolTimeoutService.markRebuiltForCurrentEpoch(wsId);
            String rebuiltHit = toolTimeoutService.mappingFor(wsId).get(toolName);
            log(wsId, toolName, true,
                    rebuiltHit == null ? "absent_after_refresh" : "routed", startedMs, refresh);
            return new RebuildOutcome(rebuiltHit, true, refresh.failure());
        }
    }

    public void log(String wsId, String toolName, boolean rebuilt, String outcome,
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
}
