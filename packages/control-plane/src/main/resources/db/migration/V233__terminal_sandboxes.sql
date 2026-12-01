-- task-1726 (D-1985): CP-side record of Runtime-owned IsolationSession sandboxes.
--
-- The Runtime creates one OS agent user + ephemeral workspace per PTY terminal.
-- Those are OS facts, not XH members: `agent_user_*` is never joined to users or
-- agent principals. CP records the opaque ids and the shared staging path so a
-- terminal can be traced to its run and seen as released after terminal_close.
--
-- This table is a projection, not a second authorization source: the runtime
-- still owns provisioning/teardown, and `status` only mirrors the observed
-- start/close lifecycle.

CREATE TABLE terminal_sandboxes (
    id                       UUID         PRIMARY KEY,
    terminal_id              TEXT         NOT NULL,
    sandbox_id               TEXT         NOT NULL,
    ephemeral_workspace_path TEXT         NOT NULL,
    run_id                   UUID,
    session_id               UUID,
    workspace_id             UUID         NOT NULL,
    user_id                  UUID         NOT NULL,
    agent_user_name          TEXT,
    agent_user_sid           TEXT,
    status                   VARCHAR(16)  NOT NULL,
    started_at               TIMESTAMPTZ  NOT NULL,
    released_at              TIMESTAMPTZ,
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_terminal_sandboxes_terminal UNIQUE (terminal_id),
    CONSTRAINT ck_terminal_sandboxes_status CHECK (status IN ('active', 'released'))
);

CREATE INDEX idx_terminal_sandboxes_run
    ON terminal_sandboxes (run_id, status)
    WHERE run_id IS NOT NULL;
CREATE INDEX idx_terminal_sandboxes_workspace
    ON terminal_sandboxes (workspace_id, status);

COMMENT ON TABLE terminal_sandboxes IS
    'task-1726: CP projection of Runtime IsolationSession terminals; not an authorization source';
COMMENT ON COLUMN terminal_sandboxes.agent_user_name IS
    'OS fact only; never mapped to an XH user or agent principal';
COMMENT ON COLUMN terminal_sandboxes.ephemeral_workspace_path IS
    'Shared staging directory returned by MXC provision; caller and sandbox agent user can see it';
