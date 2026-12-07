-- task-2088 / D-2023: four-axis working-root model.
--
-- The browser product has not shipped, so this migration does not preserve historical Session
-- working-root semantics. It does preserve one durable fact: every direct-attach Workspace ends
-- with at least one declared root and a default root that points at it. Three pre-V286 sources are
-- normalized here: V103 primary rows, roots[] creation rows, and legacy hostPath Workspaces that
-- never wrote a root row.

ALTER TABLE workspaces
    ADD COLUMN default_working_root_id UUID;

ALTER TABLE sessions
    ADD COLUMN working_root_id UUID;

ALTER TABLE chat_runs
    ADD COLUMN working_root_id UUID,
    ADD COLUMN working_root_host_path TEXT,
    ADD COLUMN working_root_source VARCHAR(24),
    ADD COLUMN working_root_resolved_at TIMESTAMPTZ;

-- Canonicalize every existing declared-root path. A relative root is resolved against the
-- Workspace host path once, then stored absolute. The root id is never rewritten: a historical
-- id equal to the workspace id stays a plain identity, not a primary-root invariant.
UPDATE workspace_roots r
SET host_path = CASE
        WHEN left(r.host_path, 1) = '/'
          OR (length(r.host_path) >= 3
              AND substr(r.host_path, 2, 1) = ':'
              AND substr(r.host_path, 3, 1) IN ('/', chr(92)))
        THEN COALESCE(NULLIF(rtrim(lower(replace(r.host_path, chr(92), '/')), '/'), ''), '/')
        ELSE COALESCE(NULLIF(rtrim(lower(regexp_replace(
                 concat(w.host_path, '/', r.host_path), '/+', '/', 'g')), '/'), ''), '/')
    END
FROM workspaces w
WHERE r.workspace_id = w.id
  AND r.host_path IS NOT NULL
  AND btrim(r.host_path) <> ''
  AND w.host_path IS NOT NULL
  AND btrim(w.host_path) <> '';

-- Legacy hostPath creation wrote no root row at all. Materialize one independent UUID root; its
-- position is appended so it never collides with an additional root that already occupies 0.
INSERT INTO workspace_roots
    (id, workspace_id, position, alias, host_path, access, created_by, created_at)
SELECT gen_random_uuid(),
       w.id,
       COALESCE((SELECT max(r.position) + 1 FROM workspace_roots r
                 WHERE r.workspace_id = w.id AND r.deleted_at IS NULL), 0),
       NULL,
       COALESCE(NULLIF(rtrim(lower(replace(w.host_path, chr(92), '/')), '/'), ''), '/'),
       COALESCE(w.access, 'write'),
       'system:migration',
       now()
FROM workspaces w
WHERE w.storage_mode = 'direct_attach'
  AND w.deleted_at IS NULL
  AND w.host_path IS NOT NULL
  AND btrim(w.host_path) <> ''
  AND NOT EXISTS (
      SELECT 1
      FROM workspace_roots r
      WHERE r.workspace_id = w.id
        AND r.deleted_at IS NULL
        AND COALESCE(NULLIF(rtrim(lower(replace(r.host_path, chr(92), '/')), '/'), ''), '/')
            = COALESCE(NULLIF(rtrim(lower(replace(w.host_path, chr(92), '/')), '/'), ''), '/'));

-- Pick the default root by path first. Only when no active root matches the historical host path
-- does this one-time migration choose the lowest position and record that choice as a migration
-- fact; runtime code never performs that fallback.
UPDATE workspaces w
SET default_working_root_id = r.id,
    host_path = r.host_path,
    access = r.access
FROM workspace_roots r
WHERE r.id = (
        SELECT r2.id
        FROM workspace_roots r2
        WHERE r2.workspace_id = w.id
          AND r2.deleted_at IS NULL
        ORDER BY CASE
                     WHEN COALESCE(NULLIF(rtrim(lower(replace(r2.host_path, chr(92), '/')), '/'), ''), '/')
                          = COALESCE(NULLIF(rtrim(lower(replace(w.host_path, chr(92), '/')), '/'), ''), '/')
                     THEN 0 ELSE 1
                 END,
                 r2.position,
                 r2.id
        LIMIT 1)
  AND w.storage_mode = 'direct_attach'
  AND w.deleted_at IS NULL;

ALTER TABLE workspace_roots
    ADD CONSTRAINT uq_workspace_roots_id_workspace UNIQUE (id, workspace_id);

ALTER TABLE workspaces
    ADD CONSTRAINT fk_workspaces_default_working_root
        FOREIGN KEY (default_working_root_id, id)
        REFERENCES workspace_roots (id, workspace_id);

ALTER TABLE sessions
    ADD CONSTRAINT fk_sessions_working_root
        FOREIGN KEY (working_root_id) REFERENCES workspace_roots (id);

ALTER TABLE chat_runs
    ADD CONSTRAINT fk_chat_runs_working_root
        FOREIGN KEY (working_root_id) REFERENCES workspace_roots (id);

ALTER TABLE chat_runs
    ADD CONSTRAINT ck_chat_runs_working_root_source
        CHECK (working_root_source IS NULL
               OR working_root_source IN ('workspace_default', 'session_override', 'continuation'));

ALTER TABLE chat_runs
    ADD CONSTRAINT ck_chat_runs_working_root_snapshot
        CHECK ((working_root_id IS NULL
                AND working_root_host_path IS NULL
                AND working_root_source IS NULL
                AND working_root_resolved_at IS NULL)
            OR (working_root_id IS NOT NULL
                AND working_root_host_path IS NOT NULL
                AND working_root_source IS NOT NULL
                AND working_root_resolved_at IS NOT NULL));

CREATE INDEX idx_workspaces_default_working_root
    ON workspaces (default_working_root_id)
    WHERE default_working_root_id IS NOT NULL;

CREATE INDEX idx_sessions_workspace_working_root
    ON sessions (workspace_id, working_root_id)
    WHERE working_root_id IS NOT NULL;

CREATE INDEX idx_chat_runs_workspace_working_root_status
    ON chat_runs (workspace_id, working_root_id, status)
    WHERE working_root_id IS NOT NULL;

COMMENT ON COLUMN workspaces.default_working_root_id IS
    'task-2088 Workspace default working root; must reference an active declared root of this workspace.';

COMMENT ON COLUMN sessions.working_root_id IS
    'task-2088 optional Session working-root override; NULL inherits the Workspace default at Run admission.';

COMMENT ON COLUMN chat_runs.working_root_id IS
    'task-2088 working root frozen at Run admission; continuation copies the parent value.';

COMMENT ON COLUMN chat_runs.working_root_host_path IS
    'task-2088 CP-private audit snapshot of the frozen working root path; never model wire.';

COMMENT ON COLUMN chat_runs.working_root_source IS
    'task-2088 workspace_default | session_override | continuation.';
