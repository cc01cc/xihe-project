package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TriggerScheduleOccurrenceRepository {
    public static final String STATUS_CLAIMED = "claimed";
    public static final String STATUS_PUBLISHED = "published";
    public static final String STATUS_CANCELLED = "cancelled";
    private static final RowMapper<Occurrence> OCCURRENCE_MAPPER =
            (rs, rowNum) -> new Occurrence(
                    rs.getObject("id", UUID.class),
                    rs.getObject("schedule_id", UUID.class),
                    rs.getString("occurrence_key"),
                    TriggerEventStore.instant(rs, "scheduled_for"),
                    rs.getString("status"),
                    rs.getObject("event_id", UUID.class),
                    TriggerEventStore.instant(rs, "claimed_at"),
                    TriggerEventStore.instant(rs, "created_at"));
    private final JdbcTemplate jdbc;
    public TriggerScheduleOccurrenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public static String occurrenceKey(UUID scheduleId, Instant scheduledFor) {
        return scheduleId + ":" + scheduledFor;
    }
    public UUID insertClaimed(UUID scheduleId, String occurrenceKey, Instant scheduledFor,
                              Instant claimedAt) {
        return jdbc.queryForObject("""
                INSERT INTO trigger_schedule_occurrences (
                    id, schedule_id, occurrence_key, scheduled_for, status, claimed_at
                ) VALUES (?, ?, ?, ?, 'claimed', ?)
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                UUID.randomUUID(), scheduleId, occurrenceKey,
                TriggerEventStore.timestamp(scheduledFor),
                TriggerEventStore.timestamp(claimedAt));
    }
    public int markPublished(UUID occurrenceId, UUID eventId) {
        return jdbc.update("""
                UPDATE trigger_schedule_occurrences
                SET status = 'published', event_id = ?
                WHERE id = ? AND status = 'claimed' AND event_id IS NULL
                """, eventId, occurrenceId);
    }
    public Optional<Occurrence> find(UUID scheduleId, String occurrenceKey) {
        return jdbc.query("""
                SELECT id, schedule_id, occurrence_key, scheduled_for, status, event_id,
                       claimed_at, created_at
                FROM trigger_schedule_occurrences
                WHERE schedule_id = ? AND occurrence_key = ?
                """, OCCURRENCE_MAPPER, scheduleId, occurrenceKey).stream().findFirst();
    }
    public List<Occurrence> findByScheduleId(UUID scheduleId) {
        return jdbc.query("""
                SELECT id, schedule_id, occurrence_key, scheduled_for, status, event_id,
                       claimed_at, created_at
                FROM trigger_schedule_occurrences
                WHERE schedule_id = ?
                ORDER BY scheduled_for, created_at
                """, OCCURRENCE_MAPPER, scheduleId);
    }
    public record Occurrence(
            UUID id,
            UUID scheduleId,
            String occurrenceKey,
            Instant scheduledFor,
            String status,
            UUID eventId,
            Instant claimedAt,
            Instant createdAt) {
    }
}
