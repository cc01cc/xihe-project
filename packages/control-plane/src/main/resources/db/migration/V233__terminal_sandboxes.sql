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
--
-- A pending row is written before CP calls Runtime. It therefore has no terminal
-- id or sandbox id yet. One invocation owns at most one row, and one run owns at
-- most one terminal ever, including after a tombstone/released state.

CREATE TABLE terminal_sandboxes (
    id                       UUID         PRIMARY KEY,
    invocation_id            UUID         NOT NULL,
    terminal_id              TEXT,
    sandbox_id               TEXT,
    ephemeral_workspace_path TEXT,
    run_id                   UUID         NOT NULL,
    session_id               UUID,
    workspace_id             UUID         NOT NULL,
    user_id                  UUID         NOT NULL,
    agent_user_name          TEXT,
    agent_user_sid           TEXT,
    status                   VARCHAR(16)  NOT NULL,
    status_reason            VARCHAR(64),
    started_at               TIMESTAMPTZ  NOT NULL,
    failed_at                TIMESTAMPTZ,
    released_at              TIMESTAMPTZ,
    release_reason           VARCHAR(64),
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_terminal_sandboxes_invocation UNIQUE (invocation_id),
    CONSTRAINT uq_terminal_sandboxes_run UNIQUE (run_id),
    CONSTRAINT uq_terminal_sandboxes_terminal UNIQUE (terminal_id),
    CONSTRAINT ck_terminal_sandboxes_status CHECK (
        status IN ('pending', 'active', 'failed', 'unknown', 'released', 'orphaned')
    )
);

CREATE INDEX idx_terminal_sandboxes_run
    ON terminal_sandboxes (run_id, status)
    WHERE run_id IS NOT NULL;
CREATE INDEX idx_terminal_sandboxes_workspace
    ON terminal_sandboxes (workspace_id, status);

COMMENT ON TABLE terminal_sandboxes IS
    'task-1726: CP projection of Runtime IsolationSession terminals; not an authorization source';
COMMENT ON COLUMN terminal_sandboxes.invocation_id IS
    'Stable MCP invocation identity; one invocation owns at most one terminal row';
COMMENT ON COLUMN terminal_sandboxes.run_id IS
    'One ChatRun owns at most one state-aware terminal sandbox, including after release';
COMMENT ON COLUMN terminal_sandboxes.agent_user_name IS
    'OS fact only; never mapped to an XH user or agent principal';
COMMENT ON COLUMN terminal_sandboxes.ephemeral_workspace_path IS
    'Shared staging directory returned by MXC provision; caller and sandbox agent user can see it';
