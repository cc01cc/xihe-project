-- V215 (task-1652 / 1648 Q4-Q5): product decision records.
--
-- Explicitly NOT `judge_decisions`: that table is a per-judge-call audit row. This table stores
-- reusable, project-level decisions.
--
-- Stored status is only proposed/effective/voided. `superseded` is derived on read from an
-- effective row's `replaces[]`; the replaced row is never mutated. `refs` is an association list,
-- never a second state source: task state stays in task, calendar time stays in calendar.
--
-- No permission atom is introduced here because the card's write scope does not include the
-- permission catalog/seeding files. Effective/voided reuse the existing human
-- `workspace:admin` capability (`WS_OWNER` plus instance-level ADMIN); agents are refused in the
-- service before that check. A dedicated `DECISION_EFFECTIVE` atom remains a Lead follow-up.

CREATE TABLE collab_decisions (
    id                  uuid         PRIMARY KEY,
    workspace_id        uuid         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    project_key         varchar(80),
    title               varchar(200) NOT NULL CHECK (length(trim(title)) > 0),
    summary             text         NOT NULL CHECK (length(trim(summary)) > 0),
    status              varchar(16)  NOT NULL
        CHECK (status IN ('proposed', 'effective', 'voided')),
    visibility          varchar(16)  NOT NULL
        CHECK (visibility IN ('private', 'workspace')),
    decided_by          uuid,
    decided_by_type     varchar(16)  CHECK (decided_by_type IS NULL OR decided_by_type IN ('human', 'agent')),
    decided_at          timestamptz,
    replaces            jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(replaces) = 'array'),
    revisit_when        timestamptz,
    defer_until         timestamptz,
    refs                jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(refs) = 'array'),
    evidence            jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(evidence) = 'array'),
    options_considered  jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(options_considered) = 'array'),
    created_by          uuid         NOT NULL,
    created_by_type     varchar(16)  NOT NULL CHECK (created_by_type IN ('human', 'agent')),
    void_reason         text,
    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_collab_decisions_decided
        CHECK (
            (status = 'proposed'
                AND decided_by IS NULL
                AND decided_by_type IS NULL
                AND decided_at IS NULL)
            OR
            (status IN ('effective', 'voided')
                AND decided_by IS NOT NULL
                AND decided_by_type = 'human'
                AND decided_at IS NOT NULL)
        )
);

CREATE INDEX idx_collab_decisions_workspace
    ON collab_decisions (workspace_id, created_at DESC, id DESC);
CREATE INDEX idx_collab_decisions_status ON collab_decisions (workspace_id, status);
CREATE INDEX idx_collab_decisions_project ON collab_decisions (workspace_id, project_key)
    WHERE project_key IS NOT NULL;
CREATE INDEX idx_collab_decisions_replaces ON collab_decisions USING gin (replaces);
CREATE INDEX idx_collab_decisions_refs ON collab_decisions USING gin (refs);

COMMENT ON TABLE collab_decisions IS
    'task-1652 product decision record; superseded is derived, never stored';
COMMENT ON COLUMN collab_decisions.replaces IS
    'new-row declaration of replaced effective decisions; old rows are immutable';
COMMENT ON COLUMN collab_decisions.visibility IS
    'private is creator-only; workspace is visible to every caller who can reach the workspace';
COMMENT ON COLUMN collab_decisions.refs IS
    'association only: task/session/run/calendar/announcement/commit/file';
