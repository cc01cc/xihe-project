package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SessionMetadata;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SourceMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Read-model queries that sit beside the importer's five-store write boundary. */
@Service
public class JdbcHarnessHistoryReadStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcHarnessHistoryReadStore(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Optional<SessionMetadata> sessionMetadata(UUID workspaceId, UUID sessionId) {
        requireWorkspace(workspaceId);
        if (sessionId == null) {
            return Optional.empty();
        }
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT hs.id, hs.source_id, s.source_kind, s.label, s.source_id AS source_key,"
                        + " hs.source_session_id, s.format_family,"
                        + " COALESCE(hs.source_format_version,"
                        + " s.detected_format_version) AS format_version,"
                        + " COALESCE(hs.adapter_version, s.adapter_version) AS adapter_version,"
                        + " hs.normalized_schema_version,"
                        + " COALESCE(hs.completeness, 'full') AS completeness,"
                        + " hs.projection_domain, s.detection_confidence,"
                        + " s.detection_evidence, hs.visibility, hs.owner_user_id,"
                        + " hs.last_imported_at"
                        + " FROM harness_sessions hs"
                        + " JOIN harness_sources s ON s.id = hs.source_id"
                        + " AND s.workspace_id = hs.workspace_id"
                        + " WHERE hs.workspace_id = ? AND hs.id = ?",
                (RowMapper<SessionMetadata>) (rs, rowNum) -> new SessionMetadata(
                        rs.getObject("id", UUID.class),
                        rs.getObject("source_id", UUID.class),
                        rs.getString("source_kind"),
                        rs.getString("label"),
                        rs.getString("source_key"),
                        rs.getString("source_session_id"),
                        rs.getString("format_family"),
                        integer(rs, "format_version"),
                        rs.getString("adapter_version"),
                        rs.getString("normalized_schema_version"),
                        rs.getString("completeness"),
                        rs.getString("projection_domain"),
                        rs.getString("detection_confidence"),
                        rs.getString("detection_evidence"),
                        rs.getString("visibility"),
                        rs.getObject("owner_user_id", UUID.class).toString(),
                        instant(rs, "last_imported_at")),
                workspaceId, sessionId).stream().findFirst());
    }

    public List<SourceMetadata> listSources(UUID workspaceId) {
        requireWorkspace(workspaceId);
        return inWorkspace(workspaceId, ignored -> jdbc.query(
                "SELECT id, source_kind, source_id, label, owner_user_id, visibility,"
                        + " format_family, detected_format_version, adapter_version,"
                        + " detection_confidence, detection_evidence, created_at,"
                        + " last_import_at"
                        + " FROM harness_sources"
                        + " WHERE workspace_id = ?"
                        + " ORDER BY last_import_at DESC NULLS LAST, created_at DESC",
                (RowMapper<SourceMetadata>) (rs, rowNum) -> new SourceMetadata(
                        rs.getObject("id", UUID.class),
                        rs.getString("source_kind"),
                        rs.getString("source_id"),
                        rs.getString("label"),
                        rs.getObject("owner_user_id", UUID.class).toString(),
                        rs.getString("visibility"),
                        rs.getString("format_family"),
                        integer(rs, "detected_format_version"),
                        rs.getString("adapter_version"),
                        rs.getString("detection_confidence"),
                        rs.getString("detection_evidence"),
                        instant(rs, "created_at"),
                        instant(rs, "last_import_at")),
                workspaceId));
    }

    private static Integer integer(ResultSet rs, String column) throws SQLException {
        Number value = (Number) rs.getObject(column);
        return value == null ? null : value.intValue();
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
}
