-- Calendar actual provenance is a trust label, not an admission rule.
-- V213 declared the source CHECK inline, so PostgreSQL auto-named it
-- ck_calendar_events_actual_source; drop both possible names before re-adding the closed set.
-- system_observed joins the existing sources for facts emitted by CP-owned system paths.
-- Only human_confirmed may carry confirmed_by_user_id/confirmed_at.

ALTER TABLE calendar_events DROP CONSTRAINT IF EXISTS calendar_events_actual_source_check;
ALTER TABLE calendar_events DROP CONSTRAINT IF EXISTS ck_calendar_events_actual_source;
ALTER TABLE calendar_events DROP CONSTRAINT IF EXISTS ck_calendar_events_actual_shape;

ALTER TABLE calendar_events
    ADD CONSTRAINT ck_calendar_events_actual_source CHECK (
        actual_source IS NULL
        OR actual_source IN (
            'human_confirmed', 'agent_reported', 'linked_run', 'system_observed'
        )
    );

ALTER TABLE calendar_events
    ADD CONSTRAINT ck_calendar_events_actual_shape CHECK (
        (view_kind = 'schedule'
            AND actual_source IS NULL
            AND confirmed_by_user_id IS NULL
            AND confirmed_at IS NULL)
        OR
        (view_kind = 'actual'
            AND actual_source IN (
                'human_confirmed', 'agent_reported', 'linked_run', 'system_observed'
            )
            AND preparation_enabled = false
            AND (
                (actual_source = 'human_confirmed'
                    AND confirmed_by_user_id IS NOT NULL
                    AND confirmed_at IS NOT NULL)
                OR
                (actual_source IN (
                    'agent_reported', 'linked_run', 'system_observed'
                )
                    AND confirmed_by_user_id IS NULL
                    AND confirmed_at IS NULL)
            ))
    );

COMMENT ON COLUMN calendar_events.actual_source IS
    'trust label; human_confirmed alone requires confirmed_by_user_id+confirmed_at';
