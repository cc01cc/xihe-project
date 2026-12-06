-- task-1920: calendar occurrences gain the user-data subject partition.
--
-- The event owner remains the human whose time is written. subject_user_id is the partition
-- boundary for rows an acting-user Agent wrote for that human: an empty subject keeps the
-- human/principal/workspace behavior, a non-empty subject is the Session owner served.
-- There is no second on-behalf column; audit_logs.on_behalf_of_user_id (V264) remains the single
-- acting-operation attribution.

ALTER TABLE calendar_events
    ADD COLUMN subject_user_id uuid
        REFERENCES users (id) ON DELETE SET NULL;

CREATE INDEX idx_calendar_events_subject_window
    ON calendar_events (subject_user_id, starts_at, ends_at)
    WHERE subject_user_id IS NOT NULL;

CREATE INDEX idx_calendar_events_subject_occurrence
    ON calendar_events (subject_user_id, occurrence_key)
    WHERE subject_user_id IS NOT NULL;

ALTER TABLE calendar_events
    DROP CONSTRAINT uq_calendar_events_occurrence;

-- The target form covers both the legacy human/principal key and the subject partition key:
-- COALESCE(subject, owner) -> owner for NULL subject, and -> subject for a subject row.
CREATE UNIQUE INDEX uq_calendar_events_occurrence
    ON calendar_events (calendar_id, COALESCE(subject_user_id, owner_user_id), occurrence_key);

COMMENT ON COLUMN calendar_events.subject_user_id IS
    'task-1920 user-data partition; non-null marks an acting-user Agent row for that human';
