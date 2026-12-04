-- task-1856: calendars become identity-bearing resources and every occurrence carries one.
--
-- V248 is free, but V249-V251 already exist. Flyway's default out-of-order policy is false, so
-- adding V248 now would fail on any database already at V251. This migration therefore takes the
-- next monotonic number, V252. A fresh database and an upgraded database follow the same path.
--
-- A calendar owner is a human account or an Agent principal. workspace_id is a sharing/filter
-- scope only, never calendar ownership. Existing occurrences keep their existing owner_user_id;
-- the new calendar_id is backfilled once and becomes required, with no legacy fallback path.

CREATE TABLE calendars (
    id                    uuid         PRIMARY KEY,
    owner_principal_kind  varchar(16)  NOT NULL
        CHECK (owner_principal_kind IN ('human', 'agent')),
    owner_principal_id    uuid         NOT NULL,
    workspace_id          uuid         REFERENCES workspaces (id) ON DELETE SET NULL,
    name                  varchar(200) NOT NULL CHECK (length(trim(name)) > 0),
    timezone              varchar(64)  NOT NULL,
    visibility_default    jsonb        NOT NULL
        CHECK (jsonb_typeof(visibility_default) = 'object'),
    status                varchar(16)  NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'archived')),
    is_default            boolean      NOT NULL DEFAULT false,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX idx_calendars_owner
    ON calendars (owner_principal_kind, owner_principal_id, status);
CREATE INDEX idx_calendars_workspace
    ON calendars (workspace_id, status)
    WHERE workspace_id IS NOT NULL;
CREATE UNIQUE INDEX uq_calendars_default_owner
    ON calendars (owner_principal_kind, owner_principal_id)
    WHERE is_default;

-- The owner reference is polymorphic, so a plain FK cannot prove the target exists. The trigger
-- keeps the reference honest without inventing a second ownership column.
CREATE FUNCTION xihe_calendars_owner_must_exist()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.owner_principal_kind = 'human' THEN
        IF NOT EXISTS (SELECT 1 FROM users u WHERE u.id = NEW.owner_principal_id) THEN
            RAISE EXCEPTION 'calendars.owner_principal_id must reference a human user'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.owner_principal_kind = 'agent' THEN
        IF NOT EXISTS (SELECT 1 FROM agent_principals p WHERE p.id = NEW.owner_principal_id) THEN
            RAISE EXCEPTION 'calendars.owner_principal_id must reference an Agent principal'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'calendars.owner_principal_kind must be human or agent'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_calendars_owner_must_exist
    BEFORE INSERT OR UPDATE OF owner_principal_kind, owner_principal_id
    ON calendars
    FOR EACH ROW
    EXECUTE FUNCTION xihe_calendars_owner_must_exist();

INSERT INTO calendars (
    id, owner_principal_kind, owner_principal_id, workspace_id, name, timezone,
    visibility_default, status, is_default, created_at, updated_at
)
SELECT
    gen_random_uuid(), 'human', u.id, NULL,
    left(coalesce(nullif(trim(u.name), ''), nullif(trim(u.username), ''), 'Calendar')
        || ' Calendar', 200),
    'UTC',
    '{
      "timeVisibility":"busy_only",
      "details":{"title":false,"description":false,"participants":false,"refs":false,
                 "conclusion":false},
      "management":{"readDetails":false,"writeEvents":false,"manage":false,"cancel":false},
      "audiences":["owner","instance_admin"],
      "explicitPrincipals":[]
    }'::jsonb,
    'active', true, now(), now()
FROM users u
WHERE ((u.status = 'ACTIVE' AND u.deleted_at IS NULL)
    OR EXISTS (SELECT 1 FROM calendar_events e WHERE e.owner_user_id = u.id))
  AND NOT EXISTS (
      SELECT 1 FROM calendars c
      WHERE c.owner_principal_kind = 'human' AND c.owner_principal_id = u.id
        AND c.is_default
  );

INSERT INTO calendars (
    id, owner_principal_kind, owner_principal_id, workspace_id, name, timezone,
    visibility_default, status, is_default, created_at, updated_at
)
SELECT
    gen_random_uuid(), 'agent', p.id, NULL,
    left(coalesce(nullif(trim(p.name), ''), 'Agent') || ' Calendar', 200),
    'UTC',
    '{
      "timeVisibility":"busy_only",
      "details":{"title":false,"description":false,"participants":false,"refs":false,
                 "conclusion":false},
      "management":{"readDetails":false,"writeEvents":false,"manage":false,"cancel":false},
      "audiences":["owner","instance_admin"],
      "explicitPrincipals":[]
    }'::jsonb,
    'active', true, now(), now()
FROM agent_principals p
WHERE (p.disabled_at IS NULL
    OR EXISTS (
        SELECT 1 FROM calendar_events e
        WHERE e.creator_type = 'agent'
          AND e.created_by_agent_principal_id = p.id
    ))
  AND NOT EXISTS (
      SELECT 1 FROM calendars c
      WHERE c.owner_principal_kind = 'agent' AND c.owner_principal_id = p.id
        AND c.is_default
  );

ALTER TABLE calendar_events
    ADD COLUMN calendar_id uuid;

UPDATE calendar_events e
SET calendar_id = c.id
FROM calendars c
WHERE e.creator_type = 'agent'
  AND e.created_by_agent_principal_id IS NOT NULL
  AND c.owner_principal_kind = 'agent'
  AND c.owner_principal_id = e.created_by_agent_principal_id
  AND c.is_default
  AND c.status = 'active';

UPDATE calendar_events e
SET calendar_id = c.id
FROM calendars c
WHERE e.calendar_id IS NULL
  AND e.creator_type = 'human'
  AND c.owner_principal_kind = 'human'
  AND c.owner_principal_id = e.owner_user_id
  AND c.is_default
  AND c.status = 'active';

ALTER TABLE calendar_events
    ADD COLUMN visibility_override jsonb;

ALTER TABLE calendar_events
    ADD CONSTRAINT ck_calendar_events_visibility_override
        CHECK (visibility_override IS NULL OR jsonb_typeof(visibility_override) = 'object');

ALTER TABLE calendar_events
    ALTER COLUMN calendar_id SET NOT NULL;

ALTER TABLE calendar_events
    ADD CONSTRAINT fk_calendar_events_calendar
        FOREIGN KEY (calendar_id) REFERENCES calendars (id) ON DELETE RESTRICT;

CREATE INDEX idx_calendar_events_calendar_window
    ON calendar_events (calendar_id, starts_at, ends_at);

-- The event owner stays the human whose time is being written. For a human calendar that is the
-- calendar owner; for an Agent calendar it is the Agent's frozen human owner. The event also cannot
-- carry a workspace different from a workspace-scoped calendar.
CREATE FUNCTION xihe_calendar_event_owner_matches_calendar()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    calendar_kind varchar(16);
    calendar_owner uuid;
    calendar_workspace uuid;
    expected_event_owner uuid;
BEGIN
    SELECT c.owner_principal_kind, c.owner_principal_id, c.workspace_id
      INTO calendar_kind, calendar_owner, calendar_workspace
      FROM calendars c
     WHERE c.id = NEW.calendar_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'calendar_events.calendar_id must reference an existing calendar'
            USING ERRCODE = '23514';
    END IF;

    IF calendar_kind = 'human' THEN
        expected_event_owner := calendar_owner;
    ELSE
        SELECT p.agent_owner_user_id INTO expected_event_owner
          FROM agent_principals p
         WHERE p.id = calendar_owner;
    END IF;

    IF expected_event_owner IS NULL OR expected_event_owner <> NEW.owner_user_id THEN
        RAISE EXCEPTION 'calendar_events.owner_user_id must match the calendar owner'
            USING ERRCODE = '23514';
    END IF;

    IF calendar_workspace IS NOT NULL
       AND NEW.workspace_id IS DISTINCT FROM calendar_workspace THEN
        RAISE EXCEPTION 'calendar_events.workspace_id must match a workspace-scoped calendar'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_calendar_event_owner_matches_calendar
    BEFORE INSERT OR UPDATE OF calendar_id, owner_user_id, workspace_id
    ON calendar_events
    FOR EACH ROW
    EXECUTE FUNCTION xihe_calendar_event_owner_matches_calendar();

COMMENT ON TABLE calendars IS
    'task-1856 identity-bearing calendar; workspace_id is scope/filter only, not ownership';
COMMENT ON COLUMN calendars.visibility_default IS
    'three axes: time visibility, detail fields, management; audiences are explicit';
COMMENT ON COLUMN calendar_events.calendar_id IS
    'required calendar identity; event owner_user_id remains the time owner';
