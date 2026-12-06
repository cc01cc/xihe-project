-- task-2021: retire calendar_events.visibility and keep one stored visibility truth.
--
-- The event-level truth is visibility_override (V252). The old two-value column cannot express
-- none/busy_only/time_title/full_details, and every runtime read already goes through the
-- override. Backfill the only lossless mapping first: a private row becomes a busy-only,
-- details-hidden override; a workspace row keeps NULL override (inherits the calendar default).

UPDATE calendar_events
SET visibility_override = jsonb_build_object(
    'timeVisibility', 'busy_only',
    'details', jsonb_build_object(
        'title', false,
        'description', false,
        'participants', false,
        'refs', false,
        'conclusion', false
    )
), updated_at = now()
WHERE visibility = 'private'
  AND visibility_override IS NULL;

ALTER TABLE calendar_events
    DROP CONSTRAINT IF EXISTS ck_calendar_events_visibility_override;

ALTER TABLE calendar_events
    DROP COLUMN visibility;

ALTER TABLE calendar_events
    ADD CONSTRAINT ck_calendar_events_visibility_override
        CHECK (visibility_override IS NULL OR jsonb_typeof(visibility_override) = 'object');
