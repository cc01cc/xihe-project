-- task-1689: per-member initial permission for newly created sessions.
--
-- This is a creation template, not a runtime ceiling. Existing sessions are deliberately not
-- backfilled: their participant rows keep the current session_permission value.
CREATE TABLE workspace_member_permission_defaults (
    id              UUID        PRIMARY KEY,
    workspace_id    UUID        NOT NULL,
    principal_kind  TEXT        NOT NULL,
    principal_id    UUID        NOT NULL,
    permission      TEXT[]      NOT NULL,
    updated_by      UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_workspace_member_permission_defaults_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT ck_workspace_member_permission_defaults_kind
        CHECK (principal_kind IN ('HUMAN', 'AGENT')),
    CONSTRAINT uq_workspace_member_permission_defaults_principal
        UNIQUE (workspace_id, principal_kind, principal_id)
);

CREATE INDEX idx_workspace_member_permission_defaults_workspace
    ON workspace_member_permission_defaults (workspace_id);

COMMENT ON TABLE workspace_member_permission_defaults IS
    'task-1689: new-session permission template; not an upper bound for existing sessions';
COMMENT ON COLUMN workspace_member_permission_defaults.permission IS
    'Compact JSON permission atoms; [] explicitly means no initial permission';
