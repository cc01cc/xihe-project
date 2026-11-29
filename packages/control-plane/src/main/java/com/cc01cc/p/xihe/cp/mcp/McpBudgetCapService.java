package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class McpBudgetCapService {
    private static final Set<String> KINDS = Set.of("workspace", "session", "run");
    static final String MCP_TOKENS_UNSUPPORTED = "MCP_BUDGET_TOKENS_UNSUPPORTED";
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditLogger audit;

    public McpBudgetCapService(NamedParameterJdbcTemplate jdbc, AuditLogger audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<CapView> list(String kind, UUID scopeId) {
        UUID workspaceId = workspace(kind, scopeId);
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

    @Transactional
    public CapView put(McpBudgetCapController.CapRequest request) {
        UUID workspaceId = workspace(request.scopeKind(), request.scopeId());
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

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    public record CapView(String scopeKind, UUID scopeId, String serverName,
                          Long maxCalls, Long maxTokens, Long maxBytes, int softPct,
                          boolean matchedLiveServer) {
    }
}
