package com.cc01cc.p.xihe.cp.checkpoint;

import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentGraphCheckpointService {
    private static final int MAX_CHECKPOINT_BYTES = 4 * 1024 * 1024;
    static final int MAX_WRITE_BYTES = 1024 * 1024;
    static final int MAX_PENDING_WRITES_BYTES = 1024 * 1024;
    static final int MAX_PENDING_WRITES_COUNT = 256;
    private static final int MAX_LIST_LIMIT = 2;
    private static final int MAX_LIST_RESPONSE_BYTES = 16 * 1024 * 1024;
    static final Set<String> SAFE_METADATA_SOURCES = Set.of("input", "loop", "update", "fork");
    static final TypeReference<Map<String, Object>> METADATA_TYPE = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private AgentGraphCheckpointServiceSupport support;
    private final SessionRepository sessions;
    private final ObjectMapper objectMapper;
    private final BranchPathService branchPathService;
    private final ContextService contextService;
    @Value("${XIHE_E2E_CHECKPOINT_PROBE:0}")
    String checkpointProbeFlag = "0";
    @Value("${cp.checkpoint.write-visibility-retry-after-ms:250}")
    long checkpointWriteVisibilityRetryAfterMs = 250;
    public AgentGraphCheckpointService(
            JdbcTemplate jdbc,
            SessionRepository sessions,
            ObjectMapper objectMapper,
            BranchPathService branchPathService,
            ContextService contextService) {
        this.jdbc = jdbc;
        this.support = new AgentGraphCheckpointServiceSupport(
                this,
                jdbc,
                sessions,
                objectMapper);
        this.sessions = sessions;
        this.objectMapper = objectMapper;
        this.branchPathService = branchPathService;
        this.contextService = contextService;
    }
    @Transactional
    public LineageView createLineage(LineageRequest request) {
        UUID sessionId = AgentGraphCheckpointServiceSupport.uuid(request.sessionId(), "sessionId");
        UUID userId = AgentGraphCheckpointServiceSupport.uuid(request.userId(), "userId");
        UUID workspaceId = AgentGraphCheckpointServiceSupport.uuid(request.workspaceId(), "workspaceId");
        Session session = support.requireSession(sessionId, userId, workspaceId);
        UUID sourceRunId = AgentGraphCheckpointServiceSupport.optionalUuid(request.sourceRunId(), "sourceRunId");
        UUID probeId = AgentGraphCheckpointServiceSupport.optionalUuid(request.probeId(), "probeId");
        if ((sourceRunId == null) == (probeId == null)) {
            throw AgentGraphCheckpointServiceSupport.invalid("exactly one of sourceRunId or probeId is required");
        }
        if (probeId != null) {
            support.requireCheckpointProbeEnabled();
        }
        UUID branchId;
        if (sourceRunId != null) {
            List<UUID> runBranches = jdbc.query(
                    "SELECT branch_id FROM chat_runs WHERE id = ? AND session_id = ? AND user_id = ? AND workspace_id = ?",
                    (rs, rowNum) -> rs.getObject("branch_id", UUID.class),
                    sourceRunId, sessionId, userId, workspaceId);
            if (runBranches.size() != 1 || runBranches.getFirst() == null) {
                throw AgentGraphCheckpointServiceSupport.targetNotFound(CheckpointBranch.SOURCE_RUN_UNAVAILABLE);
            }
            branchId = runBranches.getFirst();
        } else {
            branchId = AgentGraphCheckpointServiceSupport.uuid(branchPathService.ensureRootBranchId(sessionId.toString()), "branchId");
        }
        support.requireBranch(sessionId, branchId);
        String producerVersion = AgentGraphCheckpointServiceSupport.identifier(request.producerVersion(), "producerVersion", 64);
        LineageView existing = findLineage(sessionId, userId, workspaceId, branchId, sourceRunId, probeId);
        if (existing != null) {
            return existing;
        }
        UUID lineageId = UUID.randomUUID();
        UUID threadId = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO agent_graph_checkpoint_lineages
                    (lineage_id, thread_id, session_id, user_id, workspace_id, branch_id,
                     source_run_id, probe_id, producer_version, schema_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT DO NOTHING
                """, lineageId, threadId, sessionId, userId, workspaceId, branchId,
                sourceRunId, probeId, producerVersion);
        if (inserted == 0) {
            existing = findLineage(sessionId, userId, workspaceId, branchId, sourceRunId, probeId);
            if (existing == null) {
                throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint lineage key is already bound",
                        CheckpointBranch.LINEAGE_KEY_ALREADY_BOUND);
            }
            return existing;
        }
        OffsetDateTime createdAt = jdbc.queryForObject(
                "SELECT created_at FROM agent_graph_checkpoint_lineages WHERE lineage_id = ?",
                OffsetDateTime.class, lineageId);
        if (createdAt == null) {
            throw AgentGraphCheckpointServiceSupport.lineageNotFound(CheckpointBranch.LINEAGE_ROW_UNREADABLE);
        }
        return new LineageView(
                lineageId.toString(), threadId.toString(), session.getId().toString(),
                sourceRunId == null ? null : sourceRunId.toString(),
                probeId == null ? null : probeId.toString(), branchId.toString(),
                userId.toString(), workspaceId.toString(), 1, createdAt.toString(), producerVersion);
    }
    private LineageView findLineage(
            UUID sessionId, UUID userId, UUID workspaceId, UUID branchId, UUID sourceRunId, UUID probeId) {
        String identityPredicate = sourceRunId != null ? "source_run_id = ?" : "probe_id = ?";
        List<Object> args = new ArrayList<>(List.of(sessionId, userId, workspaceId));
        args.add(sourceRunId != null ? sourceRunId : probeId);
        args.add(branchId);
        List<LineageView> lineages = jdbc.query("""
                SELECT lineage_id, thread_id, session_id, source_run_id, probe_id, branch_id,
                       user_id, workspace_id, schema_version, created_at, producer_version
                  FROM agent_graph_checkpoint_lineages
                 WHERE session_id = ? AND user_id = ? AND workspace_id = ? AND %s AND branch_id = ?
                """.formatted(identityPredicate),
                (rs, rowNum) -> {
                    UUID foundSourceRunId = rs.getObject("source_run_id", UUID.class);
                    UUID foundProbeId = rs.getObject("probe_id", UUID.class);
                    return new LineageView(
                            rs.getObject("lineage_id", UUID.class).toString(),
                            rs.getObject("thread_id", UUID.class).toString(),
                            rs.getObject("session_id", UUID.class).toString(),
                            foundSourceRunId == null ? null : foundSourceRunId.toString(),
                            foundProbeId == null ? null : foundProbeId.toString(),
                            rs.getObject("branch_id", UUID.class).toString(),
                            rs.getObject("user_id", UUID.class).toString(),
                            rs.getObject("workspace_id", UUID.class).toString(),
                            rs.getInt("schema_version"),
                            rs.getObject("created_at", OffsetDateTime.class).toString(),
                            rs.getString("producer_version"));
                }, args.toArray());
        if (lineages.size() > 1) {
            throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint lineage identity is ambiguous",
                    CheckpointBranch.LINEAGE_IDENTITY_AMBIGUOUS);
        }
        return lineages.isEmpty() ? null : lineages.getFirst();
    }
    @Transactional(readOnly = true)
    public LineageView getLineage(String threadIdValue, LineageLookupRequest request) {
        Scope scope = support.requireScope(
                threadIdValue, request.sessionId(), request.userId(), request.workspaceId());
        UUID expectedSourceRunId = AgentGraphCheckpointServiceSupport.optionalUuid(request.sourceRunId(), "sourceRunId");
        UUID expectedProbeId = AgentGraphCheckpointServiceSupport.optionalUuid(request.probeId(), "probeId");
        if ((expectedSourceRunId == null) == (expectedProbeId == null)) {
            throw AgentGraphCheckpointServiceSupport.scopeMismatch(CheckpointBranch.LOOKUP_IDENTITY_SHAPE);
        }
        UUID expectedBranchId;
        if (expectedSourceRunId == null) {
            support.requireCheckpointProbeEnabled();
            expectedBranchId = AgentGraphCheckpointServiceSupport.uuid(
                    branchPathService.ensureRootBranchId(scope.sessionId().toString()), "branchId");
        } else {
            List<UUID> runBranches = jdbc.query(
                    "SELECT branch_id FROM chat_runs WHERE id = ? AND session_id = ? AND user_id = ? AND workspace_id = ?",
                    (rs, rowNum) -> rs.getObject("branch_id", UUID.class),
                    expectedSourceRunId, scope.sessionId(), scope.userId(), scope.workspaceId());
            if (runBranches.size() != 1 || runBranches.getFirst() == null) {
                throw AgentGraphCheckpointServiceSupport.targetNotFound(CheckpointBranch.SOURCE_RUN_UNAVAILABLE);
            }
            expectedBranchId = runBranches.getFirst();
        }
        if (!java.util.Objects.equals(scope.sourceRunId(), expectedSourceRunId)
                || !java.util.Objects.equals(scope.probeId(), expectedProbeId)
                || !scope.branchId().equals(expectedBranchId)) {
            throw AgentGraphCheckpointServiceSupport.scopeMismatch(CheckpointBranch.BOUND_IDENTITY_DIFFERS);
        }
        return new LineageView(
                scope.lineageId().toString(), scope.threadId().toString(), scope.sessionId().toString(),
                scope.sourceRunId() == null ? null : scope.sourceRunId().toString(),
                scope.probeId() == null ? null : scope.probeId().toString(), scope.branchId().toString(),
                scope.userId().toString(), scope.workspaceId().toString(), scope.schemaVersion(),
                scope.createdAt(), scope.producerVersion());
    }
    @Transactional(readOnly = true)
    public ContinuationCheckpointView findLatestSafeCheckpointForSourceRun(
            String sourceRunIdValue, OwnerRequest owner) {
        UUID sourceRunId = AgentGraphCheckpointServiceSupport.uuid(sourceRunIdValue, "sourceRunId");
        UUID sessionId = AgentGraphCheckpointServiceSupport.uuid(owner.sessionId(), "sessionId");
        UUID userId = AgentGraphCheckpointServiceSupport.uuid(owner.userId(), "userId");
        UUID workspaceId = AgentGraphCheckpointServiceSupport.uuid(owner.workspaceId(), "workspaceId");
        support.requireSession(sessionId, userId, workspaceId);
        List<UUID> runBranches = jdbc.query(
                "SELECT branch_id FROM chat_runs WHERE id = ? AND session_id = ? AND user_id = ? AND workspace_id = ?",
                (rs, rowNum) -> rs.getObject("branch_id", UUID.class),
                sourceRunId, sessionId, userId, workspaceId);
        if (runBranches.size() != 1 || runBranches.getFirst() == null) {
            throw AgentGraphCheckpointServiceSupport.targetNotFound(CheckpointBranch.SOURCE_RUN_UNAVAILABLE);
        }
        UUID expectedBranchId = runBranches.getFirst();
        List<Scope> lineages = jdbc.query("""
                SELECT lineage_id, thread_id, session_id, user_id, workspace_id, branch_id, source_run_id,
                       probe_id, schema_version, created_at, producer_version
                  FROM agent_graph_checkpoint_lineages
                 WHERE source_run_id = ? AND session_id = ? AND user_id = ? AND workspace_id = ?
                """, (rs, rowNum) -> new Scope(
                rs.getObject("lineage_id", UUID.class), rs.getObject("thread_id", UUID.class),
                rs.getObject("session_id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getObject("workspace_id", UUID.class), rs.getObject("branch_id", UUID.class),
                rs.getObject("source_run_id", UUID.class), rs.getObject("probe_id", UUID.class),
                rs.getInt("schema_version"), rs.getObject("created_at", OffsetDateTime.class).toString(),
                rs.getString("producer_version")), sourceRunId, sessionId, userId, workspaceId);
        if (lineages.size() != 1) {
            throw AgentGraphCheckpointServiceSupport.lineageNotFound(CheckpointBranch.SOURCE_RUN_HAS_NO_LINEAGE);
        }
        Scope scope = lineages.getFirst();
        if (!expectedBranchId.equals(scope.branchId()) || scope.probeId() != null) {
            throw AgentGraphCheckpointServiceSupport.scopeMismatch(CheckpointBranch.LINEAGE_BRANCH_OR_PROBE_DIFFERS);
        }
        support.requireBranch(sessionId, scope.branchId());
        List<CheckpointRow> rows = jdbc.query("""
                SELECT c.lineage_id, c.thread_id, c.checkpoint_ns, c.checkpoint_id,
                       c.parent_checkpoint_id, c.payload_type, c.checkpoint_blob,
                       c.metadata::text AS metadata_json, c.created_at
                  FROM agent_graph_checkpoints c
                 WHERE c.lineage_id = ? AND c.thread_id = ? AND c.checkpoint_ns = ''
                    AND jsonb_exists(c.metadata, 'eventSequence')
                 ORDER BY c.created_at DESC, c.checkpoint_id DESC
                 LIMIT 1
                """, CHECKPOINT_ROW, scope.lineageId(), scope.threadId());
        if (rows.isEmpty()) {
            return null;
        }
        CheckpointRow checkpoint = rows.getFirst();
        Map<String, Object> metadata = support.parseMetadata(checkpoint.metadataJson());
        Long eventSequence = AgentGraphCheckpointServiceSupport.exactLong(metadata.get("eventSequence"));
        if (eventSequence == null || eventSequence < 0) {
            throw AgentGraphCheckpointServiceSupport.targetNotFound(CheckpointBranch.CHECKPOINT_CURSOR_UNDECIDABLE,
                    "Checkpoint row exists but carries no decidable eventSequence cursor");
        }
        long currentVisibleBranchHead = contextService.latestVisibleSequence(
                sessionId.toString(), scope.branchId().toString());
        if (eventSequence > currentVisibleBranchHead) {
            throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint cursor is beyond the visible branch head",
                    CheckpointBranch.CURSOR_BEYOND_VISIBLE_HEAD);
        }
        return new ContinuationCheckpointView(
                scope.lineageId().toString(), scope.threadId().toString(), checkpoint.checkpointId(),
                eventSequence, scope.sessionId().toString(), scope.userId().toString(),
                scope.workspaceId().toString(), scope.branchId().toString(), scope.schemaVersion(),
                scope.producerVersion(), currentVisibleBranchHead);
    }
    @Transactional
    public void putCheckpoint(String threadIdValue, PutCheckpointRequest request) {
        Scope scope = support.requireScope(threadIdValue, request.sessionId(), request.userId(), request.workspaceId());
        String checkpointNs = checkpointNamespace(request.checkpointNs());
        String checkpointId = AgentGraphCheckpointServiceSupport.identifier(request.checkpointId(), "checkpointId", 128);
        String parentCheckpointId = AgentGraphCheckpointServiceSupport.optionalIdentifier(request.parentCheckpointId(), "parentCheckpointId", 128);
        if (parentCheckpointId != null) {
            Integer parentExists = jdbc.queryForObject("""
                    SELECT count(*) FROM agent_graph_checkpoints
                     WHERE thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                    """, Integer.class, scope.threadId(), checkpointNs, parentCheckpointId);
            if (parentExists == null || parentExists != 1) {
                throw AgentGraphCheckpointServiceSupport.invalid("parent checkpoint is unavailable");
            }
        }
        String payloadType = AgentGraphCheckpointServiceSupport.identifier(request.payloadType(), "payloadType", 64);
        byte[] blob = AgentGraphCheckpointServiceSupport.decodePayload(payloadType, request.payloadBase64(), MAX_CHECKPOINT_BYTES);
        Map<String, Object> normalizedMetadata = normalizeMetadata(request.metadata());
        Long eventSequence = AgentGraphCheckpointServiceSupport.exactLong(normalizedMetadata.get("eventSequence"));
        if (scope.sourceRunId() != null && eventSequence == null) {
            throw AgentGraphCheckpointServiceSupport.invalid("eventSequence is required for source Run checkpoints");
        }
        if (eventSequence != null) {
            long visibleBranchHead = contextService.latestVisibleSequence(
                    scope.sessionId().toString(), scope.branchId().toString());
            if (eventSequence < 0 || eventSequence > visibleBranchHead) {
                throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint cursor is outside the visible branch history",
                        CheckpointBranch.CURSOR_OUTSIDE_VISIBLE_HISTORY);
            }
            if (parentCheckpointId != null) {
                List<String> parentMetadata = jdbc.query(
                        "SELECT metadata::text FROM agent_graph_checkpoints WHERE thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?",
                        (rs, rowNum) -> rs.getString(1), scope.threadId(), checkpointNs, parentCheckpointId);
                if (parentMetadata.size() == 1) {
                    Long parentSequence = AgentGraphCheckpointServiceSupport.exactLong(support.parseMetadata(parentMetadata.getFirst()).get("eventSequence"));
                    if (parentSequence != null && eventSequence < parentSequence) {
                        throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint cursor cannot move backward",
                                CheckpointBranch.CURSOR_MOVING_BACKWARD);
                    }
                }
            }
        }
        String metadataJson = support.json(normalizedMetadata);
        int inserted = jdbc.update("""
                INSERT INTO agent_graph_checkpoints
                    (lineage_id, thread_id, checkpoint_ns, checkpoint_id, parent_checkpoint_id,
                     payload_type, checkpoint_blob, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id) DO NOTHING
                """, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId,
                parentCheckpointId, payloadType, blob, metadataJson);
        if (inserted == 0) {
            List<CheckpointRow> existing = jdbc.query("""
                    SELECT lineage_id, thread_id, checkpoint_ns, checkpoint_id, parent_checkpoint_id,
                           payload_type, checkpoint_blob, metadata::text AS metadata_json, created_at
                      FROM agent_graph_checkpoints
                     WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                    """, CHECKPOINT_ROW, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId);
            if (existing.isEmpty()) {
                throw AgentGraphCheckpointServiceSupport.targetNotFound(CheckpointBranch.CONFLICTED_CHECKPOINT_ROW_MISSING);
            }
            CheckpointRow row = existing.getFirst();
            boolean same = row.payloadType().equals(payloadType)
                    && Arrays.equals(row.blob(), blob)
                    && java.util.Objects.equals(row.parentCheckpointId(), parentCheckpointId)
                    && support.parseMetadata(row.metadataJson()).equals(normalizedMetadata);
            if (!same) {
                throw AgentGraphCheckpointServiceSupport.conflict("Checkpoint key is already bound to different data",
                        CheckpointBranch.CHECKPOINT_KEY_BOUND_TO_OTHER_DATA);
            }
        }
    }
    @Transactional(readOnly = true)
    public CheckpointView getCheckpoint(
            String threadIdValue,
            OwnerRequest owner,
            String checkpointNsValue,
            String checkpointIdValue) {
        Scope scope = support.requireScope(threadIdValue, owner.sessionId(), owner.userId(), owner.workspaceId());
        String checkpointNs = checkpointNamespace(checkpointNsValue);
        String checkpointId = AgentGraphCheckpointServiceSupport.identifier(checkpointIdValue, "checkpointId", 128);
        List<CheckpointRow> rows = jdbc.query("""
                SELECT lineage_id, thread_id, checkpoint_ns, checkpoint_id, parent_checkpoint_id,
                       payload_type, checkpoint_blob, metadata::text AS metadata_json, created_at
                  FROM agent_graph_checkpoints
                 WHERE lineage_id = ? AND thread_id = ? AND checkpoint_ns = ? AND checkpoint_id = ?
                """, CHECKPOINT_ROW, scope.lineageId(), scope.threadId(), checkpointNs, checkpointId);
        return rows.isEmpty() ? null : support.view(rows.getFirst(), scope);
    }
    @Transactional(readOnly = true)
    public List<CheckpointView> listCheckpoints(
            String threadIdValue,
            OwnerRequest owner,
            String checkpointNsValue,
            String beforeCheckpointIdValue,
            Integer requestedLimit,
            String filterSource,
            Integer filterStep) {
        Scope scope = support.requireScope(threadIdValue, owner.sessionId(), owner.userId(), owner.workspaceId());
        String checkpointNs = checkpointNamespace(checkpointNsValue);
        int limit = requestedLimit == null ? MAX_LIST_LIMIT : requestedLimit;
        if (limit < 1 || limit > MAX_LIST_LIMIT) {
            throw AgentGraphCheckpointServiceSupport.invalid("limit is out of range");
        }
        if (filterSource != null && !SAFE_METADATA_SOURCES.contains(filterSource)) {
            throw AgentGraphCheckpointServiceSupport.invalid("filterSource is invalid");
        }
        if (filterStep != null && (filterStep < -1 || filterStep > 1_000_000_000)) {
            throw AgentGraphCheckpointServiceSupport.invalid("filterStep is invalid");
        }
        String beforeCheckpointId = beforeCheckpointIdValue == null || beforeCheckpointIdValue.isBlank()
                ? null : AgentGraphCheckpointServiceSupport.identifier(beforeCheckpointIdValue, "beforeCheckpointId", 128);
        List<CheckpointRow> rows = listRows(
                scope, checkpointNs, beforeCheckpointId, limit, filterSource, filterStep);
        List<CheckpointView> result = new ArrayList<>(rows.size());
        for (CheckpointRow row : rows) {
            result.add(support.view(row, scope));
            if (support.serializedSize(result) > MAX_LIST_RESPONSE_BYTES) {
                throw AgentGraphCheckpointServiceSupport.invalid("checkpoint page exceeds the response budget");
            }
        }
        return result;
    }
    @Transactional
    public void putWrites(String threadIdValue, PutWritesRequest request) {
        support.putWrites(threadIdValue, request);
    }
    @Transactional
    public void deleteThread(String threadIdValue, OwnerRequest owner) {
        support.deleteThread(threadIdValue, owner);
    }
    List<CheckpointRow> listRows(
            Scope scope, String checkpointNs, String beforeCheckpointId, int limit,
            String filterSource, Integer filterStep) {
        return support.listRows(scope, checkpointNs, beforeCheckpointId, limit, filterSource, filterStep);
    }
    static Map<String, Object> normalizeMetadata(Map<String, Object> input) {
        return AgentGraphCheckpointServiceSupport.normalizeMetadata(input);
    }
    static String checkpointNamespace(String value) {
        return AgentGraphCheckpointServiceSupport.checkpointNamespace(value);
    }
    static final RowMapper<CheckpointRow> CHECKPOINT_ROW = AgentGraphCheckpointServiceSupport::mapCheckpoint;
    enum CheckpointBranch {
        SOURCE_RUN_UNAVAILABLE,
        LINEAGE_ROW_UNREADABLE,
        LOOKUP_IDENTITY_SHAPE,
        BOUND_IDENTITY_DIFFERS,
        SOURCE_RUN_HAS_NO_LINEAGE,
        LINEAGE_BRANCH_OR_PROBE_DIFFERS,
        CHECKPOINT_CURSOR_UNDECIDABLE,
        CONFLICTED_CHECKPOINT_ROW_MISSING,
        CHECKPOINT_ROW_MISSING,
        PENDING_WRITE_ROW_MISSING_AFTER_CONFLICT,
        THREAD_NOT_BOUND_TO_OWNER,
        BRANCH_MISSING_FOR_SESSION,
        SESSION_OWNER_TRIPLE_UNMATCHED,
        LINEAGE_KEY_ALREADY_BOUND,
        LINEAGE_IDENTITY_AMBIGUOUS,
        CURSOR_BEYOND_VISIBLE_HEAD,
        CURSOR_OUTSIDE_VISIBLE_HISTORY,
        CURSOR_MOVING_BACKWARD,
        CHECKPOINT_KEY_BOUND_TO_OTHER_DATA,
        PENDING_WRITE_KEY_BOUND_TO_OTHER_DATA
    }
    public record OwnerRequest(String sessionId, String userId, String workspaceId) {}
    public record LineageLookupRequest(
            String sessionId, String userId, String workspaceId, String sourceRunId, String probeId) {}
    public record LineageRequest(
            String sessionId, String userId, String workspaceId, String sourceRunId,
            String probeId, String producerVersion) {}
    public record LineageView(
            String lineageId, String threadId, String sessionId, String sourceRunId, String probeId, String branchId,
            String userId, String workspaceId, int schemaVersion, String createdAt, String producerVersion) {}
    public record ContinuationCheckpointView(
            String lineageId, String threadId, String checkpointId, long eventSequence,
            String sessionId, String userId, String workspaceId, String branchId,
            int schemaVersion, String producerVersion, long currentVisibleBranchHead) {}
    public record PutCheckpointRequest(
            String sessionId, String userId, String workspaceId, String checkpointNs,
            String checkpointId, String parentCheckpointId, String payloadType,
            String payloadBase64, Map<String, Object> metadata) {}
    public record PutWritesRequest(
            String sessionId, String userId, String workspaceId, String checkpointNs,
            String checkpointId, String taskId, String taskPath, List<WriteValue> writes) {}
    public record WriteValue(String channel, String payloadType, String payloadBase64, Integer writeIndex) {}
    public record WriteView(String taskId, String channel, String payloadType, String payloadBase64, int writeIndex) {}
    public record CheckpointView(
            String threadId, String checkpointNs, String checkpointId, String parentCheckpointId,
            String payloadType, String payloadBase64, String lineageId, String sourceRunId,
            String sessionId, String branchId, String userId, String workspaceId, int schemaVersion,
            String createdAt, String producerVersion, Map<String, Object> metadata,
            List<WriteView> pendingWrites) {}
    record Scope(
            UUID lineageId, UUID threadId, UUID sessionId, UUID userId, UUID workspaceId,
            UUID branchId, UUID sourceRunId, UUID probeId,
            int schemaVersion, String createdAt, String producerVersion) {}
    record CheckpointRow(
            UUID lineageId, UUID threadId, String checkpointNs, String checkpointId,
            String parentCheckpointId, String payloadType, byte[] blob, String metadataJson, String createdAt) {}
    record ExistingWrite(String taskPath, String channel, String payloadType, byte[] blob) {}
}
