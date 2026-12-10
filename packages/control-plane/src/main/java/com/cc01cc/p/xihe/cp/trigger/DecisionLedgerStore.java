package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.time.Instant;

/**
 * task-1913: the append-only decision record.
 *
 * <p>Rows are written for every delegated outcome (ALLOW, DENY and DEFER) so a user can always
 * see what the guard decided and refused. There is no update or delete path: the record is audit,
 * not state. {@code basisRefs} is stored as a JSON array of identifiers and never contains the
 * ask body.</p>
 */
@Repository
public class DecisionLedgerStore {

    private static final RowMapper<LedgerRow> LEDGER_ROW = (rs, rowNum) -> new LedgerRow(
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

    public DecisionLedgerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Appends one decision row. The caller passes the already-validated {@link
     * DecisionGuardRecord.Decision}, so this store never reinterprets an outcome.
     */
    public LedgerRow append(UUID principalId, UUID onBehalfOfUserId,
                            DecisionGuardRecord.SubjectKind subjectKind, String subjectId,
                            DecisionGuardRecord.Decision decision) {
        return jdbc.queryForObject("""
                INSERT INTO decision_ledger (
                    principal_id, on_behalf_of_user_id, subject_kind, subject_id, outcome,
                    confidence, reversible, basis_refs, reason, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, CURRENT_TIMESTAMP)
                RETURNING id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                          outcome, confidence, reversible, basis_refs, reason, created_at
                """, LEDGER_ROW, principalId, onBehalfOfUserId, subjectKind.wireName(), subjectId,
                decision.outcome().wireName(), BigDecimal.valueOf(decision.confidence()),
                decision.reversible(), encodeRefs(decision.basisRefs()), decision.reason());
    }

    /** The decisions the guard took for one user, newest first (bounded page). */
    public List<LedgerRow> forUser(UUID onBehalfOfUserId, int limit) {
        int size = limit <= 0 ? 20 : Math.min(limit, 100);
        return jdbc.query("""
                SELECT id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                       outcome, confidence, reversible, basis_refs, reason, created_at
                FROM decision_ledger
                WHERE on_behalf_of_user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """, LEDGER_ROW, onBehalfOfUserId, size);
    }

    /** The decisions written for one exact subject, newest first. */
    public List<LedgerRow> forSubject(DecisionGuardRecord.SubjectKind subjectKind,
                                      String subjectId) {
        return jdbc.query("""
                SELECT id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                       outcome, confidence, reversible, basis_refs, reason, created_at
                FROM decision_ledger
                WHERE subject_kind = ? AND subject_id = ?
                ORDER BY created_at DESC, id DESC
                """, LEDGER_ROW, subjectKind.wireName(), subjectId);
    }

    /**
     * JSON array encoding without a JSON dependency: refs were already reduced to bounded
     * identifiers by {@link DecisionGuardRecord.Decision}, so quoting + backslash escaping is
     * sufficient and keeps this store independent of the Jackson/Jackson-3 split.
     */
    static String encodeRefs(List<String> refs) {
        ArrayNode array = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        for (String ref : refs) {
            array.add(ref);
        }
        return TriggerJson.write(array);
    }

    /** Decodes the JSON array with the shared Jackson 3 mapper; malformed content fails loud. */
    static List<String> decodeRefs(String json) {
        return TriggerJson.readArray(json).stream()
                .map(node -> node.asText())
                .toList();
    }

    /** One decision-record row; {@code createdAt} is the append time of the decision. */
    public record LedgerRow(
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
