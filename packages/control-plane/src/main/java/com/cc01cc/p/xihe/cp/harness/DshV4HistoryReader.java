package com.cc01cc.p.xihe.cp.harness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only view over the DSH {@code session.v4} projection domain.
 *
 * <p>The projection is optional: a source session may exist only in the
 * generic five-table slice. In that case this reader returns empty and the
 * caller must say the DSH detail is unavailable instead of inventing a tree.
 * Event rows are already normalized projection rows; raw replay stays in
 * {@link HarnessReplayService}.</p>
 */
@Service
public class DshV4HistoryReader {

    private static final int MAX_EVENT_REFS = 500;
    private static final int MAX_SUMMARY_CHARS = 600;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public DshV4HistoryReader(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Optional<DshDetail> read(UUID workspaceId, UUID harnessSessionId) {
        requireWorkspace(workspaceId);
        if (harnessSessionId == null) {
            return Optional.empty();
        }
        return inWorkspace(workspaceId, ignored -> {
            Optional<SessionRow> session = jdbc.query(
                    "SELECT d.id, d.source_session_id, d.parent_session_id, d.origin,"
                            + " d.delegation_depth, d.format_version, d.adapter_version,"
                            + " d.normalized_schema_version, d.title, d.cwd_label,"
                            + " d.started_at, d.ended_at, d.agent_preset, d.completeness"
                            + " FROM harness_dsh_v4_sessions d"
                            + " JOIN harness_sessions hs"
                            + "   ON hs.workspace_id = d.workspace_id"
                            + "  AND hs.source_id = d.source_id"
                            + "  AND hs.source_session_id = d.source_session_id"
                            + " WHERE d.workspace_id = ? AND hs.id = ?",
                    (rs, rowNum) -> session(rs),
                    workspaceId, harnessSessionId).stream().findFirst();
            if (session.isEmpty()) {
                return Optional.empty();
            }
            SessionRow row = session.get();
            List<Edge> edges = jdbc.query(
                    "SELECT parent_session_id, child_session_id, relation_type, depth, source_seq"
                            + " FROM harness_dsh_v4_session_edges"
                            + " WHERE workspace_id = ? AND session_id = ?"
                            + " ORDER BY depth, source_seq, child_session_id",
                    (rs, rowNum) -> new Edge(
                            rs.getString("parent_session_id"),
                            rs.getString("child_session_id"),
                            rs.getString("relation_type"),
                            rs.getInt("depth"),
                            rs.getLong("source_seq")),
                    workspaceId, row.id());
            List<Task> tasks = jdbc.query(
                    "SELECT team_id, task_id, revision, subject, description, status,"
                            + " owner_id, owner_name, blocked_by::text AS blocked_by,"
                            + " write_scopes::text AS write_scopes,"
                            + " source_seq_first, source_seq_last, deleted"
                            + " FROM harness_dsh_v4_tasks"
                            + " WHERE workspace_id = ? AND session_id = ?"
                            + " ORDER BY team_id, task_id",
                    (rs, rowNum) -> new Task(
                            rs.getString("team_id"),
                            rs.getString("task_id"),
                            rs.getLong("revision"),
                            rs.getString("subject"),
                            rs.getString("description"),
                            rs.getString("status"),
                            rs.getString("owner_id"),
                            rs.getString("owner_name"),
                            rs.getString("blocked_by"),
                            rs.getString("write_scopes"),
                            rs.getLong("source_seq_first"),
                            rs.getLong("source_seq_last"),
                            rs.getBoolean("deleted")),
                    workspaceId, row.id());
            List<Todo> todos = jdbc.query(
                    "SELECT snapshot_seq, position, content, status"
                            + " FROM harness_dsh_v4_todos"
                            + " WHERE workspace_id = ? AND session_id = ?"
                            + " ORDER BY position",
                    (rs, rowNum) -> new Todo(
                            rs.getLong("snapshot_seq"),
                            rs.getInt("position"),
                            rs.getString("content"),
                            rs.getString("status")),
                    workspaceId, row.id());
            List<Subagent> subagents = jdbc.query(
                    "SELECT child_session_id, kind, label, mode, edge_matched, source_seq"
                            + " FROM harness_dsh_v4_subagents"
                            + " WHERE workspace_id = ? AND session_id = ?"
                            + " ORDER BY source_seq, child_session_id",
                    (rs, rowNum) -> new Subagent(
                            rs.getString("child_session_id"),
                            rs.getString("kind"),
                            rs.getString("label"),
                            rs.getString("mode"),
                            rs.getBoolean("edge_matched"),
                            rs.getLong("source_seq")),
                    workspaceId, row.id());
            List<EventRef> eventRefs = eventRefs(workspaceId, row.id());
            return Optional.of(new DshDetail(
                    row.sourceSessionId(),
                    row.parentSessionId(),
                    row.origin(),
                    row.delegationDepth(),
                    row.formatVersion(),
                    row.adapterVersion(),
                    row.normalizedSchemaVersion(),
                    row.title(),
                    row.cwdLabel(),
                    row.startedAt(),
                    row.endedAt(),
                    row.agentPreset(),
                    row.completeness(),
                    edges,
                    tasks,
                    todos,
                    subagents,
                    approvals(eventRefs),
                    jobs(eventRefs),
                    diffs(row.sourceSessionId(), eventRefs)));
        });
    }

    private List<EventRef> eventRefs(UUID workspaceId, UUID sessionId) {
        return jdbc.query(
                "SELECT source_seq, event_type, tool_name, occurred_at, content_text,"
                        + " data_json, payload_truncated"
                        + " FROM harness_dsh_v4_events"
                        + " WHERE workspace_id = ? AND session_id = ?"
                        + "   AND (event_type IN ('approval/asked', 'approval/decided',"
                        + "        'job/registered', 'job/settled')"
                        + "        OR event_type LIKE 'tool/%')"
                        + " ORDER BY source_seq"
                        + " LIMIT ?",
                (rs, rowNum) -> new EventRef(
                        rs.getLong("source_seq"),
                        rs.getString("event_type"),
                        rs.getString("tool_name"),
                        instant(rs, "occurred_at"),
                        preview(rs.getString("content_text")),
                        rs.getString("data_json"),
                        rs.getBoolean("payload_truncated")),
                workspaceId, sessionId, MAX_EVENT_REFS);
    }

    private static List<ApprovalPair> approvals(List<EventRef> events) {
        Map<String, EventRef> asked = new LinkedHashMap<>();
        Map<String, EventRef> decided = new LinkedHashMap<>();
        List<ApprovalPair> unpaired = new ArrayList<>();
        for (EventRef event : events) {
            if (!event.eventType().startsWith("approval/")) {
                continue;
            }
            String key = eventKey(event.dataJson(), "approvalId", "requestId", "id");
            if (key.isBlank()) {
                unpaired.add(new ApprovalPair(null, event, null, false));
            } else if ("approval/asked".equals(event.eventType())) {
                asked.put(key, event);
            } else {
                decided.put(key, event);
            }
        }
        List<ApprovalPair> pairs = new ArrayList<>();
        for (Map.Entry<String, EventRef> entry : asked.entrySet()) {
            EventRef decision = decided.get(entry.getKey());
            pairs.add(new ApprovalPair(
                    entry.getKey(), entry.getValue(), decision, decision != null));
        }
        for (Map.Entry<String, EventRef> entry : decided.entrySet()) {
            if (!asked.containsKey(entry.getKey())) {
                pairs.add(new ApprovalPair(
                        entry.getKey(), null, entry.getValue(), false));
            }
        }
        pairs.addAll(unpaired);
        return List.copyOf(pairs);
    }

    private static List<JobPair> jobs(List<EventRef> events) {
        Map<String, EventRef> registered = new LinkedHashMap<>();
        Map<String, EventRef> settled = new LinkedHashMap<>();
        List<JobPair> unpaired = new ArrayList<>();
        for (EventRef event : events) {
            if (!event.eventType().startsWith("job/")) {
                continue;
            }
            String key = eventKey(event.dataJson(), "jobId", "id");
            if (key.isBlank()) {
                unpaired.add(new JobPair(null, event, null, false));
            } else if ("job/registered".equals(event.eventType())) {
                registered.put(key, event);
            } else {
                settled.put(key, event);
            }
        }
        List<JobPair> pairs = new ArrayList<>();
        for (Map.Entry<String, EventRef> entry : registered.entrySet()) {
            EventRef end = settled.get(entry.getKey());
            pairs.add(new JobPair(entry.getKey(), entry.getValue(), end, end != null));
        }
        for (Map.Entry<String, EventRef> entry : settled.entrySet()) {
            if (!registered.containsKey(entry.getKey())) {
                pairs.add(new JobPair(entry.getKey(), null, entry.getValue(), false));
            }
        }
        pairs.addAll(unpaired);
        return List.copyOf(pairs);
    }

    private static List<DiffRef> diffs(String sourceSessionId, List<EventRef> events) {
        List<DiffRef> diffs = new ArrayList<>();
        for (EventRef event : events) {
            if (!event.eventType().startsWith("tool/")
                    || !looksLikeDiff(event.dataJson())) {
                continue;
            }
            diffs.add(new DiffRef(
                    "dsh:" + sourceSessionId + ":" + event.sourceSeq(),
                    event.sourceSeq(),
                    event.eventType(),
                    event.toolName(),
                    event.occurredAt(),
                    event.summary(),
                    event.payloadTruncated()));
        }
        return List.copyOf(diffs);
    }

    private static String eventKey(String dataJson, String... candidates) {
        if (dataJson == null || dataJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = MAPPER.readTree(dataJson);
            for (String candidate : candidates) {
                String value = node.path(candidate).asText("");
                if (!value.isBlank()) {
                    return value;
                }
            }
        } catch (RuntimeException ignored) {
            // An unparseable projection row is shown as unpaired, never guessed.
        }
        return "";
    }

    private static boolean looksLikeDiff(String dataJson) {
        if (dataJson == null) {
            return false;
        }
        String lower = dataJson.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("\"diff") || lower.contains("\"files\"")
                || lower.contains("\"paths\"");
    }

    private static String preview(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_SUMMARY_CHARS
                ? value : value.substring(0, MAX_SUMMARY_CHARS);
    }

    private static SessionRow session(ResultSet rs) throws SQLException {
        return new SessionRow(
                rs.getObject("id", UUID.class),
                rs.getString("source_session_id"),
                rs.getString("parent_session_id"),
                rs.getString("origin"),
                rs.getInt("delegation_depth"),
                rs.getInt("format_version"),
                rs.getString("adapter_version"),
                rs.getString("normalized_schema_version"),
                rs.getString("title"),
                rs.getString("cwd_label"),
                instant(rs, "started_at"),
                instant(rs, "ended_at"),
                rs.getString("agent_preset"),
                rs.getString("completeness"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static void requireWorkspace(UUID workspaceId) {
        if (workspaceId == null) {
            throw new IllegalArgumentException("workspaceId is required");
        }
    }

    private <T> T inWorkspace(UUID workspaceId, JdbcWork<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject(
                    "SELECT set_config('app.workspace_id', ?, true)",
                    String.class,
                    workspaceId.toString());
            return work.run(jdbc);
        });
    }

    @FunctionalInterface
    private interface JdbcWork<T> {
        T run(JdbcTemplate jdbc);
    }

    private record SessionRow(
            UUID id,
            String sourceSessionId,
            String parentSessionId,
            String origin,
            int delegationDepth,
            int formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String title,
            String cwdLabel,
            Instant startedAt,
            Instant endedAt,
            String agentPreset,
            String completeness) {
    }

    public record DshDetail(
            String sourceSessionId,
            String parentSessionId,
            String origin,
            int delegationDepth,
            int formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String title,
            String cwdLabel,
            Instant startedAt,
            Instant endedAt,
            String agentPreset,
            String completeness,
            List<Edge> edges,
            List<Task> tasks,
            List<Todo> todos,
            List<Subagent> subagents,
            List<ApprovalPair> approvals,
            List<JobPair> jobs,
            List<DiffRef> diffs) {
    }

    public record Edge(
            String parentSessionId,
            String childSessionId,
            String relationType,
            int depth,
            long sourceSeq) {
    }

    public record Task(
            String teamId,
            String taskId,
            long revision,
            String subject,
            String description,
            String status,
            String ownerId,
            String ownerName,
            String blockedBy,
            String writeScopes,
            long sourceSeqFirst,
            long sourceSeqLast,
            boolean deleted) {
    }

    public record Todo(
            long snapshotSeq,
            int position,
            String content,
            String status) {
    }

    public record Subagent(
            String childSessionId,
            String kind,
            String label,
            String mode,
            boolean edgeMatched,
            long sourceSeq) {
    }

    public record EventRef(
            long sourceSeq,
            String eventType,
            String toolName,
            Instant occurredAt,
            String summary,
            String dataJson,
            boolean payloadTruncated) {
    }

    public record ApprovalPair(
            String approvalId,
            EventRef asked,
            EventRef decided,
            boolean paired) {
    }

    public record JobPair(
            String jobId,
            EventRef registered,
            EventRef settled,
            boolean paired) {
    }

    public record DiffRef(
            String ref,
            long sourceSeq,
            String eventType,
            String toolName,
            Instant occurredAt,
            String summary,
            boolean payloadTruncated) {
    }
}
