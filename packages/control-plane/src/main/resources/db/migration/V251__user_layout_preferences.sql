-- task-1867: user layout preferences are their own resource, not generic config keys.
--
-- Only durable user preferences live here. Open tabs, active tabs, and other per-browser
-- view state stay in the browser's sessionStorage (task-1868), never in this table.
--
-- task-1859 removed the old generic config layout keys from the write path. This migration
-- deletes any rows left by development databases and removes the declaration itself.

DELETE FROM config_audit
 WHERE config_id IN (
     SELECT id
       FROM config
      WHERE domain = 'user-preference'
        AND (config_key = 'layout.global' OR config_key LIKE 'layout.ws.%')
 );

DELETE FROM config
 WHERE domain = 'user-preference'
   AND (config_key = 'layout.global' OR config_key LIKE 'layout.ws.%');

DELETE FROM config_locks
 WHERE domain = 'user-preference'
   AND (config_key = 'layout.global' OR config_key LIKE 'layout.ws.%');

DELETE FROM config_keys
 WHERE "key" = 'user-preference.layout.global';

CREATE TABLE user_layout_preferences (
    id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id                UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    scope_kind             VARCHAR(16) NOT NULL,
    workspace_id           UUID REFERENCES workspaces (id) ON DELETE CASCADE,
    nav_width              INTEGER,
    tree_width             INTEGER,
    dock_width             INTEGER,
    org_tree_width         INTEGER,
    session_order          JSONB NOT NULL DEFAULT '[]'::jsonb,
    pinned_panel_views     JSONB NOT NULL DEFAULT '[]'::jsonb,
    main_floor_hint_shown  BOOLEAN NOT NULL DEFAULT FALSE,
    schema_version         INTEGER NOT NULL DEFAULT 1,
    revision               BIGINT NOT NULL DEFAULT 1,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_user_layout_scope CHECK (
        (scope_kind = 'global' AND workspace_id IS NULL)
        OR (scope_kind = 'workspace' AND workspace_id IS NOT NULL)
    ),
    CONSTRAINT ck_user_layout_widths CHECK (
        (nav_width IS NULL OR nav_width >= 0)
        AND (tree_width IS NULL OR tree_width >= 0)
        AND (dock_width IS NULL OR dock_width >= 0)
        AND (org_tree_width IS NULL OR org_tree_width >= 0)
    ),
    CONSTRAINT ck_user_layout_schema_version CHECK (schema_version >= 1)
);

CREATE UNIQUE INDEX uq_user_layout_global
    ON user_layout_preferences (user_id)
 WHERE scope_kind = 'global';

CREATE UNIQUE INDEX uq_user_layout_workspace
    ON user_layout_preferences (user_id, workspace_id)
 WHERE scope_kind = 'workspace';

CREATE INDEX idx_user_layout_workspace
    ON user_layout_preferences (workspace_id)
 WHERE scope_kind = 'workspace';

COMMENT ON TABLE user_layout_preferences IS
    'task-1867: durable per-user layout preferences; per-tab view state is browser sessionStorage';
COMMENT ON COLUMN user_layout_preferences.scope_kind IS
    'global or workspace; workspace_id is null for global and required for workspace';
COMMENT ON COLUMN user_layout_preferences.revision IS
    'optimistic concurrency token; PATCH must submit the revision it read';
