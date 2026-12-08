package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1524 (DEV-018 §2.3/§3.2): the SQL surface of the MCP budget ledger.
 *
 * <p>The conditional UPDATE is the concurrency primitive: the cap test and the increment happen
 * in one statement, so a zero row count means "this layer is at its cap" and the caller rolls the
 * whole transaction back. Counter rows are a projection of {@code mcp_budget_entries}.</p>
 */
@Repository
public class McpBudgetStore {

    private static final RowMapper<McpBudgetTypes.InstanceLimit> INSTANCE_LIMIT_MAPPER =
            (rs, rowNum) -> new McpBudgetTypes.InstanceLimit(
                    rs.getString("server_name"),
                    rs.getString("period"),
                    nullableLong(rs, "max_calls"),
                    nullableLong(rs, "max_bytes"),
                    nullableInt(rs, "soft_pct"),
                    rs.getInt("depth_limit"),
                    rs.getInt("run_fanout_limit"));

    private static final RowMapper<CapRow> CAP_MAPPER = (rs, rowNum) ->
            new CapRow(
                    nullableLong(rs, "max_calls"),
                    nullableLong(rs, "max_tokens"),
                    nullableLong(rs, "max_bytes"),
                    rs.getInt("soft_pct"));

    private static final String ENSURE_COUNTER = """
            INSERT INTO mcp_budget_counters
                (scope_kind, scope_id, server_name, window_start)
            VALUES (:kind, CAST(:scopeId AS UUID), :server, :window)
            ON CONFLICT (scope_kind, scope_id, server_name, window_start) DO NOTHING
            """;

    /**
     * H2 has no {@code ON CONFLICT}; the same insert-if-absent is a {@code MERGE} keyed on the
     * counter's primary key. PostgreSQL remains the only concurrency boundary the product relies
     * on (same split as {@code TriggerEventStore}); this branch keeps the Java-lifecycle lane able
     * to drive a user file-tool call.
     */
    private static final String ENSURE_COUNTER_H2 = """
            MERGE INTO mcp_budget_counters
                (scope_kind, scope_id, server_name, window_start)
            KEY (scope_kind, scope_id, server_name, window_start)
            VALUES (:kind, CAST(:scopeId AS UUID), :server, :window)
            """;

    private static final String RESERVE_LAYER = """
            UPDATE mcp_budget_counters
               SET reserved_calls = reserved_calls + :calls,
                   reserved_tokens = reserved_tokens + :tokens,
                   reserved_bytes = reserved_bytes + :bytes
             WHERE scope_kind = :kind
               AND scope_id = CAST(:scopeId AS UUID)
               AND server_name = :server
               AND window_start = :window
               AND (CAST(:capCalls AS BIGINT) IS NULL
                    OR reserved_calls + settled_calls + :calls <= :capCalls)
               AND (CAST(:capTokens AS BIGINT) IS NULL
                    OR reserved_tokens + settled_tokens + :tokens <= :capTokens)
               AND (CAST(:capBytes AS BIGINT) IS NULL
                    OR reserved_bytes + settled_bytes + :bytes <= :capBytes)
            """;

    private static final String SETTLE_LAYER = """
            UPDATE mcp_budget_counters
               SET reserved_calls = GREATEST(reserved_calls - :estCalls, 0),
                   reserved_tokens = GREATEST(reserved_tokens - :estTokens, 0),
                   reserved_bytes = GREATEST(reserved_bytes - :estBytes, 0),
                   settled_calls = settled_calls + :actualCalls,
                   settled_tokens = settled_tokens + :actualTokens,
                   settled_bytes = settled_bytes + :actualBytes
             WHERE scope_kind = :kind
               AND scope_id = CAST(:scopeId AS UUID)
               AND server_name = :server
               AND window_start = :window
            """;

    private static final String RELEASE_LAYER = """
            UPDATE mcp_budget_counters
               SET reserved_calls = GREATEST(reserved_calls - :estCalls, 0),
                   reserved_tokens = GREATEST(reserved_tokens - :estTokens, 0),
                   reserved_bytes = GREATEST(reserved_bytes - :estBytes, 0)
             WHERE scope_kind = :kind
               AND scope_id = CAST(:scopeId AS UUID)
               AND server_name = :server
               AND window_start = :window
            """;

    private static final String READ_LAYER = """
            SELECT reserved_calls + settled_calls AS used_calls,
                   reserved_tokens + settled_tokens AS used_tokens,
                   reserved_bytes + settled_bytes AS used_bytes
              FROM mcp_budget_counters
             WHERE scope_kind = :kind
               AND scope_id = CAST(:scopeId AS UUID)
               AND server_name = :server
               AND window_start = :window
            """;

    private static final String INSERT_ENTRY = """
            INSERT INTO mcp_budget_entries
                (id, operation_item_id, phase, workspace_id, server_name, principal_id, run_id,
                 session_id, session_path, calls, tokens, bytes, outcome, cap_level, created_at)
            VALUES
                (CAST(:id AS UUID), CAST(:item AS UUID), :phase, CAST(:workspace AS UUID), :server,
                 CAST(:principal AS UUID), CAST(:run AS UUID), CAST(:session AS UUID),
                 :path, :calls, :tokens, :bytes, :outcome, :capLevel, :createdAt)
            """;

    private static final String INSERT_REJECTED = INSERT_ENTRY
            + " ON CONFLICT (operation_item_id, phase) DO NOTHING\n";

    private static final String UPSERT_INSTANCE_LIMIT = """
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
            """;

    private static final String UPSERT_INSTANCE_LIMIT_H2 = """
            MERGE INTO mcp_budget_instance_limits
                (server_name, period, max_calls, max_tokens, max_bytes, depth_limit,
                 run_fanout_limit)
            KEY (server_name, period)
            VALUES (:server, :period, :calls, NULL, :bytes, :depth, :fanout)
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final boolean h2;

    public McpBudgetStore(DataSource dataSource) {
        this.jdbc = new NamedParameterJdbcTemplate(dataSource);
        this.h2 = isH2(dataSource);
    }

    private static boolean isH2(DataSource dataSource) {
        try (var connection = dataSource.getConnection()) {
            return "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        } catch (SQLException unavailable) {
            return false;
        }
    }

    public List<McpBudgetTypes.InstanceLimit> findInstanceLimits(String serverName) {
        return jdbc.query("""
                SELECT server_name, period, max_calls, max_tokens, max_bytes,
                       depth_limit, run_fanout_limit,
                       COALESCE((SELECT soft_pct FROM mcp_budget_caps
                                   WHERE scope_kind = 'instance'
                                     AND scope_id = :scopeId
                                     AND server_name = :server), 80) AS soft_pct
                  FROM mcp_budget_instance_limits
                 WHERE server_name = :server
                 ORDER BY period
                """, new MapSqlParameterSource("server", serverName)
                .addValue("scopeId", instanceScopeId(serverName)), INSTANCE_LIMIT_MAPPER);
    }

    /** task-1866: upsert the instance hard bounds (calls/bytes/period/depth/fanout). */
    public void upsertInstanceLimit(String serverName, String period, Long maxCalls,
                                    Long maxBytes, int depthLimit, int runFanoutLimit) {
        jdbc.update(h2 ? UPSERT_INSTANCE_LIMIT_H2 : UPSERT_INSTANCE_LIMIT,
                new MapSqlParameterSource("server", serverName)
                .addValue("period", period)
                .addValue("calls", maxCalls, Types.BIGINT)
                .addValue("bytes", maxBytes, Types.BIGINT)
                .addValue("depth", depthLimit)
                .addValue("fanout", runFanoutLimit));
    }

    public Optional<CapRow> findCap(String kind, UUID scopeId, String serverName) {
        List<CapRow> rows = jdbc.query("""
                SELECT max_calls, max_tokens, max_bytes, soft_pct
                  FROM mcp_budget_caps
                 WHERE scope_kind = :kind
                   AND scope_id = CAST(:scopeId AS UUID)
                   AND server_name = :server
                """, scopeParams(kind, scopeId, serverName), CAP_MAPPER);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void ensureCounter(McpBudgetTypes.Layer layer, String serverName, Instant windowStart) {
        jdbc.update(h2 ? ENSURE_COUNTER_H2 : ENSURE_COUNTER,
                counterParams(layer, serverName, windowStart));
    }

    public boolean reserveLayer(McpBudgetTypes.Layer layer, String serverName, Instant windowStart,
                                McpBudgetTypes.Estimate estimate) {
        MapSqlParameterSource params = counterParams(layer, serverName, windowStart)
                .addValue("calls", estimate.calls())
                .addValue("tokens", estimate.tokens())
                .addValue("bytes", estimate.bytes())
                .addValue("capCalls", layer.capCalls(), Types.BIGINT)
                .addValue("capTokens", layer.capTokens(), Types.BIGINT)
                .addValue("capBytes", layer.capBytes(), Types.BIGINT);
        return jdbc.update(RESERVE_LAYER, params) == 1;
    }

    public void settleLayer(McpBudgetTypes.Layer layer, String serverName, Instant windowStart,
                            McpBudgetTypes.Estimate estimate, McpBudgetTypes.Estimate actual) {
        MapSqlParameterSource params = counterParams(layer, serverName, windowStart)
                .addValue("estCalls", estimate.calls())
                .addValue("estTokens", estimate.tokens())
                .addValue("estBytes", estimate.bytes())
                .addValue("actualCalls", actual.calls())
                .addValue("actualTokens", actual.tokens())
                .addValue("actualBytes", actual.bytes());
        jdbc.update(SETTLE_LAYER, params);
    }

    public void releaseLayer(McpBudgetTypes.Layer layer, String serverName, Instant windowStart,
                             McpBudgetTypes.Estimate estimate) {
        MapSqlParameterSource params = counterParams(layer, serverName, windowStart)
                .addValue("estCalls", estimate.calls())
                .addValue("estTokens", estimate.tokens())
                .addValue("estBytes", estimate.bytes());
        jdbc.update(RELEASE_LAYER, params);
    }

    public McpBudgetTypes.Reading readLayer(McpBudgetTypes.Layer layer, String serverName,
                                            Instant windowStart) {
        List<McpBudgetTypes.Reading> rows = jdbc.query(READ_LAYER,
                counterParams(layer, serverName, windowStart),
                (rs, rowNum) -> new McpBudgetTypes.Reading(
                        layer.kind(), layer.scopeId(), layer.capCalls(), layer.capTokens(),
                        layer.capBytes(), rs.getLong("used_calls"), rs.getLong("used_tokens"),
                        rs.getLong("used_bytes")));
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        return new McpBudgetTypes.Reading(layer.kind(), layer.scopeId(), layer.capCalls(),
                layer.capTokens(), layer.capBytes(), 0L, 0L, 0L);
    }

    public UUID insertReserved(UUID entryId, UUID operationItemId, UUID workspaceId,
                               String serverName, UUID principalId, UUID runId, UUID sessionId,
                               String sessionPath, McpBudgetTypes.Estimate estimate,
                               Instant createdAt) {
        jdbc.update(INSERT_ENTRY, entryParams(entryId, operationItemId,
                McpBudgetTypes.PHASE_RESERVED, workspaceId, serverName, principalId, runId,
                sessionId, sessionPath, estimate, null, null, createdAt));
        return entryId;
    }

    public void insertSettled(McpBudgetTypes.Reservation reservation,
                              McpBudgetTypes.Estimate actual, String outcome, Instant createdAt) {
        jdbc.update(INSERT_ENTRY, entryParams(UUID.randomUUID(), reservation.operationItemId(),
                McpBudgetTypes.PHASE_SETTLED, reservation.workspaceId(), reservation.serverName(),
                reservation.principalId(), reservation.runId(), reservation.sessionId(),
                reservation.sessionPath(), actual, outcome, null, createdAt));
    }

    public void insertReleased(McpBudgetTypes.Reservation reservation,
                               McpBudgetTypes.Estimate estimate, String outcome, Instant createdAt) {
        jdbc.update(INSERT_ENTRY, entryParams(UUID.randomUUID(), reservation.operationItemId(),
                McpBudgetTypes.PHASE_RELEASED, reservation.workspaceId(), reservation.serverName(),
                reservation.principalId(), reservation.runId(), reservation.sessionId(),
                reservation.sessionPath(), estimate, outcome, null, createdAt));
    }

    public boolean insertRejected(UUID operationItemId, UUID workspaceId, String serverName,
                               UUID principalId, UUID runId, UUID sessionId, String sessionPath,
                               String capLevel, Instant createdAt) {
        return jdbc.update(INSERT_REJECTED, entryParams(UUID.randomUUID(), operationItemId,
                McpBudgetTypes.PHASE_RELEASED, workspaceId, serverName, principalId, runId,
                sessionId, sessionPath, new McpBudgetTypes.Estimate(0L, 0L, 0L), "rejected",
                capLevel, createdAt)) == 1;
    }

    public String existingAuditWorkspace(UUID workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM workspaces WHERE id = :id)",
                new MapSqlParameterSource("id", workspaceId), Boolean.class);
        return Boolean.TRUE.equals(exists) ? workspaceId.toString() : null;
    }

    public String existingAuditUser(UUID principalId) {
        if (principalId == null) {
            return null;
        }
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = :id)",
                new MapSqlParameterSource("id", principalId), Boolean.class);
        return Boolean.TRUE.equals(exists) ? principalId.toString() : null;
    }

    public Optional<McpBudgetTypes.Reservation> findReservation(UUID operationItemId) {
        List<McpBudgetTypes.Reservation> rows = jdbc.query("""
                SELECT id, operation_item_id, workspace_id, server_name, principal_id, run_id,
                       session_id, session_path, calls, tokens, bytes, created_at
                  FROM mcp_budget_entries
                 WHERE operation_item_id = CAST(:item AS UUID)
                   AND phase = 'reserved'
                """, new MapSqlParameterSource("item", operationItemId.toString()),
                (rs, rowNum) -> new McpBudgetTypes.Reservation(
                        nullableUuid(rs, "id"),
                        nullableUuid(rs, "operation_item_id"),
                        nullableUuid(rs, "workspace_id"),
                        rs.getString("server_name"),
                        nullableUuid(rs, "principal_id"),
                        nullableUuid(rs, "run_id"),
                        nullableUuid(rs, "session_id"),
                        rs.getString("session_path"),
                        new McpBudgetTypes.Estimate(rs.getLong("calls"), rs.getLong("tokens"),
                                rs.getLong("bytes")),
                        rs.getTimestamp("created_at").toInstant()));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * task-1545 (DEV-018 §5.2): at most one soft-threshold audit row per window, server and
     * threshold. The audit row is keyed by the window start in {@code resource_id} and carries
     * the numeric threshold in its detail, so the caller can test "already emitted" with one
     * indexed action lookup and never needs a second read table.
     */
    public List<String> softThresholdAuditDetails(String workspaceId, Instant windowStart) {
        return jdbc.query("""
                SELECT details FROM audit_logs
                 WHERE action = 'mcp_budget_soft_threshold'
                   AND CAST(workspace_id AS text) = :workspace
                   AND resource_id = :window
                """, new MapSqlParameterSource()
                .addValue("workspace", workspaceId)
                .addValue("window", windowStart.toString()),
                (rs, rowNum) -> rs.getString("details"));
    }

    /**
     * task-1545: serializes "check then insert" for one workspace window inside the caller's
     * transaction, so two concurrent settlements cannot both believe no soft row exists. The
     * two-key form takes {@code int4} arguments, so the UUID halves are narrowed (collision
     * means serialization, never a lost row) and the window epoch seconds are folded in.
     */
    public void lockSoftThreshold(String workspaceId, Instant windowStart) {
        UUID workspace = UUID.fromString(workspaceId);
        int key1 = (int) workspace.getMostSignificantBits();
        int key2 = (int) (workspace.getLeastSignificantBits() ^ windowStart.getEpochSecond());
        jdbc.query("SELECT pg_advisory_xact_lock(:key1, :key2)",
                new MapSqlParameterSource("key1", key1).addValue("key2", key2),
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                });
    }

    public boolean hasPhase(UUID operationItemId, String phase) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM mcp_budget_entries
                 WHERE operation_item_id = CAST(:item AS UUID) AND phase = :phase
                """, new MapSqlParameterSource("item", operationItemId.toString())
                .addValue("phase", phase), Long.class);
        return count != null && count > 0;
    }

    private static MapSqlParameterSource scopeParams(String kind, UUID scopeId, String serverName) {
        return new MapSqlParameterSource()
                .addValue("kind", kind)
                .addValue("scopeId", scopeId.toString())
                .addValue("server", serverName);
    }

    private static MapSqlParameterSource counterParams(McpBudgetTypes.Layer layer,
                                                       String serverName, Instant windowStart) {
        return new MapSqlParameterSource()
                .addValue("kind", layer.kind())
                .addValue("scopeId", layer.counterScopeId().toString())
                .addValue("server", serverName)
                .addValue("window", OffsetDateTime.ofInstant(windowStart, ZoneOffset.UTC));
    }

    private static MapSqlParameterSource entryParams(UUID id, UUID operationItemId, String phase,
                                                     UUID workspaceId, String serverName,
                                                     UUID principalId, UUID runId, UUID sessionId,
                                                     String sessionPath,
                                                     McpBudgetTypes.Estimate cost, String outcome,
                                                     String capLevel, Instant createdAt) {
        return new MapSqlParameterSource()
                .addValue("id", id.toString())
                .addValue("item", operationItemId.toString())
                .addValue("phase", phase)
                .addValue("workspace", workspaceId == null ? null : workspaceId.toString())
                .addValue("server", serverName)
                .addValue("principal", principalId == null ? null : principalId.toString())
                .addValue("run", runId == null ? null : runId.toString())
                .addValue("session", sessionId == null ? null : sessionId.toString())
                .addValue("path", sessionPath)
                .addValue("calls", cost.calls())
                .addValue("tokens", cost.tokens())
                .addValue("bytes", cost.bytes())
                .addValue("outcome", outcome)
                .addValue("capLevel", capLevel)
                .addValue("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static UUID instanceScopeId(String serverName) {
        return McpBudgetCapResolver.instanceScopeId(serverName);
    }

    private static UUID nullableUuid(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : (UUID) value;
    }

    /** One scope's stored cap row; null columns inherit the parent effective cap. */
    public record CapRow(Long maxCalls, Long maxTokens, Long maxBytes, int softPct) {
    }
}
