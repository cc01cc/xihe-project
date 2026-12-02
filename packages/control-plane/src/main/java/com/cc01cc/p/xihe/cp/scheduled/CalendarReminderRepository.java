package com.cc01cc.p.xihe.cp.scheduled;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Reminder configuration and the shared time-occurrence projection's calendar-facing reads. */
@Repository
public class CalendarReminderRepository {

    private static final RowMapper<ReminderConfig> MAPPER = (rs, rowNum) -> new ReminderConfig(
            rs.getObject("id", UUID.class),
            rs.getObject("workspace_id", UUID.class),
            rs.getObject("calendar_event_id", UUID.class),
            rs.getString("occurrence_key"),
            rs.getInt("offset_sec"),
            rs.getObject("scheduled_task_id", UUID.class),
            rs.getObject("subscription_id", UUID.class),
            rs.getBoolean("preparation_enabled"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    public CalendarReminderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID workspaceId, UUID calendarEventId, String occurrenceKey,
                       int offsetSec, UUID scheduledTaskId, UUID subscriptionId,
                       boolean preparationEnabled, Instant now) {
        jdbc.update("""
                INSERT INTO calendar_reminder_configs (
                    id, workspace_id, calendar_event_id, occurrence_key, offset_sec,
                    scheduled_task_id, subscription_id, preparation_enabled, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, workspaceId, calendarEventId, occurrenceKey, offsetSec,
                scheduledTaskId, subscriptionId, preparationEnabled,
                java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
    }

    public List<ReminderConfig> findByCalendarEventId(UUID calendarEventId) {
        return jdbc.query("""
                SELECT id, workspace_id, calendar_event_id, occurrence_key, offset_sec,
                       scheduled_task_id, subscription_id, preparation_enabled, created_at,
                       updated_at
                FROM calendar_reminder_configs
                WHERE calendar_event_id = ?
                ORDER BY offset_sec, created_at
                """, MAPPER, calendarEventId);
    }

    public Optional<ReminderConfig> findByScheduledTaskId(UUID scheduledTaskId) {
        return jdbc.query("""
                SELECT id, workspace_id, calendar_event_id, occurrence_key, offset_sec,
                       scheduled_task_id, subscription_id, preparation_enabled, created_at,
                       updated_at
                FROM calendar_reminder_configs
                WHERE scheduled_task_id = ?
                """, MAPPER, scheduledTaskId).stream().findFirst();
    }

    public int cancelOpenOccurrences(UUID scheduledTaskId) {
        return jdbc.update("""
                UPDATE trigger_schedule_occurrences
                SET status = 'cancelled'
                WHERE schedule_id = ? AND status IN ('claimed', 'published')
                """, scheduledTaskId);
    }

    public boolean hasPublishedOccurrence(UUID scheduledTaskId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM trigger_schedule_occurrences
                WHERE schedule_id = ? AND event_id IS NOT NULL
                """, Integer.class, scheduledTaskId);
        return count != null && count > 0;
    }

    public int updateSubscriptionAction(UUID subscriptionId, String actionSpecJson) {
        return jdbc.update("""
                UPDATE trigger_subscriptions
                SET action_spec = ?::jsonb, updated_at = NOW()
                WHERE id = ?
                """, actionSpecJson, subscriptionId);
    }

    public record ReminderConfig(
            UUID id,
            UUID workspaceId,
            UUID calendarEventId,
            String occurrenceKey,
            int offsetSec,
            UUID scheduledTaskId,
            UUID subscriptionId,
            boolean preparationEnabled,
            Instant createdAt,
            Instant updatedAt) {
    }
}
