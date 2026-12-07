package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1912: the append-once, revert-by-mark store behind the guard-surface apply path (V278).
 *
 * <p>The table is created by {@code V278__task1912_guard_surface_applications.sql}; each row is
 * keyed by the advice delivery ({@code uq_guard_surface_delivery}) so a duplicated delivery cannot
 * apply twice. {@link #insert} therefore uses {@code ON CONFLICT DO NOTHING} and reports empty on
 * a replay — the caller then settles the delivery as already applied instead of failing.</p>
 *
 * <p><b>Revert is a one-way mark.</b> There is no delete path: after/at and the mark are the
 * history. A revert only flips {@code status} and stamps {@code reverted_at}, guarded by
 * {@code status = 'applied'} so a second revert is a no-op rather than a rewrite.</p>
 */
@Repository
public class GuardSurfaceApplyStore {

    private static final RowMapper<GuardSurfaceApplyRecord> ROW = (rs, rowNum) ->
            new GuardSurfaceApplyRecord(
                    rs.getObject("id", UUID.class),
                    rs.getObject("workspace_id", UUID.class),
                    rs.getObject("run_id", UUID.class),
                    rs.getObject("session_id", UUID.class),
                    rs.getObject("delivery_id", UUID.class),
                    rs.getObject("guard_principal_id", UUID.class),
                    rs.getString("advisor_kind"),
                    rs.getString("surface"),
                    rs.getString("event_type"),
                    TriggerJson.readArray(rs.getString("grant_refs")).stream()
                            .map(node -> node.asText()).toList(),
                    (ObjectNode) TriggerJson.readObject(rs.getString("before_doc")),
                    (ObjectNode) TriggerJson.readObject(rs.getString("after_doc")),
                    rs.getString("status"),
                    rs.getString("reason"),
                    instant(rs.getTimestamp("applied_at")),
                    rs.getTimestamp("reverted_at") == null
                            ? null : instant(rs.getTimestamp("reverted_at")));

    private final JdbcTemplate jdbc;

    public GuardSurfaceApplyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts one apply row. A replay of the same delivery answers empty (already applied). The
     * caller must treat that as "no change", never as a new apply.
     */
    public Optional<GuardSurfaceApplyRecord> insert(GuardSurfaceApplyRecord record) {
        if (record == null || record.deliveryId() == null || record.runId() == null
                || record.sessionId() == null || record.workspaceId() == null
                || record.guardPrincipalId() == null) {
            throw new IllegalArgumentException("guard-surface apply record is incomplete");
        }
        return jdbc.query("""
                INSERT INTO guard_surface_applications (
                    workspace_id, run_id, session_id, delivery_id, guard_principal_id,
                    advisor_kind, surface, event_type, grant_refs, before_doc, after_doc,
                    status, reason, applied_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb,
                          ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (delivery_id) DO NOTHING
                RETURNING id, workspace_id, run_id, session_id, delivery_id,
                          guard_principal_id, advisor_kind, surface, event_type,
                          grant_refs::text AS grant_refs, before_doc::text AS before_doc,
                          after_doc::text AS after_doc, status, reason, applied_at, reverted_at
                """, ROW,
                record.workspaceId(), record.runId(), record.sessionId(),
                record.deliveryId(), record.guardPrincipalId(), record.advisorKind(),
                record.surface(), record.eventType(),
                TriggerJson.write(refsArray(record.grantRefs())),
                TriggerJson.write(record.beforeDoc()), TriggerJson.write(record.afterDoc()),
                record.status() == null ? GuardSurfaceApplyRecord.STATUS_APPLIED
                        : record.status(),
                record.reason())
                .stream().findFirst();
    }

    /** The apply row of one delivery, applied or reverted. */
    public Optional<GuardSurfaceApplyRecord> forDelivery(UUID deliveryId) {
        return jdbc.query("""
                SELECT id, workspace_id, run_id, session_id, delivery_id, guard_principal_id,
                       advisor_kind, surface, event_type, grant_refs::text AS grant_refs,
                       before_doc::text AS before_doc, after_doc::text AS after_doc,
                       status, reason, applied_at, reverted_at
                FROM guard_surface_applications
                WHERE delivery_id = ?
                """, ROW, deliveryId).stream().findFirst();
    }

    /** The still-effective applies of one run, newest first, bounded. */
    public List<GuardSurfaceApplyRecord> appliedForRun(UUID runId, int limit) {
        int size = limit <= 0 ? 20 : Math.min(limit, 200);
        return jdbc.query("""
                SELECT id, workspace_id, run_id, session_id, delivery_id, guard_principal_id,
                       advisor_kind, surface, event_type, grant_refs::text AS grant_refs,
                       before_doc::text AS before_doc, after_doc::text AS after_doc,
                       status, reason, applied_at, reverted_at
                FROM guard_surface_applications
                WHERE run_id = ? AND status = 'applied'
                ORDER BY applied_at DESC, id DESC
                LIMIT ?
                """, ROW, runId, size);
    }

    /** One apply row by id, applied or reverted. */
    public Optional<GuardSurfaceApplyRecord> find(UUID id) {
        return jdbc.query("""
                SELECT id, workspace_id, run_id, session_id, delivery_id, guard_principal_id,
                       advisor_kind, surface, event_type, grant_refs::text AS grant_refs,
                       before_doc::text AS before_doc, after_doc::text AS after_doc,
                       status, reason, applied_at, reverted_at
                FROM guard_surface_applications
                WHERE id = ?
                """, ROW, id).stream().findFirst();
    }

    /** The still-effective applies of one workspace, newest first, bounded. */
    public List<GuardSurfaceApplyRecord> appliedForWorkspace(UUID workspaceId, int limit) {
        int size = limit <= 0 ? 20 : Math.min(limit, 200);
        return jdbc.query("""
                SELECT id, workspace_id, run_id, session_id, delivery_id, guard_principal_id,
                       advisor_kind, surface, event_type, grant_refs::text AS grant_refs,
                       before_doc::text AS before_doc, after_doc::text AS after_doc,
                       status, reason, applied_at, reverted_at
                FROM guard_surface_applications
                WHERE workspace_id = ? AND status = 'applied'
                ORDER BY applied_at DESC, id DESC
                LIMIT ?
                """, ROW, workspaceId, size);
    }

    /**
     * Marks one apply reverted. Returns {@code true} only when this call flipped the row; a second
     * revert or an unknown id answers {@code false}, so the caller can tell "reverted now" from
     * "already reverted" without reading first.
     */
    public boolean revert(UUID id, String reason) {
        int updated = jdbc.update("""
                UPDATE guard_surface_applications
                SET status = 'reverted',
                    reverted_at = CURRENT_TIMESTAMP,
                    reason = ?
                WHERE id = ? AND status = 'applied'
                """, boundedReason(reason), id);
        return updated == 1;
    }

    private static String boundedReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "reverted";
        }
        String value = reason.strip();
        return value.length() <= 200 ? value : value.substring(0, 200);
    }

    private static ArrayNode refsArray(List<String> refs) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        if (refs != null) {
            refs.stream().filter(ref -> ref != null && !ref.isBlank())
                    .limit(8).forEach(array::add);
        }
        return array;
    }

    private static java.time.Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
