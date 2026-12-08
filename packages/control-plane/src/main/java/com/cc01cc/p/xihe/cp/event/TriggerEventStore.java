package com.cc01cc.p.xihe.cp.event;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC persistence for the immutable event row; SQL is the concurrency boundary. */
@Repository
public class TriggerEventStore {

    private static final String EVENT_COLUMNS = """
            id, event_key, type, workspace_id, source_kind, source_id, actor_kind, actor_id,
            subject_type, subject_id, subject_revision, visibility, occurred_at, recorded_at,
            payload::text AS payload_json, correlation_id, causation_event_id, root_event_id,
            automation_depth
            """;

    private static final RowMapper<TriggerRecords.EventFact> EVENT_MAPPER =
            TriggerEventStore::mapEvent;

    private final JdbcTemplate jdbc;
    private final boolean h2;

    public TriggerEventStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.h2 = isH2(jdbc);
    }

    public UUID insertOrGet(TriggerRecords.EventDraft draft) {
        if (h2) {
            return insertOrGetH2(draft);
        }
        List<UUID> inserted = jdbc.query("""
                INSERT INTO trigger_events (
                    id, event_key, type, schema_version, workspace_id, source_kind, source_id,
                    actor_kind, actor_id, subject_type, subject_id, subject_revision, visibility,
                    occurred_at, payload, correlation_id, causation_event_id, root_event_id,
                    automation_depth
                ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                ON CONFLICT (event_key) DO NOTHING
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                UUID.randomUUID(), draft.eventKey(), draft.type().wireName(), draft.workspaceId(),
                draft.sourceKind().wireName(), draft.sourceId(), draft.actorKind().wireName(),
                draft.actorId(), draft.subjectType(), draft.subjectId(), draft.subjectRevision(),
                draft.visibility().wireName(), timestamp(draft.occurredAt()),
                TriggerJson.write(draft.payload()), draft.correlationId(), draft.causationEventId(),
                draft.rootEventId(), draft.automationDepth());
        if (!inserted.isEmpty()) {
            return inserted.getFirst();
        }
        return jdbc.queryForObject("SELECT id FROM trigger_events WHERE event_key = ?",
                (rs, rowNum) -> rs.getObject("id", UUID.class), draft.eventKey());
    }

    /**
     * H2 is the legacy Java-lifecycle lane, not a merge-safety net. It has no
     * {@code ON CONFLICT ... DO NOTHING}, so the same append-only insert is expressed as a
     * {@code MERGE} keyed by {@code event_key}. PostgreSQL remains the only concurrency
     * boundary the product relies on; this branch keeps H2 classes able to drive a terminal
     * transition without teaching the H2 schema a PostgreSQL-only statement.
     */
    private UUID insertOrGetH2(TriggerRecords.EventDraft draft) {
        jdbc.update("""
                MERGE INTO trigger_events (
                    id, event_key, type, schema_version, workspace_id, source_kind, source_id,
                    actor_kind, actor_id, subject_type, subject_id, subject_revision, visibility,
                    occurred_at, payload, correlation_id, causation_event_id, root_event_id,
                    automation_depth
                ) KEY (event_key) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, ?)
                """,
                UUID.randomUUID(), draft.eventKey(), draft.type().wireName(), draft.workspaceId(),
                draft.sourceKind().wireName(), draft.sourceId(), draft.actorKind().wireName(),
                draft.actorId(), draft.subjectType(), draft.subjectId(), draft.subjectRevision(),
                draft.visibility().wireName(), timestamp(draft.occurredAt()),
                TriggerJson.write(draft.payload()), draft.correlationId(), draft.causationEventId(),
                draft.rootEventId(), draft.automationDepth());
        return jdbc.queryForObject("SELECT id FROM trigger_events WHERE event_key = ?",
                (rs, rowNum) -> rs.getObject("id", UUID.class), draft.eventKey());
    }

    private static boolean isH2(JdbcTemplate jdbc) {
        try (var connection = jdbc.getDataSource().getConnection()) {
            return "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        } catch (SQLException unavailable) {
            return false;
        }
    }

    public Optional<TriggerRecords.EventFact> findById(UUID id) {
        List<TriggerRecords.EventFact> rows = jdbc.query("SELECT " + EVENT_COLUMNS
                + " FROM trigger_events WHERE id = ?", EVENT_MAPPER, id);
        return rows.stream().findFirst();
    }

    /** Locks a bounded batch. The lock is held until the fan-out transaction commits. */
    public List<TriggerRecords.EventFact> lockUnfanned(int limit) {
        return jdbc.query("SELECT " + EVENT_COLUMNS
                + " FROM trigger_events WHERE fanout_at IS NULL"
                + " ORDER BY recorded_at LIMIT ? FOR UPDATE SKIP LOCKED",
                EVENT_MAPPER, limit);
    }

    public void markFanout(UUID eventId, Instant at) {
        jdbc.update("UPDATE trigger_events SET fanout_at = ? WHERE id = ? AND fanout_at IS NULL",
                timestamp(at), eventId);
    }

    public List<TriggerRecords.EventView> recent(UUID workspaceId, int limit) {
        return jdbc.query("""
                SELECT id, event_key, type, workspace_id, occurred_at, fanout_at, automation_depth
                FROM trigger_events
                WHERE workspace_id = ?
                ORDER BY recorded_at DESC
                LIMIT ?
                """, (rs, rowNum) -> new TriggerRecords.EventView(
                rs.getObject("id", UUID.class),
                rs.getString("event_key"),
                TriggerTypes.EventType.fromWire(rs.getString("type")),
                rs.getObject("workspace_id", UUID.class),
                instant(rs, "occurred_at"),
                instant(rs, "fanout_at"),
                rs.getInt("automation_depth")), workspaceId, limit);
    }

    public static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    public static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    static TriggerRecords.EventFact mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new TriggerRecords.EventFact(
                rs.getObject("id", UUID.class),
                rs.getString("event_key"),
                TriggerTypes.EventType.fromWire(rs.getString("type")),
                rs.getObject("workspace_id", UUID.class),
                TriggerTypes.SourceKind.fromWire(rs.getString("source_kind")),
                rs.getString("source_id"),
                TriggerTypes.ActorKind.fromWire(rs.getString("actor_kind")),
                rs.getString("actor_id"),
                rs.getString("subject_type"),
                rs.getString("subject_id"),
                rs.getObject("subject_revision", Long.class),
                TriggerTypes.Visibility.valueOf(rs.getString("visibility").toUpperCase()),
                instant(rs, "occurred_at"),
                instant(rs, "recorded_at"),
                TriggerJson.readObject(rs.getString("payload_json")),
                rs.getString("correlation_id"),
                rs.getObject("causation_event_id", UUID.class),
                rs.getObject("root_event_id", UUID.class),
                rs.getInt("automation_depth"));
    }
}
