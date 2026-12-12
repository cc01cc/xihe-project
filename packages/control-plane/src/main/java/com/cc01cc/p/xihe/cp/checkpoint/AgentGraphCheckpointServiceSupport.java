package com.cc01cc.p.xihe.cp.checkpoint;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Extracted helpers. */
final class AgentGraphCheckpointServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(AgentGraphCheckpointService.class);
    private final AgentGraphCheckpointService owner;
    private final JdbcTemplate jdbc;
    private final SessionRepository sessions;
    private final ObjectMapper objectMapper;

    AgentGraphCheckpointServiceSupport(AgentGraphCheckpointService owner, JdbcTemplate jdbc,
                                       SessionRepository sessions, ObjectMapper objectMapper) {
        this.owner = owner;
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.objectMapper = objectMapper;
    }
    public void putWrites(String threadIdValue, AgentGraphCheckpointService.PutWritesRequest request) {
        AgentGraphCheckpointService.Scope scope = requireScope(threadIdValue, request.sessionId(), request.userId(), request.workspaceId());
        String checkpointNs = checkpointNamespace(request.checkpointNs());
        String checkpointId = identifier(request.checkpointId(), "checkpointId", 128);
        String taskId = identifier(request.taskId(), "taskId", 256);
        String taskPath = request.taskPath() == null ? "" : request.taskPath();
        if (taskPath.length() > 1024 || taskPath.indexOf('\0') >= 0) {
            throw invalid("taskPath is invalid");
        }
        if (request.writes() == null || request.writes().size() > 256) {
            throw invalid("writes are invalid");
        }
        List<UUID> checkpointRows = jdbc.query("""
                SELECT checkpoint_row_id FROM agent_graph_checkpoints
                 WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                 FOR UPDATE
                """, (rs, rowNum) -> rs.getObject("checkpoint_row_id", UUID.class),
                scope.lineageId(), scope.threadId(), checkpointNs, checkpointId);
        if (checkpointRows.size() != 1) {
            throw checkpointNotVisible();
        }
        Long writeCount = jdbc.queryForObject("""
                SELECT count(*) FROM agent_graph_checkpoint_writes
                 WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                """, Long.class, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId);
        Long writeBytes = jdbc.queryForObject("""
                SELECT COALESCE(sum(octet_length(value_blob)), 0) FROM agent_graph_checkpoint_writes
                 WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                """, Long.class, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId);
        long admittedCount = writeCount == null ? 0 : writeCount;
        long admittedBytes = writeBytes == null ? 0 : writeBytes;
        for (int index = 0; index < request.writes().size(); index++) {
            AgentGraphCheckpointService.WriteValue write = request.writes().get(index);
            if (write == null) {
                throw invalid("write is invalid");
            }
            String channel = identifier(write.channel(), "channel", 256);
            String payloadType = identifier(write.payloadType(), "payloadType", 64);
            byte[] blob = decodePayload(payloadType, write.payloadBase64(), AgentGraphCheckpointService.MAX_WRITE_BYTES);
            int writeIndex = write.writeIndex() == null ? index : write.writeIndex();
            List<AgentGraphCheckpointService.ExistingWrite> existingRows = jdbc.query("""
                    SELECT task_path, channel, payload_type, value_blob
                      FROM agent_graph_checkpoint_writes
                     WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                       AND task_id = ? AND write_index = ?
                    """, (rs, rowNum) -> new AgentGraphCheckpointService.ExistingWrite(
                    rs.getString("task_path"), rs.getString("channel"),
                    rs.getString("payload_type"), rs.getBytes("value_blob")),
                    scope.lineageId(), scope.threadId(), checkpointNs, checkpointId, taskId, writeIndex);
            if (!existingRows.isEmpty()) {
                AgentGraphCheckpointService.ExistingWrite row = existingRows.getFirst();
                if (!row.taskPath().equals(taskPath) || !row.channel().equals(channel)
                        || !row.payloadType().equals(payloadType) || !Arrays.equals(row.blob(), blob)) {
                    throw writeConflict(AgentGraphCheckpointService.CheckpointBranch.PENDING_WRITE_KEY_BOUND_TO_OTHER_DATA);
                }
                continue;
            }
            if (admittedCount >= AgentGraphCheckpointService.MAX_PENDING_WRITES_COUNT
                    || admittedBytes + blob.length > AgentGraphCheckpointService.MAX_PENDING_WRITES_BYTES) {
                throw invalid("pending writes exceed the per-checkpoint budget");
            }
            int inserted = jdbc.update("""
                    INSERT INTO agent_graph_checkpoint_writes
                        (lineage_id, thread_id, checkpoint_ns, checkpoint_id, task_id, task_path,
                         write_index, channel, payload_type, value_blob)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id, task_id, write_index) DO NOTHING
                    """, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId, taskId,
                    taskPath, writeIndex, channel, payloadType, blob);
            if (inserted == 0) {
                List<AgentGraphCheckpointService.ExistingWrite> conflictedRows = jdbc.query("""
                        SELECT task_path, channel, payload_type, value_blob
                          FROM agent_graph_checkpoint_writes
                         WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                           AND task_id = ? AND write_index = ?
                        """, (rs, rowNum) -> new AgentGraphCheckpointService.ExistingWrite(
                        rs.getString("task_path"), rs.getString("channel"),
                        rs.getString("payload_type"), rs.getBytes("value_blob")),
                        scope.lineageId(), scope.threadId(), checkpointNs, checkpointId, taskId, writeIndex);
                if (conflictedRows.isEmpty()) {
                    throw targetNotFound(AgentGraphCheckpointService.CheckpointBranch.PENDING_WRITE_ROW_MISSING_AFTER_CONFLICT);
                }
                AgentGraphCheckpointService.ExistingWrite row = conflictedRows.getFirst();
                if (!row.taskPath().equals(taskPath) || !row.channel().equals(channel)
                        || !row.payloadType().equals(payloadType) || !Arrays.equals(row.blob(), blob)) {
                    throw writeConflict(AgentGraphCheckpointService.CheckpointBranch.PENDING_WRITE_KEY_BOUND_TO_OTHER_DATA);
                }
            } else {
                admittedCount++;
                admittedBytes += blob.length;
            }
        }
    }
    public void deleteThread(String threadIdValue, AgentGraphCheckpointService.OwnerRequest owner) {
        AgentGraphCheckpointService.Scope scope = requireScope(threadIdValue, owner.sessionId(), owner.userId(), owner.workspaceId());
        jdbc.update("DELETE FROM agent_graph_checkpoint_lineages WHERE lineage_id = ? AND thread_id = ?",
                scope.lineageId(), scope.threadId());
    }
    AgentGraphCheckpointService.CheckpointView view(AgentGraphCheckpointService.CheckpointRow row, AgentGraphCheckpointService.Scope scope) {
        List<AgentGraphCheckpointService.WriteView> writes = jdbc.query("""
                SELECT task_id, channel, payload_type, value_blob, write_index
                  FROM agent_graph_checkpoint_writes
                 WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                 ORDER BY task_id, write_index
                """, (rs, index) -> new AgentGraphCheckpointService.WriteView(
                rs.getString("task_id"), rs.getString("channel"), rs.getString("payload_type"),
                Base64.getEncoder().encodeToString(rs.getBytes("value_blob")), rs.getInt("write_index")),
                scope.lineageId(), scope.threadId(), row.checkpointNs(), row.checkpointId());
        return new AgentGraphCheckpointService.CheckpointView(
                row.threadId().toString(), row.checkpointNs(), row.checkpointId(), row.parentCheckpointId(),
                row.payloadType(), Base64.getEncoder().encodeToString(row.blob()),
                scope.lineageId().toString(), scope.sourceRunId() == null ? null : scope.sourceRunId().toString(),
                scope.sessionId().toString(), scope.branchId().toString(), scope.userId().toString(),
                scope.workspaceId().toString(), scope.schemaVersion(), row.createdAt(), scope.producerVersion(),
                parseMetadata(row.metadataJson()), writes);
    }
    int serializedSize(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value).length;
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "CHECKPOINT_STORAGE_UNAVAILABLE", "Checkpoint response is unavailable");
        }
    }
    List<AgentGraphCheckpointService.CheckpointRow> listRows(
            AgentGraphCheckpointService.Scope scope, String checkpointNs, String beforeCheckpointId, int limit,
            String filterSource, Integer filterStep) {
        StringBuilder sql = new StringBuilder("""
                SELECT c.lineage_id, c.thread_id, c.checkpoint_ns, c.checkpoint_id,
                       c.parent_checkpoint_id, c.payload_type, c.checkpoint_blob,
                       c.metadata::text AS metadata_json, c.created_at
                  FROM agent_graph_checkpoints c
                 WHERE c.lineage_id = ? AND c.thread_id = ? AND c.checkpoint_ns = ?
                """);
        List<Object> args = new ArrayList<>(List.of(scope.lineageId(), scope.threadId(), checkpointNs));
        if (beforeCheckpointId != null) {
            sql.append("""
                     AND (c.created_at, c.checkpoint_id) < (
                         SELECT cursor.created_at, cursor.checkpoint_id
                           FROM agent_graph_checkpoints cursor
                          WHERE cursor.lineage_id = c.lineage_id
                            AND cursor.thread_id = c.thread_id
                            AND cursor.checkpoint_ns = c.checkpoint_ns
                            AND cursor.checkpoint_id = ?
                     )
                    """);
            args.add(beforeCheckpointId);
        }
        if (filterSource != null) {
            sql.append(" AND c.metadata->>'source' = ?");
            args.add(filterSource);
        }
        if (filterStep != null) {
            sql.append(" AND (c.metadata->>'step')::bigint = ?");
            args.add(filterStep);
        }
        sql.append(" ORDER BY c.created_at DESC, c.checkpoint_id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), AgentGraphCheckpointService.CHECKPOINT_ROW, args.toArray());
    }
    AgentGraphCheckpointService.Scope requireScope(String threadValue, String sessionValue, String userValue, String workspaceValue) {
        UUID threadId = uuid(threadValue, "threadId");
        UUID sessionId = uuid(sessionValue, "sessionId");
        UUID userId = uuid(userValue, "userId");
        UUID workspaceId = uuid(workspaceValue, "workspaceId");
        requireSession(sessionId, userId, workspaceId);
        List<AgentGraphCheckpointService.Scope> scopes = jdbc.query("""
                SELECT lineage_id, thread_id, session_id, user_id, workspace_id, branch_id, source_run_id,
                       probe_id,
                       schema_version, created_at, producer_version
                  FROM agent_graph_checkpoint_lineages
                 WHERE thread_id = ? AND session_id = ? AND user_id = ? AND workspace_id = ?
                """, (rs, rowNum) -> new AgentGraphCheckpointService.Scope(
                rs.getObject("lineage_id", UUID.class), rs.getObject("thread_id", UUID.class),
                rs.getObject("session_id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getObject("workspace_id", UUID.class), rs.getObject("branch_id", UUID.class),
                rs.getObject("source_run_id", UUID.class), rs.getObject("probe_id", UUID.class),
                rs.getInt("schema_version"),
                rs.getObject("created_at", OffsetDateTime.class).toString(), rs.getString("producer_version")),
                threadId, sessionId, userId, workspaceId);
        if (scopes.size() != 1) {
            throw lineageNotFound(AgentGraphCheckpointService.CheckpointBranch.THREAD_NOT_BOUND_TO_OWNER);
        }
        AgentGraphCheckpointService.Scope scope = scopes.getFirst();
        requireBranch(sessionId, scope.branchId());
        return scope;
    }
    void requireBranch(UUID sessionId, UUID branchId) {
        Integer matchingBranches = jdbc.queryForObject(
                "SELECT count(*) FROM session_branches WHERE session_id = ? AND id = ?",
                Integer.class, sessionId, branchId);
        if (matchingBranches == null || matchingBranches != 1) {
            throw targetNotFound(AgentGraphCheckpointService.CheckpointBranch.BRANCH_MISSING_FOR_SESSION);
        }
    }
    void requireCheckpointProbeEnabled() {
        String flag = owner.checkpointProbeFlag == null ? "" : owner.checkpointProbeFlag.trim();
        if (!"1".equals(flag) && !"true".equalsIgnoreCase(flag)) {
            throw invalid("probeId is only accepted by the isolated checkpoint probe");
        }
    }
    Session requireSession(UUID sessionId, UUID userId, UUID workspaceId) {
        return sessions.findByIdAndUserIdAndWorkspaceIdAndArchivedFalse(
                        sessionId, userId.toString(), workspaceId.toString())
                .orElseThrow(() -> scopeMismatch(AgentGraphCheckpointService.CheckpointBranch.SESSION_OWNER_TRIPLE_UNMATCHED));
    }
    static Map<String, Object> normalizeMetadata(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        Object source = input.get("source");
        if (source instanceof String value && AgentGraphCheckpointService.SAFE_METADATA_SOURCES.contains(value)) {
            safe.put("source", value);
        }
        Object step = input.get("step");
        if (step instanceof Number number) {
            long value = number.longValue();
            if (value >= -1 && value <= 1_000_000_000L && number.doubleValue() == value) {
                safe.put("step", value);
            }
        }
        Object eventSequence = input.get("eventSequence");
        if (eventSequence instanceof Number number) {
            long value = number.longValue();
            if (value >= 0 && number.doubleValue() == value) {
                safe.put("eventSequence", value);
            }
        }
        return safe;
    }
    static Long exactLong(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        long converted = number.longValue();
        return number.doubleValue() == converted ? converted : null;
    }
    Map<String, Object> parseMetadata(String json) {
        try {
            return normalizeMetadata(objectMapper.readValue(json, AgentGraphCheckpointService.METADATA_TYPE));
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "CHECKPOINT_STORAGE_UNAVAILABLE", "Checkpoint metadata is unavailable");
        }
    }
    String json(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw invalid("metadata is invalid");
        }
    }
    static byte[] decodePayload(String payloadType, String value, int maximumBytes) {
        if (value == null || value.length() > ((maximumBytes + 2L) / 3L) * 4L) {
            throw invalid("checkpoint payload is invalid");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length > maximumBytes || (decoded.length == 0 && !"null".equals(payloadType))) {
                throw invalid("checkpoint payload is invalid");
            }
            return decoded;
        } catch (IllegalArgumentException e) {
            throw invalid("checkpoint payload is invalid");
        }
    }
    static String checkpointNamespace(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return identifier(value, "checkpointNs", 256);
    }
    static String identifier(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength || value.indexOf('\0') >= 0) {
            throw invalid(field + " is invalid");
        }
        return value;
    }
    static String optionalIdentifier(String value, String field, int maxLength) {
        return value == null || value.isBlank() ? null : identifier(value, field, maxLength);
    }
    static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(identifier(value, field, 36));
        } catch (IllegalArgumentException e) {
            throw invalid(field + " must be a UUID");
        }
    }
    static UUID optionalUuid(String value, String field) {
        return value == null || value.isBlank() ? null : uuid(value, field);
    }
    static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CHECKPOINT_REQUEST", detail);
    }
    static CpApiException problem(
            HttpStatus status, String code, String detail, AgentGraphCheckpointService.CheckpointBranch branch) {
        return new CpApiException(status, code, detail).withExtra(Map.of("branch", branch.name()));
    }
    static CpApiException lineageNotFound(AgentGraphCheckpointService.CheckpointBranch branch) {
        return problem(HttpStatus.NOT_FOUND, "CHECKPOINT_LINEAGE_NOT_FOUND",
                "Checkpoint lineage is unavailable", branch);
    }
    static CpApiException scopeMismatch(AgentGraphCheckpointService.CheckpointBranch branch) {
        return problem(HttpStatus.NOT_FOUND, "CHECKPOINT_SCOPE_MISMATCH",
                "Checkpoint scope does not match the requested owner", branch);
    }
    static CpApiException targetNotFound(AgentGraphCheckpointService.CheckpointBranch branch) {
        return targetNotFound(branch, "Checkpoint target is unavailable");
    }
    static CpApiException targetNotFound(AgentGraphCheckpointService.CheckpointBranch branch, String detail) {
        return problem(HttpStatus.NOT_FOUND, "CHECKPOINT_TARGET_NOT_FOUND", detail, branch);
    }
    CpApiException checkpointNotVisible() {
        long retryAfterMs = Math.max(1, this.owner.checkpointWriteVisibilityRetryAfterMs);
        return new CpApiException(
                HttpStatus.NOT_FOUND,
                "CHECKPOINT_NOT_VISIBLE_RETRY",
                "Checkpoint row is not visible yet; replay the checkpoint PUT, then retry the write")
                .withExtra(Map.of(
                        "branch", AgentGraphCheckpointService.CheckpointBranch.CHECKPOINT_ROW_MISSING.name(),
                        "retryable", true,
                        "retryAfterMs", retryAfterMs));
    }
    static CpApiException conflict(String detail, AgentGraphCheckpointService.CheckpointBranch branch) {
        return problem(HttpStatus.CONFLICT, "CHECKPOINT_KEY_CONFLICT", detail, branch);
    }
    static CpApiException writeConflict(AgentGraphCheckpointService.CheckpointBranch branch) {
        return problem(HttpStatus.CONFLICT, "CHECKPOINT_WRITE_CONFLICT",
                "Pending write key is already bound to different data", branch);
    }
    static AgentGraphCheckpointService.CheckpointRow mapCheckpoint(ResultSet rs, int rowNum) throws SQLException {
        return new AgentGraphCheckpointService.CheckpointRow(
                rs.getObject("lineage_id", UUID.class), rs.getObject("thread_id", UUID.class),
                rs.getString("checkpoint_ns"), rs.getString("checkpoint_id"),
                rs.getString("parent_checkpoint_id"), rs.getString("payload_type"),
                rs.getBytes("checkpoint_blob"), rs.getString("metadata_json"),
                rs.getObject("created_at", OffsetDateTime.class).toString());
    }
}
