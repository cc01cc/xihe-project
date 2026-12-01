-- task-1723 (D-1982): MXC dual isolation and the root + access axis.
--
-- sessions.isolation_mode selects the per-call root set: `workspace` keeps today's whole-workspace
-- grant (write), `scoped` narrows each run to the roots it actually needs. The DEFAULT `workspace`
-- preserves current behaviour for every existing row.
--
-- workspaces.host_path is the primary root; workspace_roots is the additional-root table. The
-- primary root has no row in workspace_roots (its id IS the workspace id), so its access lives on
-- workspaces. `access` is only the read/write axis; delete/exec are NOT separate values.
--
-- Reversible: DROP COLUMN sessions.isolation_mode, DROP COLUMN workspaces.access,
-- DROP COLUMN workspace_roots.access (and the three CHECK constraints they carry).

ALTER TABLE sessions
    ADD COLUMN isolation_mode TEXT NOT NULL DEFAULT 'workspace',
    ADD CONSTRAINT ck_sessions_isolation_mode
        CHECK (isolation_mode IN ('scoped', 'workspace'));

ALTER TABLE workspaces
    ADD COLUMN access TEXT NOT NULL DEFAULT 'write',
    ADD CONSTRAINT ck_workspaces_root_access
        CHECK (access IN ('read', 'write'));

ALTER TABLE workspace_roots
    ADD COLUMN access TEXT NOT NULL DEFAULT 'write',
    ADD CONSTRAINT ck_workspace_roots_access
        CHECK (access IN ('read', 'write'));

COMMENT ON COLUMN sessions.isolation_mode IS
    'D-1982: scoped = per-run minimal root set; workspace = whole workspace at write. Only affects the next run.';
COMMENT ON COLUMN workspaces.access IS
    'D-1982: access of the primary root (workspaces.host_path). read|write; no delete/exec axis.';
COMMENT ON COLUMN workspace_roots.access IS
    'D-1982: access of one additional root. read|write; no delete/exec axis.';
