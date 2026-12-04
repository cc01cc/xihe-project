package com.cc01cc.p.xihe.cp.harness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** PostgreSQL writer for the versioned harness projection domains. */
@Service
public class JdbcHarnessDomainStore implements HarnessDomainStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcHarnessDomainStore(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public void apply(UUID workspaceId, UUID sourceRowId, HarnessDomainPayload payload) {
        if (workspaceId == null || payload == null) {
            return;
        }
        if (payload instanceof DshV4Domain domain) {
            applyDshV4(workspaceId, sourceRowId, domain);
        }
    }

    @Override
    public ProjectionStats stats(UUID workspaceId, String sourceSessionId) {
        return inWorkspace(workspaceId, () -> jdbc.queryForObject(
                "SELECT"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_sessions s"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS sessions,"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_session_edges e"
                        + "  JOIN harness_dsh_v4_sessions s ON s.id = e.session_id"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS edges,"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_events ev"
                        + "  JOIN harness_dsh_v4_sessions s ON s.id = ev.session_id"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS events,"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_tasks t"
                        + "  JOIN harness_dsh_v4_sessions s ON s.id = t.session_id"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS tasks,"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_todos td"
                        + "  JOIN harness_dsh_v4_sessions s ON s.id = td.session_id"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS todos,"
                        + " (SELECT COUNT(*) FROM harness_dsh_v4_subagents sa"
                        + "  JOIN harness_dsh_v4_sessions s ON s.id = sa.session_id"
                        + "  WHERE s.workspace_id = ? AND s.source_session_id = ?) AS subagents",
                (rs, rowNum) -> new ProjectionStats(
                        rs.getInt("sessions"), rs.getInt("edges"), rs.getInt("events"),
                        rs.getInt("tasks"), rs.getInt("todos"), rs.getInt("subagents")),
                workspaceId, sourceSessionId, workspaceId, sourceSessionId,
                workspaceId, sourceSessionId, workspaceId, sourceSessionId,
                workspaceId, sourceSessionId, workspaceId, sourceSessionId));
    }

    @Override
    public void deleteDshV4(UUID workspaceId, String sourceSessionId) {
        inWorkspace(workspaceId, () -> jdbc.update(
                "DELETE FROM harness_dsh_v4_sessions"
                        + " WHERE workspace_id = ? AND source_session_id = ?",
                workspaceId, sourceSessionId));
    }

    private void applyDshV4(UUID workspaceId, UUID sourceRowId, DshV4Domain domain) {
        transactions.execute(status -> {
            setWorkspace(workspaceId);
            UUID sessionRowId = upsertSession(workspaceId, sourceRowId, domain);
            clearChildren(workspaceId, sessionRowId);
            insertEdges(workspaceId, sessionRowId, domain.edges());
            insertEvents(workspaceId, sessionRowId, domain.events());
            insertTasks(workspaceId, sessionRowId, domain.tasks());
            insertTodos(workspaceId, sessionRowId, domain.todos());
            insertSubagents(workspaceId, sessionRowId, domain.subagents());
            insertAttachments(workspaceId, sessionRowId, domain.attachments());
            crossCheckSubagents(workspaceId);
            return null;
        });
    }

    private UUID upsertSession(
            UUID workspaceId, UUID sourceRowId, DshV4Domain domain) {
        DshV4Domain.Session session = domain.session();
        UUID rowId = UUID.randomUUID();
        return jdbc.queryForObject(
                "INSERT INTO harness_dsh_v4_sessions"
                        + " (id, workspace_id, source_id, source_session_id,"
                        + " parent_session_id, origin, delegation_depth, format_version,"
                        + " adapter_version, normalized_schema_version, title, cwd_label,"
                        + " started_at, ended_at, agent_preset, completeness, source_hash,"
                        + " last_imported_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())"
                        + " ON CONFLICT (workspace_id, source_session_id) DO UPDATE SET"
                        + " source_id = EXCLUDED.source_id,"
                        + " parent_session_id = EXCLUDED.parent_session_id,"
                        + " origin = EXCLUDED.origin,"
                        + " delegation_depth = EXCLUDED.delegation_depth,"
                        + " format_version = EXCLUDED.format_version,"
                        + " adapter_version = EXCLUDED.adapter_version,"
                        + " normalized_schema_version = EXCLUDED.normalized_schema_version,"
                        + " title = EXCLUDED.title, cwd_label = EXCLUDED.cwd_label,"
                        + " started_at = EXCLUDED.started_at, ended_at = EXCLUDED.ended_at,"
                        + " agent_preset = EXCLUDED.agent_preset,"
                        + " completeness = EXCLUDED.completeness,"
                        + " source_hash = EXCLUDED.source_hash,"
                        + " last_imported_at = NOW()"
                        + " RETURNING id",
                UUID.class, rowId, workspaceId, sourceRowId, domain.sourceSessionId(),
                emptyToNull(session.parentSessionId()), emptyToNull(session.origin()),
                session.delegationDepth(), session.formatVersion(),
                session.adapterVersion(), session.normalizedSchemaVersion(),
                emptyToNull(session.title()), emptyToNull(session.cwdLabel()),
                timestamp(session.startedAt()), timestamp(session.endedAt()),
                emptyToNull(session.agentPreset()), session.completeness(),
                emptyToNull(session.sourceHash()));
    }

    private void clearChildren(UUID workspaceId, UUID sessionRowId) {
        for (String table : List.of(
                "harness_dsh_v4_session_edges",
                "harness_dsh_v4_events",
                "harness_dsh_v4_tasks",
                "harness_dsh_v4_todos",
                "harness_dsh_v4_subagents",
                "harness_dsh_v4_attachments")) {
            jdbc.update("DELETE FROM " + table
                    + " WHERE workspace_id = ? AND session_id = ?",
                    workspaceId, sessionRowId);
        }
    }

    private void insertEdges(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Edge> edges) {
        for (DshV4Domain.Edge edge : edges) {
            jdbc.update(
                    "INSERT INTO harness_dsh_v4_session_edges"
                            + " (id, workspace_id, session_id, parent_session_id,"
                            + " child_session_id, relation_type, depth, source_seq)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                            + " ON CONFLICT (workspace_id, parent_session_id,"
                            + " child_session_id, relation_type) DO UPDATE SET"
                            + " depth = EXCLUDED.depth, source_seq = EXCLUDED.source_seq",
                    UUID.randomUUID(), workspaceId, sessionRowId, edge.parentSessionId(),
                    edge.childSessionId(), edge.relationType(), edge.depth(),
                    edge.sourceSeq());
        }
    }

    private void insertEvents(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Event> events) {
        List<Object[]> rows = new ArrayList<>(events.size());
        for (DshV4Domain.Event event : events) {
            rows.add(new Object[] {
                    UUID.randomUUID(), workspaceId, sessionRowId, event.sourceSeq(),
                    event.frameNo(), event.lineNo(), event.eventType(), event.role(),
                    emptyToNull(event.toolName()), timestamp(event.occurredAt()),
                    event.contentText(), event.dataJson(), event.contentHash(),
                    event.payloadTruncated()});
        }
        jdbc.batchUpdate(
                "INSERT INTO harness_dsh_v4_events"
                        + " (id, workspace_id, session_id, source_seq, frame_no, line_no,"
                        + " event_type, role, tool_name, occurred_at, content_text, data_json,"
                        + " content_hash, payload_truncated)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                rows);
    }

    private void insertTasks(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Task> tasks) {
        for (DshV4Domain.Task task : tasks) {
            jdbc.update(
                    "INSERT INTO harness_dsh_v4_tasks"
                            + " (id, workspace_id, session_id, team_id, task_id, revision,"
                            + " subject, description, status, owner_id, owner_name,"
                            + " blocked_by, write_scopes, source_seq_first, source_seq_last,"
                            + " deleted)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?)",
                    UUID.randomUUID(), workspaceId, sessionRowId, task.teamId(),
                    task.taskId(), task.revision(), task.subject(), task.description(),
                    task.status(), emptyToNull(task.ownerId()), emptyToNull(task.ownerName()),
                    task.blockedByJson(), task.writeScopesJson(), task.sourceSeqFirst(),
                    task.sourceSeqLast(), task.deleted());
        }
    }

    private void insertTodos(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Todo> todos) {
        for (DshV4Domain.Todo todo : todos) {
            jdbc.update(
                    "INSERT INTO harness_dsh_v4_todos"
                            + " (id, workspace_id, session_id, snapshot_seq, position,"
                            + " content, status)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), workspaceId, sessionRowId, todo.snapshotSeq(),
                    todo.position(), todo.content(), todo.status());
        }
    }

    private void insertSubagents(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Subagent> subagents) {
        for (DshV4Domain.Subagent subagent : subagents) {
            jdbc.update(
                    "INSERT INTO harness_dsh_v4_subagents"
                            + " (id, workspace_id, session_id, child_session_id, kind,"
                            + " label, mode, edge_matched, source_seq, payload_json)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?::jsonb)",
                    UUID.randomUUID(), workspaceId, sessionRowId,
                    emptyToNull(subagent.childSessionId()), subagent.kind(),
                    emptyToNull(subagent.label()), emptyToNull(subagent.mode()),
                    subagent.sourceSeq(), subagent.payloadJson());
        }
    }

    private void insertAttachments(
            UUID workspaceId, UUID sessionRowId, List<DshV4Domain.Attachment> attachments) {
        for (DshV4Domain.Attachment attachment : attachments) {
            jdbc.update(
                    "INSERT INTO harness_dsh_v4_attachments"
                            + " (id, workspace_id, session_id, event_seq, file_id,"
                            + " source_kind, source_ref, original_name, mime_type,"
                            + " size_bytes, status)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), workspaceId, sessionRowId, attachment.eventSeq(),
                    attachment.fileId(), attachment.sourceKind(), attachment.sourceRef(),
                    attachment.originalName(), attachment.mimeType(),
                    attachment.sizeBytes(), attachment.status());
        }
    }

    private void crossCheckSubagents(UUID workspaceId) {
        jdbc.update(
                "UPDATE harness_dsh_v4_subagents s"
                        + " SET edge_matched = EXISTS ("
                        + " SELECT 1 FROM harness_dsh_v4_sessions c"
                        + " WHERE c.workspace_id = s.workspace_id"
                        + " AND c.source_session_id = s.child_session_id)"
                        + " WHERE s.workspace_id = ?",
                workspaceId);
    }

    private void setWorkspace(UUID workspaceId) {
        jdbc.queryForObject(
                "SELECT set_config('app.workspace_id', ?, true)",
                String.class, workspaceId.toString());
    }

    private <T> T inWorkspace(UUID workspaceId, JdbcWork<T> work) {
        return transactions.execute(status -> {
            setWorkspace(workspaceId);
            return work.run();
        });
    }

    @FunctionalInterface
    private interface JdbcWork<T> {
        T run();
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }
}
