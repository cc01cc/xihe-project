package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1524 (DEV-018 §2.1/§2.4): resolves the effective cap of every node on a session path.
 *
 * <p>A stored child cap is clamped to its parent and a null cap inherits the parent, so the
 * effective chain is always {@code run <= session <= ... <= workspace <= instance}. Clamping is
 * deliberate: a misconfigured child row may never widen the parent's pool.</p>
 */
@Service
public class McpBudgetCapResolver {

    private static final Logger logger = LoggerFactory.getLogger(McpBudgetCapResolver.class);

    static final int DEFAULT_DEPTH_LIMIT = 3;
    static final int DEFAULT_RUN_FANOUT_LIMIT = 8;
    static final String DEFAULT_PERIOD = "month";
    static final int DEFAULT_SOFT_PCT = 80;

    private final McpBudgetStore store;

    public McpBudgetCapResolver(McpBudgetStore store) {
        this.store = store;
    }

    public McpBudgetTypes.Caps resolve(String serverName, UUID workspaceId,
                                       McpBudgetSessionPath path, UUID runId, Instant now) {
        String server = requireServer(serverName);
        if (workspaceId == null) {
            throw invalid("workspaceId is required");
        }
        McpBudgetSessionPath sessionPath = path == null ? McpBudgetSessionPath.parse("") : path;
        McpBudgetTypes.InstanceLimit limit = instanceLimit(server);
        Instant windowStart = windowStart(now == null ? Instant.now() : now, limit.period());

        List<McpBudgetTypes.Layer> layers = new ArrayList<>();
        McpBudgetTypes.Layer instance = new McpBudgetTypes.Layer(
                McpBudgetTypes.LEVEL_INSTANCE,
                instanceScopeId(server),
                server,
                limit.maxCalls(),
                null,
                limit.maxBytes(),
                limit.softPct());
        layers.add(instance);

        McpBudgetTypes.Layer workspace = clamp(instance, storedLayer(
                McpBudgetTypes.LEVEL_WORKSPACE, workspaceId, workspaceId.toString(), server));
        layers.add(workspace);

        McpBudgetTypes.Layer parent = workspace;
        for (UUID node : sessionPath.nodes()) {
            parent = clamp(parent, storedLayer(
                    McpBudgetTypes.LEVEL_SESSION, node, node.toString(), server));
            layers.add(parent);
        }
        if (runId != null) {
            layers.add(clamp(parent, storedLayer(
                    McpBudgetTypes.LEVEL_RUN, runId, runId.toString(), server)));
        }
        return new McpBudgetTypes.Caps(server, limit.period(), windowStart, layers,
                limit.depthLimit(), limit.runFanoutLimit());
    }

    /**
     * task-1866: the read face needs both the stored child value and the inherited effective
     * value, not only the clamped chain {@link #resolve} returns. This method shares the same
     * stored rows and the same tighten order; it never re-evaluates a different policy.
     */
    public McpBudgetTypes.DetailedCaps resolveDetailed(String serverName, UUID workspaceId,
                                                       McpBudgetSessionPath path, UUID runId,
                                                       Instant now) {
        String server = requireServer(serverName);
        if (workspaceId == null) {
            throw invalid("workspaceId is required");
        }
        McpBudgetSessionPath sessionPath = path == null ? McpBudgetSessionPath.parse("") : path;
        McpBudgetTypes.InstanceLimit limit = instanceLimit(server);
        Instant windowStart = windowStart(now == null ? Instant.now() : now, limit.period());
        List<McpBudgetTypes.DetailedLayer> layers = new ArrayList<>();
        McpBudgetTypes.DetailedLayer instance = new McpBudgetTypes.DetailedLayer(
                McpBudgetTypes.LEVEL_INSTANCE, instanceScopeId(server), server,
                limit.maxCalls(), limit.maxBytes(), limit.softPct(),
                limit.maxCalls(), limit.maxBytes(), limit.softPct(),
                McpBudgetTypes.LEVEL_INSTANCE, McpBudgetTypes.LEVEL_INSTANCE);
        layers.add(instance);
        McpBudgetTypes.DetailedLayer parent = instance;
        parent = clampDetailed(parent, storedDetailed(
                McpBudgetTypes.LEVEL_WORKSPACE, workspaceId, workspaceId.toString(), server));
        layers.add(parent);
        for (UUID node : sessionPath.nodes()) {
            parent = clampDetailed(parent, storedDetailed(
                    McpBudgetTypes.LEVEL_SESSION, node, node.toString(), server));
            layers.add(parent);
        }
        if (runId != null) {
            parent = clampDetailed(parent, storedDetailed(
                    McpBudgetTypes.LEVEL_RUN, runId, runId.toString(), server));
            layers.add(parent);
        }
        return new McpBudgetTypes.DetailedCaps(server, limit.period(), windowStart, layers,
                limit.depthLimit(), limit.runFanoutLimit());
    }

    public void checkDepth(McpBudgetTypes.Caps caps, McpBudgetSessionPath path,
                           Integer sessionDepthLimit) {
        int limit = sessionDepthLimit == null
                ? caps.depthLimit()
                : Math.min(caps.depthLimit(), sessionDepthLimit);
        if (path.depth() > limit) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "MCP_BUDGET_DEPTH_EXCEEDED",
                    "MCP session depth " + path.depth() + " exceeds the limit " + limit)
                    .withExtra(depthExtra(caps.serverName(), path.depth(), limit));
        }
    }

    public void checkFanout(String serverName, int activeChildren, Integer sessionFanoutLimit) {
        McpBudgetTypes.InstanceLimit limit = instanceLimit(requireServer(serverName));
        int effective = sessionFanoutLimit == null
                ? limit.runFanoutLimit()
                : Math.min(limit.runFanoutLimit(), sessionFanoutLimit);
        if (activeChildren >= effective) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "MCP_BUDGET_FANOUT_EXCEEDED",
                    "MCP run fanout " + (activeChildren + 1) + " exceeds the limit " + effective)
                    .withExtra(fanoutExtra(serverName, activeChildren, effective));
        }
    }

    private McpBudgetTypes.Layer storedLayer(String kind, UUID scopeId, String publicScopeId,
                                             String serverName) {
        Optional<McpBudgetStore.CapRow> row = store.findCap(kind, scopeId, serverName);
        if (row.isEmpty()) {
            return new McpBudgetTypes.Layer(kind, scopeId, publicScopeId, null, null, null,
                    null);
        }
        McpBudgetStore.CapRow cap = row.get();
        return new McpBudgetTypes.Layer(kind, scopeId, publicScopeId,
                cap.maxCalls(), tokenCapOrNull(kind, serverName, cap.maxTokens()),
                cap.maxBytes(), cap.softPct());
    }

    private McpBudgetTypes.DetailedLayer storedDetailed(String kind, UUID scopeId,
                                                        String publicScopeId,
                                                        String serverName) {
        Optional<McpBudgetStore.CapRow> row = store.findCap(kind, scopeId, serverName);
        if (row.isEmpty()) {
            return new McpBudgetTypes.DetailedLayer(kind, scopeId, publicScopeId,
                    null, null, null, null, null, DEFAULT_SOFT_PCT,
                    kind, kind);
        }
        McpBudgetStore.CapRow cap = row.get();
        return new McpBudgetTypes.DetailedLayer(kind, scopeId, publicScopeId,
                cap.maxCalls(), cap.maxBytes(), cap.softPct(), cap.maxCalls(), cap.maxBytes(),
                cap.softPct(), kind, kind);
    }

    private static McpBudgetTypes.DetailedLayer clampDetailed(
            McpBudgetTypes.DetailedLayer parent, McpBudgetTypes.DetailedLayer child) {
        Long calls = tighten(parent.kind(), child.kind(), parent.effectiveCalls(),
                child.effectiveCalls(), "calls");
        Long bytes = tighten(parent.kind(), child.kind(), parent.effectiveBytes(),
                child.effectiveBytes(), "bytes");
        String callsSource = calls == null || calls.equals(child.effectiveCalls())
                ? child.sourceCalls() : parent.sourceCalls();
        String bytesSource = bytes == null || bytes.equals(child.effectiveBytes())
                ? child.sourceBytes() : parent.sourceBytes();
        return new McpBudgetTypes.DetailedLayer(child.kind(), child.counterScopeId(),
                child.scopeId(), child.configuredCalls(), child.configuredBytes(),
                child.configuredSoftPct(), calls, bytes,
                child.configuredSoftPct() == null ? parent.effectiveSoftPct()
                        : child.configuredSoftPct(), callsSource, bytesSource);
    }

    /**
     * task-1545 (DEV-018 §5.2 boundary): MCP responses carry no token usage, so a token cap can
     * never be settled. New writes are refused by {@code McpBudgetCapService}; a row that
     * predates that refusal is surfaced here instead of silently pretending to enforce a
     * dimension that always reads zero.
     */
    private static Long tokenCapOrNull(String kind, String serverName, Long maxTokens) {
        if (maxTokens == null) {
            return null;
        }
        logger.warn("[MCP_BUDGET] event=token_cap_unsupported level={} server={} value={}",
                kind, serverName, maxTokens);
        return null;
    }

    McpBudgetTypes.InstanceLimit instanceLimit(String serverName) {
        List<McpBudgetTypes.InstanceLimit> rows = store.findInstanceLimits(serverName);
        if (rows.size() > 1) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_BUDGET_PERIOD_CONFLICT",
                    "Server '" + serverName + "' has more than one budget period row");
        }
        if (rows.isEmpty()) {
            return new McpBudgetTypes.InstanceLimit(serverName, DEFAULT_PERIOD, null, null,
                    DEFAULT_SOFT_PCT,
                    DEFAULT_DEPTH_LIMIT, DEFAULT_RUN_FANOUT_LIMIT);
        }
        return rows.get(0);
    }

    private static McpBudgetTypes.Layer clamp(McpBudgetTypes.Layer parent,
                                              McpBudgetTypes.Layer child) {
        return new McpBudgetTypes.Layer(child.kind(), child.counterScopeId(), child.scopeId(),
                tighten(parent.kind(), child.kind(), parent.capCalls(), child.capCalls(), "calls"),
                tighten(parent.kind(), child.kind(), parent.capTokens(), child.capTokens(), "tokens"),
                tighten(parent.kind(), child.kind(), parent.capBytes(), child.capBytes(), "bytes"),
                child.softPct() == null ? parent.softPct() : child.softPct());
    }

    private static Long tighten(String parentKind, String childKind, Long parent, Long child,
                                String metric) {
        if (child == null) {
            return parent;
        }
        if (parent == null) {
            return child;
        }
        if (child > parent) {
            logger.warn("[MCP_BUDGET] event=cap_clamped parent={} child={} metric={} "
                            + "parentCap={} childCap={}",
                    parentKind, childKind, metric, parent, child);
            return parent;
        }
        return child;
    }

    static Instant windowStart(Instant now, String period) {
        ZonedDateTime utc = now.atZone(ZoneOffset.UTC);
        if ("day".equals(period)) {
            return utc.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        return utc.withDayOfMonth(1).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    static UUID instanceScopeId(String serverName) {
        return UUID.nameUUIDFromBytes(
                ("mcp-budget-instance:" + serverName).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> depthExtra(String serverName, int depth, int limit) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("serverName", serverName);
        extra.put("level", McpBudgetTypes.LEVEL_INSTANCE);
        extra.put("depth", depth);
        extra.put("limit", limit);
        return extra;
    }

    private static Map<String, Object> fanoutExtra(String serverName, int activeChildren,
                                                   int limit) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("serverName", serverName);
        extra.put("level", McpBudgetTypes.LEVEL_INSTANCE);
        extra.put("activeChildren", activeChildren);
        extra.put("limit", limit);
        return extra;
    }

    private static String requireServer(String raw) {
        String server = raw == null ? "" : raw.trim();
        if (server.isEmpty()) {
            throw invalid("serverName is required");
        }
        return server;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
