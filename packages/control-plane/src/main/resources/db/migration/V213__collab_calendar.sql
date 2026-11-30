-- V213 (task-1650 / 1648 Q1,Q7): calendar occurrences with independent availability,
-- interruption, and Agent-question policies.
--
-- This is deliberately NOT `scheduled_tasks`: scheduled_tasks is a time trigger with
-- delay_once/cron firing rules. A calendar row is a human-owned occurrence. It may point at a
-- scheduled task through `scheduled_task_id`, but it never reuses that table as its business
-- entity and never copies task state.
--
-- An actual row is an explicit human confirmation. Runs/jobs/files/acceptance never create an
-- actual automatically. `agent_reported` remains possible for a later Agent observation surface,
-- but it is never labelled human-confirmed and does not satisfy `confirmed_by_user_id`.
--
-- `occurrence_key` is stable for one occurrence. Rescheduling updates this row in place (same key),
-- so task-1693 can cancel or re-arm the prior reminder rather than creating a second reminder.

CREATE TABLE calendar_events (
    id                              uuid         PRIMARY KEY,
    workspace_id                    uuid         REFERENCES workspaces (id) ON DELETE CASCADE,
    owner_user_id                   uuid         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    creator_type                    varchar(16)  NOT NULL
        CHECK (creator_type IN ('human', 'agent')),
    created_by_user_id              uuid         REFERENCES users (id) ON DELETE SET NULL,
    created_by_agent_principal_id   uuid         REFERENCES agent_principals (id) ON DELETE SET NULL,
    view_kind                       varchar(16)  NOT NULL
        CHECK (view_kind IN ('schedule', 'actual')),
    status                          varchar(16)  NOT NULL
        CHECK (status IN ('proposed', 'accepted', 'declined', 'cancelled', 'confirmed')),
    title                           varchar(200) NOT NULL CHECK (length(trim(title)) > 0),
    description                     text,
    starts_at                       timestamptz  NOT NULL,
    ends_at                         timestamptz  NOT NULL,
    timezone                        varchar(64)  NOT NULL,
    availability                    varchar(16)  NOT NULL
        CHECK (availability IN ('free', 'busy', 'tentative')),
    disturbance                     varchar(16)  NOT NULL
        CHECK (disturbance IN ('silent', 'async', 'urgent', 'live')),
    agent_question_policy           varchar(16)  NOT NULL
        CHECK (agent_question_policy IN ('allowed', 'async_only', 'blocked')),
    visibility                      varchar(16)  NOT NULL
        CHECK (visibility IN ('private', 'workspace')),
    occurrence_key                  varchar(200) NOT NULL
        CHECK (length(trim(occurrence_key)) > 0),
    participants                    jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(participants) = 'array'),
    refs                            jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(refs) = 'array'),
    scheduled_task_id               uuid         REFERENCES scheduled_tasks (id) ON DELETE SET NULL,
    linked_run_id                   uuid         REFERENCES chat_runs (id) ON DELETE SET NULL,
    conclusion                      text,
    actual_source                   varchar(24)
        CHECK (actual_source IS NULL
            OR actual_source IN ('human_confirmed', 'agent_reported', 'linked_run')),
    confirmed_by_user_id            uuid         REFERENCES users (id) ON DELETE SET NULL,
    confirmed_at                    timestamptz,
    preparation_enabled             boolean      NOT NULL DEFAULT false,
    revision                        bigint       NOT NULL DEFAULT 0,
    created_at                      timestamptz  NOT NULL DEFAULT now(),
    updated_at                      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_calendar_events_occurrence UNIQUE (owner_user_id, occurrence_key),
    CONSTRAINT ck_calendar_events_time_order CHECK (starts_at < ends_at),
    CONSTRAINT ck_calendar_events_creator_shape CHECK (
        (creator_type = 'human'
            AND created_by_user_id IS NOT NULL
            AND created_by_agent_principal_id IS NULL)
        OR
        (creator_type = 'agent'
            AND created_by_user_id IS NULL
            AND created_by_agent_principal_id IS NOT NULL)
    ),
    CONSTRAINT ck_calendar_events_view_status CHECK (
        (view_kind = 'schedule'
            AND status IN ('proposed', 'accepted', 'declined', 'cancelled'))
        OR
        (view_kind = 'actual' AND status = 'confirmed')
    ),
    CONSTRAINT ck_calendar_events_actual_shape CHECK (
        (view_kind = 'schedule'
            AND actual_source IS NULL
            AND confirmed_by_user_id IS NULL
            AND confirmed_at IS NULL)
        OR
        (view_kind = 'actual'
            AND actual_source IN ('human_confirmed', 'agent_reported', 'linked_run')
            AND preparation_enabled = false
            AND (
                (actual_source = 'human_confirmed'
                    AND confirmed_by_user_id IS NOT NULL
                    AND confirmed_at IS NOT NULL)
                OR
                (actual_source IN ('agent_reported', 'linked_run')
                    AND confirmed_by_user_id IS NULL
                    AND confirmed_at IS NULL)
            ))
    )
);

CREATE INDEX idx_calendar_events_owner_window
    ON calendar_events (owner_user_id, starts_at, ends_at);
CREATE INDEX idx_calendar_events_owner_workspace_window
    ON calendar_events (owner_user_id, workspace_id, starts_at, ends_at)
    WHERE workspace_id IS NOT NULL;
CREATE INDEX idx_calendar_events_workspace_busy
    ON calendar_events (workspace_id, starts_at, ends_at)
    WHERE workspace_id IS NOT NULL
      AND view_kind = 'schedule'
      AND status = 'accepted'
      AND availability <> 'free';
CREATE INDEX idx_calendar_events_linked_run
    ON calendar_events (linked_run_id)
    WHERE linked_run_id IS NOT NULL;

COMMENT ON TABLE calendar_events IS
    'task-1650 human-owned calendar occurrence; not a scheduled_tasks row';
COMMENT ON COLUMN calendar_events.availability IS
    'free/busy/tentative; independent from disturbance and agent_question_policy';
COMMENT ON COLUMN calendar_events.disturbance IS
    'silent/async/urgent/live; how this occurrence may interrupt its owner';
COMMENT ON COLUMN calendar_events.agent_question_policy IS
    'allowed/async_only/blocked; whether an Agent may ask during this occurrence';
COMMENT ON COLUMN calendar_events.occurrence_key IS
    'stable occurrence identity for task-1693 reminder dedupe; reschedule keeps this value';
COMMENT ON COLUMN calendar_events.actual_source IS
    'human_confirmed requires confirmed_by_user_id+confirmed_at; inference is forbidden';
