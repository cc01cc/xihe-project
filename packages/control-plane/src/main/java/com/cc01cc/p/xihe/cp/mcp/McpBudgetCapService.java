package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class McpBudgetCapService {
    private static final Set<String> KINDS = Set.of("instance", "workspace", "session", "run");
    private static final Set<String> PERIODS = Set.of("day", "month");
    static final String MCP_TOKENS_UNSUPPORTED = "MCP_BUDGET_TOKENS_UNSUPPORTED";
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditLogger audit;
    private final WorkspaceService workspaces;
    private final AuthzContext authzContext;
    private final RequesterAuthority requesterAuthority;
    private final SessionReadAccess sessionReadAccess;
    private final McpBudgetCapResolver resolver;

    public McpBudgetCapService(NamedParameterJdbcTemplate jdbc, AuditLogger audit,
                               WorkspaceService workspaces, AuthzContext authzContext,
                               RequesterAuthority requesterAuthority,
                               SessionReadAccess sessionReadAccess,
                               McpBudgetCapResolver resolver) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.workspaces = workspaces;
        this.authzContext = authzContext;
        this.requesterAuthority = requesterAuthority;
        this.sessionReadAccess = sessionReadAccess;
        this.resolver = resolver;
    }

    @Transactional(readOnly = true)
    public List<CapView> list(String kind, UUID scopeId) {
        if ("instance".equals(kind)) {
            return listInstance(scopeId);
        }
        UUID workspaceId = workspace(kind, scopeId);
        requireRead(kind, scopeId, workspaceId);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("kind", kind).addValue("scope", scopeId).addValue("workspace", workspaceId);
        // task-1545: maxTokens is always null on the read face — MCP calls expose no token
        // usage, so a stored token cap would name a dimension that can never be enforced.
        return jdbc.query("""
                SELECT c.scope_kind, c.scope_id, c.server_name, c.max_calls, c.max_tokens,
                       c.max_bytes, c.soft_pct,
                       (EXISTS (SELECT 1 FROM mcp_stdio_servers s
                                 WHERE s.workspace_id = :workspace AND s.enabled
                                   AND s.name = c.server_name)
                        OR EXISTS (SELECT 1 FROM mcp_remote_servers r
                                    WHERE r.workspace_id = :workspace AND r.enabled
                                      AND CAST(r.id AS text) = c.server_name)) AS matched
                  FROM mcp_budget_caps c
                 WHERE c.scope_kind = :kind AND c.scope_id = :scope
                 ORDER BY c.server_name
                """, params, (row, index) -> new CapView(row.getString("scope_kind"),
                row.getObject("scope_id", UUID.class), row.getString("server_name"),
                row.getObject("max_calls", Long.class), null,
                row.getObject("max_bytes", Long.class), row.getInt("soft_pct"),
                row.getBoolean("matched")));
    }

    /** task-1866: resolve the addressable budget scope and its authorization in one place. */
    @Transactional(readOnly = true)
    public McpBudgetScope resolveScope(String kind, UUID scopeId) {
        if ("instance".equals(kind)) {
            if (scopeId != null) {
                throw invalid("scopeId must be omitted for the instance layer");
            }
            requireInstanceAdmin();
            return new McpBudgetScope(kind, null, null, null, McpBudgetSessionPath.parse(""));
        }
        if (kind == null || !KINDS.contains(kind) || scopeId == null) {
            throw invalid("scopeKind must be workspace, session, or run and scopeId is required");
        }
        if ("workspace".equals(kind)) {
            UUID workspaceId = workspace(kind, scopeId);
            requireRead(kind, scopeId, workspaceId);
            return new McpBudgetScope(kind, scopeId, workspaceId, null,
                    McpBudgetSessionPath.parse(""));
        }
        if ("session".equals(kind)) {
            UUID workspaceId = workspace(kind, scopeId);
            requireRead(kind, scopeId, workspaceId);
            return new McpBudgetScope(kind, scopeId, workspaceId, null, fullPath(scopeId));
        }
        UUID workspaceId = workspace(kind, scopeId);
        requireRead(kind, scopeId, workspaceId);
        UUID sessionId = jdbc.queryForObject("""
                SELECT session_id FROM chat_runs WHERE id = :id
                """, new MapSqlParameterSource("id", scopeId), UUID.class);
        return new McpBudgetScope(kind, scopeId, workspaceId, scopeId, fullPath(sessionId));
    }

    /** Root -> leaf chain, identical to the dispatch path's provenance walk. */
    private McpBudgetSessionPath fullPath(UUID leaf) {
        if (leaf == null) {
            return McpBudgetSessionPath.parse("");
        }
        Deque<UUID> chain = new ArrayDeque<>();
        Set<UUID> seen = new HashSet<>();
        UUID cursor = leaf;
        while (cursor != null && seen.add(cursor)) {
            chain.addFirst(cursor);
            List<UUID> parent = jdbc.query("""
                    SELECT spawned_from_session_id FROM sessions WHERE id = :id
                    """, new MapSqlParameterSource("id", cursor),
                    (row, index) -> row.getObject(1, UUID.class));
            cursor = parent.isEmpty() ? null : parent.get(0);
        }
        StringBuilder text = new StringBuilder();
        for (UUID node : chain) {
            if (text.length() > 0) {
                text.append('/');
            }
            text.append(node);
        }
        return McpBudgetSessionPath.parse(text.toString());
    }

    @Transactional
    public CapView put(McpBudgetCapController.CapRequest request) {
        validateWriteScope(request);
        if ("instance".equals(request.scopeKind())) {
            return putInstance(request);
        }
        UUID workspaceId = workspace(request.scopeKind(), request.scopeId());
        requireWrite(request.scopeKind(), request.scopeId(), workspaceId);
        String server = request.serverName();
        if (server == null || server.isBlank() || !server.equals(server.trim())
                || server.startsWith("__") || server.length() > 255
                || server.chars().anyMatch(Character::isISOControl)) {
            throw invalid("serverName must be a nonblank external stdio name or remote UUID, "
                    + "at most 255 characters, without surrounding whitespace or a __ prefix");
        }
        if (negative(request.maxCalls()) || negative(request.maxBytes())) {
            throw invalid("cap values must be nonnegative");
        }
        if (request.maxTokens() != null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, MCP_TOKENS_UNSUPPORTED,
                    "MCP tool calls expose no token usage, so a token cap can never be "
                    + "enforced or settled. Do not set maxTokens on an MCP budget cap; use "
                    + "maxCalls or maxBytes instead.");
        }
        int softPct = request.softPct() == null ? 80 : request.softPct();
        if (softPct < 0 || softPct > 100) {
            throw invalid("softPct must be between 0 and 100");
        }
        requireParentCeiling(request.scopeKind(), request.scopeId(), workspaceId, server,
                request.maxCalls(), request.maxBytes());
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("kind", request.scopeKind()).addValue("scope", request.scopeId())
                .addValue("server", server).addValue("calls", request.maxCalls())
                .addValue("tokens", request.maxTokens()).addValue("bytes", request.maxBytes())
                .addValue("soft", softPct);
        jdbc.update("""
                INSERT INTO mcp_budget_caps
                    (scope_kind, scope_id, server_name, max_calls, max_tokens, max_bytes, soft_pct)
                VALUES (:kind, :scope, :server, :calls, :tokens, :bytes, :soft)
                ON CONFLICT (scope_kind, scope_id, server_name) DO UPDATE
                  SET max_calls = EXCLUDED.max_calls, max_tokens = EXCLUDED.max_tokens,
                      max_bytes = EXCLUDED.max_bytes, soft_pct = EXCLUDED.soft_pct
                """, params);
        audit.recordDurableChange(TenantContext.getUserId(), workspaceId.toString(),
                "mcp_budget_cap_updated", "mcp_budget_cap", request.scopeId().toString(),
                "scopeKind=" + request.scopeKind() + ";serverName=" + AuditLogger.escapeField(server));
        return list(request.scopeKind(), request.scopeId()).stream()
                .filter(cap -> server.equals(cap.serverName())).findFirst().orElseThrow();
    }

    /**
     * task-1866: the instance layer stores its cap in two existing rows. The calls/bytes cap is
     * the per-server budget row keyed by the deterministic instance scope UUID, while the
     * period and depth/fan-out limits stay in mcp_budget_instance_limits. A single PUT therefore
     * upserts both sides and reads them back as one view, never a second budget record.
     */
    private CapView putInstance(McpBudgetCapController.CapRequest request) {
        ValidatedPayload payload = validateInstanceRequest(request);
        String server = payload.server();
        requireInstanceAdmin();
        String period = payload.period();
        int softPct = payload.softPct();
        int depth = payload.depthLimit();
        int fanout = payload.runFanoutLimit();
        // The instance row is root-level; there is no parent to compare against.
        UUID scope = McpBudgetCapResolver.instanceScopeId(server);
        jdbc.update("""
                INSERT INTO mcp_budget_instance_limits
                    (server_name, period, max_calls, max_tokens, max_bytes, depth_limit,
                     run_fanout_limit)
                VALUES (:server, :period, :calls, NULL, :bytes, :depth, :fanout)
                ON CONFLICT (server_name, period) DO UPDATE
                  SET max_calls = EXCLUDED.max_calls,
                      max_tokens = NULL,
                      max_bytes = EXCLUDED.max_bytes,
                      depth_limit = EXCLUDED.depth_limit,
                      run_fanout_limit = EXCLUDED.run_fanout_limit
                """, new MapSqlParameterSource()
                .addValue("server", server).addValue("period", period)
                .addValue("calls", request.maxCalls()).addValue("bytes", request.maxBytes())
                .addValue("depth", depth).addValue("fanout", fanout));
        audit.recordInstanceDurableChange(TenantContext.getUserId(),
                "mcp_budget_cap_updated", "mcp_budget_cap", scope.toString(),
                "scopeKind=instance;serverName=" + AuditLogger.escapeField(server)
                        + ";period=" + period + ";depthLimit=" + depth
                        + ";runFanoutLimit=" + fanout);
        return listInstance(null).stream()
                .filter(cap -> server.equals(cap.serverName())).findFirst().orElseThrow();
    }

    /** task-1866: pure payload checks, split so a unit test can prove the refusal codes. */
    static ValidatedPayload validateInstanceRequest(McpBudgetCapController.CapRequest request) {
        if (request.scopeId() != null) {
            throw invalid("scopeId must be omitted for the instance layer");
        }
        String server = requireServerName(request.serverName());
        if (negative(request.maxCalls()) || negative(request.maxBytes())) {
            throw invalid("cap values must be nonnegative");
        }
        if (request.maxTokens() != null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, MCP_TOKENS_UNSUPPORTED,
                    "MCP tool calls expose no token usage, so a token cap can never be "
                            + "enforced or settled. Do not set maxTokens on an MCP budget cap; "
                            + "use maxCalls or maxBytes instead.");
        }
        String period = request.period() == null || request.period().isBlank()
                ? McpBudgetCapResolver.DEFAULT_PERIOD : request.period().trim();
        if (!PERIODS.contains(period)) {
            throw invalid("period must be day or month");
        }
        int softPct = request.softPct() == null ? 80 : request.softPct();
        if (softPct < 0 || softPct > 100) {
            throw invalid("softPct must be between 0 and 100");
        }
        int depth = request.depthLimit() == null
                ? McpBudgetCapResolver.DEFAULT_DEPTH_LIMIT : request.depthLimit();
        int fanout = request.runFanoutLimit() == null
                ? McpBudgetCapResolver.DEFAULT_RUN_FANOUT_LIMIT : request.runFanoutLimit();
        if (depth <= 0 || fanout <= 0) {
            throw invalid("depthLimit and runFanoutLimit must be positive");
        }
        return new ValidatedPayload(server, period, softPct, depth, fanout);
    }

    /** task-1866: the run layer is derived-only; refuse any write before touching storage. */
    static void validateWriteScope(McpBudgetCapController.CapRequest request) {
        if (request == null) {
            throw invalid("A cap is required");
        }
        if ("run".equals(request.scopeKind())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "MCP_BUDGET_RUN_LAYER_READ_ONLY",
                    "The run layer is a derived budget boundary and is read-only");
        }
    }

    private List<CapView> listInstance(UUID scopeId) {
        if (scopeId != null) {
            throw invalid("scopeId must be omitted for the instance layer");
        }
        requireInstanceAdmin();
        return jdbc.query("""
                SELECT l.server_name, l.period, l.max_calls, l.max_bytes,
                       COALESCE(c.soft_pct, 80) AS soft_pct,
                       l.depth_limit, l.run_fanout_limit
                  FROM mcp_budget_instance_limits l
                  LEFT JOIN mcp_budget_caps c
                    ON c.scope_kind = 'instance' AND c.server_name = l.server_name
                 ORDER BY l.server_name, l.period
                """, (row, index) -> new CapView("instance",
                McpBudgetCapResolver.instanceScopeId(row.getString("server_name")),
                row.getString("server_name"),
                row.getObject("max_calls", Long.class), null,
                row.getObject("max_bytes", Long.class), row.getInt("soft_pct"),
                true, row.getString("period"), row.getInt("depth_limit"),
                row.getInt("run_fanout_limit")));
    }

    private void requireRead(String kind, UUID scopeId, UUID workspaceId) {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        if ("workspace".equals(kind)) {
            requireWorkspaceRead(workspaceId, userId);
            return;
        }
        if ("run".equals(kind)) {
            UUID sessionId = jdbc.queryForObject(
                    "SELECT session_id FROM chat_runs WHERE id = :id",
                    new MapSqlParameterSource("id", scopeId), UUID.class);
            if (sessionId == null) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "MCP_BUDGET_SCOPE_NOT_FOUND",
                        "The run has no session attribution");
            }
            sessionReadAccess.requireReadable(userId, workspaceId.toString(),
                    sessionId.toString());
            return;
        }
        sessionReadAccess.requireReadable(userId, workspaceId.toString(), scopeId.toString());
    }

    private void requireWrite(String kind, UUID scopeId, UUID workspaceId) {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        if ("run".equals(kind)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "MCP_BUDGET_RUN_LAYER_READ_ONLY",
                    "The run layer is a derived budget boundary and is read-only");
        }
        UUID subject = uuid(userId);
        if ("workspace".equals(kind)) {
            if (!workspaces.isWorkspaceMember(workspaceId.toString(), userId)) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                        "Workspace not found");
            }
            if (authzContext.canWorkspaceAdmin(subject, workspaceId)) {
                return;
            }
            if (!requesterAuthority.holdsActionAtom(subject,
                    ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT, workspaceId)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "The workspace owner, a workspace admin, or "
                                + "WRITE_WORKSPACE_CONTENT is required to change this workspace's "
                                + "MCP budget");
            }
            return;
        }
        SessionReadAccess.Resolved resolved =
                sessionReadAccess.requireResolvedReadable(userId, workspaceId.toString(),
                        scopeId.toString());
        if (resolved.access().owner() || requesterAuthority.holdsActionAtom(subject,
                ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG, workspaceId)) {
            return;
        }
        throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "The session owner or MANAGE_SESSION_CONFIG is required to change this session's "
                        + "MCP budget");
    }

    /**
     * task-1866: a child row may tighten the parent but never widen it. This is checked at the
     * write boundary so the UI receives a readable 409 instead of a silently clamped value.
     */
    void requireParentCeiling(String kind, UUID scopeId, UUID workspaceId, String server,
                              Long calls, Long bytes) {
        McpBudgetTypes.Layer parent;
        if ("workspace".equals(kind)) {
            McpBudgetTypes.InstanceLimit instance = resolver.instanceLimit(server);
            parent = new McpBudgetTypes.Layer(McpBudgetTypes.LEVEL_INSTANCE,
                    McpBudgetCapResolver.instanceScopeId(server), server,
                    instance.maxCalls(), null, instance.maxBytes(), instance.softPct());
        } else {
            McpBudgetSessionPath path = fullPath(scopeId);
            List<UUID> nodes = path.nodes();
            McpBudgetSessionPath parentPath = McpBudgetSessionPath.parse(
                    nodes.size() <= 1 ? "" : joinNodes(nodes.subList(0, nodes.size() - 1)));
            McpBudgetTypes.Caps caps = resolver.resolve(server, workspaceId, parentPath, null, null);
            parent = caps.layers().get(caps.layers().size() - 1);
        }
        if (calls != null && parent.capCalls() != null && calls > parent.capCalls()) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "MCP_BUDGET_CAP_ABOVE_PARENT",
                    "maxCalls " + calls + " exceeds the parent cap " + parent.capCalls()
                            + " for server '" + server + "'");
        }
        if (bytes != null && parent.capBytes() != null && bytes > parent.capBytes()) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "MCP_BUDGET_CAP_ABOVE_PARENT",
                    "maxBytes " + bytes + " exceeds the parent cap " + parent.capBytes()
                            + " for server '" + server + "'");
        }
    }

    private static String joinNodes(List<UUID> nodes) {
        StringBuilder text = new StringBuilder();
        for (UUID node : nodes) {
            if (text.length() > 0) {
                text.append('/');
            }
            text.append(node);
        }
        return text.toString();
    }

    private void requireWorkspaceRead(UUID workspaceId, String userId) {
        if (!workspaces.isWorkspaceMember(workspaceId.toString(), userId)) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
    }

    private void requireInstanceAdmin() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        UUID subject = uuid(userId);
        if (subject == null || !authzContext.isInstanceAdmin(subject)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "cap:instance:admin is required for instance MCP budgets");
        }
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private UUID workspace(String kind, UUID scopeId) {
        if (kind == null || !KINDS.contains(kind) || scopeId == null) {
            throw invalid("scopeKind must be workspace, session, or run and scopeId is required");
        }
        String sql = switch (kind) {
            case "workspace" -> "SELECT id FROM workspaces WHERE id = :id";
            case "session" -> "SELECT workspace_id FROM sessions WHERE id = :id";
            case "run" -> "SELECT workspace_id FROM chat_runs WHERE id = :id";
            default -> throw invalid("invalid scopeKind");
        };
        List<UUID> rows = jdbc.query(sql, new MapSqlParameterSource("id", scopeId),
                (row, index) -> row.getObject(1, UUID.class));
        if (rows.isEmpty() || rows.get(0) == null) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "MCP_BUDGET_SCOPE_NOT_FOUND",
                    "The budget scope does not exist or has no workspace");
        }
        return rows.get(0);
    }

    private static boolean negative(Long value) {
        return value != null && value < 0;
    }

    private static String requireServerName(String raw) {
        String server = raw == null ? "" : raw.trim();
        if (server.isEmpty() || server.length() > 255
                || server.startsWith("__")
                || server.chars().anyMatch(Character::isISOControl)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "serverName must be a nonblank server name at most 255 characters, "
                            + "without surrounding whitespace or a __ prefix");
        }
        return server;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    public record CapView(String scopeKind, UUID scopeId, String serverName,
                          Long maxCalls, Long maxTokens, Long maxBytes, int softPct,
                          boolean matchedLiveServer, String period, Integer depthLimit,
                          Integer runFanoutLimit) {

        public CapView(String scopeKind, UUID scopeId, String serverName, Long maxCalls,
                       Long maxTokens, Long maxBytes, int softPct, boolean matchedLiveServer) {
            this(scopeKind, scopeId, serverName, maxCalls, maxTokens, maxBytes, softPct,
                    matchedLiveServer, null, null, null);
        }
    }

    record ValidatedPayload(String server, String period, int softPct, int depthLimit,
                            int runFanoutLimit) {
    }
}
