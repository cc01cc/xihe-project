package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1913: the append-only decision record.
 *
 * <p>Rows are written for every delegated outcome (ALLOW, DENY and DEFER) so a user can always
 * see what the guard decided and refused. There is no update or delete path: the record is audit,
 * not state. {@code basisRefs} is stored as a JSON array of identifiers and never contains the
 * ask body.</p>
 */
@Repository
public class DecisionRecordStore {

    private static final RowMapper<DecisionRecordRow> RECORD_ROW = (rs, rowNum) -> new DecisionRecordRow(
            rs.getObject("id", UUID.class),
            rs.getObject("principal_id", UUID.class),
            rs.getObject("on_behalf_of_user_id", UUID.class),
            rs.getString("subject_kind"),
            rs.getString("subject_id"),
            rs.getString("outcome"),
            rs.getBigDecimal("confidence"),
            rs.getBoolean("reversible"),
            decodeRefs(rs.getString("basis_refs")),
            rs.getString("reason"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    public DecisionRecordStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Appends one decision row. The caller passes the already-validated {@link
     * DecisionGuardRecord.Decision}, so this store never reinterprets an outcome.
     */
    public DecisionRecordRow append(UUID principalId, UUID onBehalfOfUserId,
                                    DecisionGuardRecord.SubjectKind subjectKind, String subjectId,
                                    DecisionGuardRecord.Decision decision) {
        return jdbc.queryForObject("""
                INSERT INTO decision_records (
                    principal_id, on_behalf_of_user_id, subject_kind, subject_id, outcome,
                    confidence, reversible, basis_refs, reason, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, CURRENT_TIMESTAMP)
                RETURNING id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                          outcome, confidence, reversible, basis_refs, reason, created_at
                """, RECORD_ROW, principalId, onBehalfOfUserId, subjectKind.wireName(), subjectId,
                decision.outcome().wireName(), BigDecimal.valueOf(decision.confidence()),
                decision.reversible(), encodeRefs(decision.basisRefs()), decision.reason());
    }

    /** The decisions the guard took for one user, newest first (bounded page). */
    public List<DecisionRecordRow> forUser(UUID onBehalfOfUserId, int limit) {
        int size = limit <= 0 ? 20 : Math.min(limit, 100);
        return jdbc.query("""
                SELECT id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                       outcome, confidence, reversible, basis_refs, reason, created_at
                FROM decision_records
                WHERE on_behalf_of_user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """, RECORD_ROW, onBehalfOfUserId, size);
    }

    /** The decisions written for one exact subject, newest first. */
    public List<DecisionRecordRow> forSubject(DecisionGuardRecord.SubjectKind subjectKind,
                                              String subjectId) {
        return jdbc.query("""
                SELECT id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                       outcome, confidence, reversible, basis_refs, reason, created_at
                FROM decision_records
                WHERE subject_kind = ? AND subject_id = ?
                ORDER BY created_at DESC, id DESC
                """, RECORD_ROW, subjectKind.wireName(), subjectId);
    }

    static String encodeRefs(List<String> refs) {
        ArrayNode array = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        for (String ref : refs) {
            array.add(ref);
        }
        return TriggerJson.write(array);
    }

    static List<String> decodeRefs(String json) {
        return TriggerJson.readArray(json).stream()
                .map(node -> node.asText())
                .toList();
    }

    /** One decision-record row; {@code createdAt} is the append time of the decision. */
    public record DecisionRecordRow(
            UUID id,
            UUID principalId,
            UUID onBehalfOfUserId,
            String subjectKind,
            String subjectId,
            String outcome,
            BigDecimal confidence,
            boolean reversible,
            List<String> basisRefs,
            String reason,
            Instant createdAt) {

        public double confidenceValue() {
            return confidence == null ? 0.0 : confidence.doubleValue();
        }
    }
}
