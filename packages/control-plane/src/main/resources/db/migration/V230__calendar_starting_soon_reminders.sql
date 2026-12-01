-- task-1705 / D-1980 §7.2: calendar reminders consume the shared scheduled-task time source.
--
-- A calendar event remains the business occurrence. A reminder configuration points that occurrence
-- at one scheduled_tasks projection; the due scanner then writes the shared
-- trigger_schedule_occurrences row and the calendar.event.starting_soon fact. There is deliberately
-- no second time-occurrence table here.

ALTER TABLE scheduled_tasks DROP CONSTRAINT ck_scheduled_tasks_target_kind;
ALTER TABLE scheduled_tasks
    ADD CONSTRAINT ck_scheduled_tasks_target_kind CHECK (target_kind IN (
        'session_wakeup', 'job_dispatch', 'participant_wake', 'calendar_reminder'
    ));

ALTER TABLE scheduled_tasks DROP CONSTRAINT ck_scheduled_tasks_session_target;
ALTER TABLE scheduled_tasks
    ADD CONSTRAINT ck_scheduled_tasks_session_target CHECK (
        (target_kind = 'session_wakeup')
        OR (target_kind = 'participant_wake'
            AND target_session_id IS NOT NULL AND prompt IS NULL)
        OR (target_kind = 'calendar_reminder'
            AND target_session_id IS NULL AND prompt IS NULL)
        OR (target_kind = 'job_dispatch' AND target_session_id IS NULL AND prompt IS NULL)
    );

ALTER TABLE scheduled_tasks DROP CONSTRAINT ck_scheduled_tasks_prompt;
ALTER TABLE scheduled_tasks
    ADD CONSTRAINT ck_scheduled_tasks_prompt CHECK (
        (target_kind = 'session_wakeup' AND prompt IS NOT NULL)
        OR (target_kind = 'participant_wake' AND payload IS NOT NULL)
        OR (target_kind = 'calendar_reminder' AND payload IS NOT NULL)
        OR (target_kind = 'job_dispatch' AND payload IS NOT NULL)
    );

CREATE TABLE calendar_reminder_configs (
    id                     UUID         PRIMARY KEY,
    workspace_id           UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    calendar_event_id      UUID         NOT NULL
        REFERENCES calendar_events (id) ON DELETE CASCADE,
    occurrence_key         VARCHAR(200) NOT NULL,
    offset_sec             INTEGER      NOT NULL CHECK (offset_sec BETWEEN 0 AND 604800),
    scheduled_task_id      UUID         NOT NULL UNIQUE
        REFERENCES scheduled_tasks (id) ON DELETE CASCADE,
    subscription_id        UUID         NOT NULL
        REFERENCES trigger_subscriptions (id) ON DELETE CASCADE,
    preparation_enabled    BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_calendar_reminder_configs_offset
        UNIQUE (calendar_event_id, offset_sec),
    CONSTRAINT ck_calendar_reminder_configs_occurrence
        CHECK (length(trim(occurrence_key)) > 0)
);

CREATE INDEX idx_calendar_reminder_configs_event
    ON calendar_reminder_configs (calendar_event_id, offset_sec);
CREATE INDEX idx_calendar_reminder_configs_subscription
    ON calendar_reminder_configs (subscription_id);

COMMENT ON TABLE calendar_reminder_configs IS
    'task-1705: calendar occurrence reminder config; occurrence is trigger_schedule_occurrences';
COMMENT ON COLUMN calendar_reminder_configs.scheduled_task_id IS
    'time-source projection only; never a copy of the calendar business row';
COMMENT ON COLUMN calendar_reminder_configs.subscription_id IS
    'fixed notify_human(participants) subscription for this reminder offset';
