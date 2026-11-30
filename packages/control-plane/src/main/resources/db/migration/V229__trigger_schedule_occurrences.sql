-- task-1712 / D-1980 §7: scheduled_tasks is a time source; each due instant is an occurrence.
--
-- The occurrence row is the stable event identity. The scanner claims the scheduled_tasks row,
-- inserts this occurrence, writes the immutable schedule.due fact and advances next_fire_at in one
-- transaction. A duplicate (schedule_id, occurrence_key) is a lost claim, never a second event.

ALTER TABLE scheduled_tasks
    ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN scheduled_tasks.enabled IS
    'task-1712: due-scan gate; terminal/disposed rows are disabled';
COMMENT ON COLUMN scheduled_tasks.status IS
    'legacy time-source/disposition vocabulary; firing/missed are not action outcomes after task-1712';
COMMENT ON COLUMN scheduled_tasks.missed_count IS
    'legacy time-source stall count; never an action retry ledger';

CREATE TABLE trigger_schedule_occurrences (
    id                UUID         PRIMARY KEY,
    schedule_id       UUID         NOT NULL,
    occurrence_key    VARCHAR(160) NOT NULL,
    scheduled_for     TIMESTAMPTZ  NOT NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'claimed',
    event_id          UUID,
    claimed_at        TIMESTAMPTZ  NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_trigger_schedule_occurrences_schedule
        FOREIGN KEY (schedule_id) REFERENCES scheduled_tasks (id) ON DELETE CASCADE,
    CONSTRAINT fk_trigger_schedule_occurrences_event
        FOREIGN KEY (event_id) REFERENCES trigger_events (id) ON DELETE SET NULL,
    CONSTRAINT uq_trigger_schedule_occurrences_identity
        UNIQUE (schedule_id, occurrence_key),
    CONSTRAINT ck_trigger_schedule_occurrences_status
        CHECK (status IN ('claimed', 'published', 'cancelled')),
    CONSTRAINT ck_trigger_schedule_occurrences_published_event
        CHECK (
            (status = 'claimed' AND event_id IS NULL)
            OR (status = 'published' AND event_id IS NOT NULL)
            OR status = 'cancelled'
        )
);

CREATE INDEX idx_trigger_schedule_occurrences_schedule
    ON trigger_schedule_occurrences (schedule_id, scheduled_for);
CREATE INDEX idx_trigger_schedule_occurrences_event
    ON trigger_schedule_occurrences (event_id)
    WHERE event_id IS NOT NULL;

COMMENT ON TABLE trigger_schedule_occurrences IS
    'task-1712: one concrete time occurrence; task-1705 calendar reminders must consume this table';
COMMENT ON COLUMN trigger_schedule_occurrences.occurrence_key IS
    'stable from schedule_id + scheduled_for; unique with schedule_id';
COMMENT ON COLUMN trigger_schedule_occurrences.event_id IS
    'the schedule.due fact written in the same transaction; NULL only before publishing commits';

-- Migrate the three legacy direct-dispatch targets to fixed automation subscriptions. The filter
-- deliberately reuses refs:["schedule:<id>"]; no scheduleIds filter key is introduced.
INSERT INTO trigger_subscriptions (
    id, workspace_id, owner_principal_kind, owner_principal_id, event_type, filter_json,
    handler_kind, action_kind, action_spec, enabled, enabled_since, revision,
    created_by_principal_kind, created_by_principal_id
)
SELECT
    gen_random_uuid(),
    t.workspace_id,
    CASE WHEN t.agent_principal_id IS NULL THEN 'user' ELSE 'agent' END,
    COALESCE(t.agent_principal_id, t.user_id),
    'schedule.due',
    jsonb_build_object('refs', jsonb_build_array('schedule:' || t.id::text)),
    'automation',
    CASE t.target_kind
        WHEN 'session_wakeup' THEN 'start_agent_run'
        WHEN 'job_dispatch' THEN 'start_workspace_job'
        WHEN 'participant_wake' THEN 'wake_agent'
    END,
    CASE t.target_kind
        WHEN 'session_wakeup' THEN jsonb_build_object(
            'sessionId', t.target_session_id::text,
            'prompt', t.prompt)
        WHEN 'job_dispatch' THEN jsonb_strip_nulls(jsonb_build_object(
            'command', NULLIF(btrim(t.payload->>'command'), ''),
            'args', CASE WHEN jsonb_typeof(t.payload->'args') = 'array'
                THEN t.payload->'args' ELSE '[]'::jsonb END,
            'cwd', NULLIF(t.payload->>'cwd', ''),
            'timeoutSecs', CASE WHEN jsonb_typeof(t.payload->'timeoutSecs') = 'number'
                THEN t.payload->'timeoutSecs' ELSE NULL END,
            'scope', CASE WHEN t.payload->>'scope' IN ('run', 'session', 'workspace')
                THEN t.payload->>'scope' ELSE 'workspace' END))
        WHEN 'participant_wake' THEN jsonb_build_object(
            'participantId', t.payload->>'participantId')
    END,
    TRUE,
    NOW(),
    0,
    'system',
    t.user_id
FROM scheduled_tasks t
WHERE t.target_kind IN ('session_wakeup', 'job_dispatch', 'participant_wake')
  AND (
    (t.target_kind = 'session_wakeup'
        AND t.target_session_id IS NOT NULL
        AND t.prompt IS NOT NULL
        AND btrim(t.prompt) <> '')
    OR
    (t.target_kind = 'job_dispatch'
        AND t.payload IS NOT NULL
        AND NULLIF(btrim(t.payload->>'command'), '') IS NOT NULL)
    OR
    (t.target_kind = 'participant_wake'
        AND t.payload IS NOT NULL
        AND t.payload->>'participantId' ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
  )
  AND NOT EXISTS (
      SELECT 1
      FROM trigger_subscriptions s
      WHERE s.workspace_id = t.workspace_id
        AND s.event_type = 'schedule.due'
        AND s.filter_json = jsonb_build_object(
            'refs', jsonb_build_array('schedule:' || t.id::text))
  );
