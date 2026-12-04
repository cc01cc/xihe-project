-- task-1859: layered effective bounds, session-surface declaration and session desired values.
--
-- The declaration table keeps the global type/constraint. This migration adds two facts to it:
--   session_surface     = the key participates in the Session configuration document;
--   session_overridable = a Session may store its own desired value for the key.
--
-- Layer bounds only narrow the declared constraint. Values still live in config; desired Session
-- values live in session_config_overrides; the final effective value stays in
-- sessions.config_snapshot.

ALTER TABLE config_keys
    ADD COLUMN session_surface BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN session_overridable BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE config_keys
   SET session_surface = TRUE
 WHERE split_part("key", '.', 1) NOT IN
       ('logging', 'pricing', 'multiuser-policy', 'user-preference', 'embedding', 'agent-profile');

UPDATE config_keys
   SET session_overridable = TRUE
 WHERE session_surface
   AND NOT (layers <@ ARRAY['instance']::text[]);

COMMENT ON COLUMN config_keys.session_surface IS
    'task-1859: run-relevant key included in sessions.config_snapshot';
COMMENT ON COLUMN config_keys.session_overridable IS
    'task-1859: a Session may keep a desired value; instance-only guardrails stay read-only';

CREATE TABLE config_layer_bounds (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    layer        VARCHAR(24)  NOT NULL,
    scope_id     TEXT         NOT NULL DEFAULT '-',
    config_key   VARCHAR(200) NOT NULL,
    min_value    NUMERIC,
    max_value    NUMERIC,
    enum_values  TEXT[],
    allowlist    TEXT[],
    pattern      TEXT,
    mode         VARCHAR(16)  NOT NULL DEFAULT 'reject',
    revision     BIGINT       NOT NULL DEFAULT 1,
    updated_by   VARCHAR(64),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_config_layer_bounds_key
        FOREIGN KEY (config_key) REFERENCES config_keys ("key") ON DELETE CASCADE,
    CONSTRAINT ck_config_layer_bounds_layer
        CHECK (layer IN ('instance', 'user', 'workspace-default', 'workspace')),
    CONSTRAINT ck_config_layer_bounds_mode
        CHECK (mode IN ('reject', 'clamp')),
    CONSTRAINT ck_config_layer_bounds_range
        CHECK (min_value IS NULL OR max_value IS NULL OR min_value <= max_value),
    CONSTRAINT uq_config_layer_bounds_scope
        UNIQUE (layer, scope_id, config_key)
);

CREATE INDEX idx_config_layer_bounds_lookup
    ON config_layer_bounds (config_key, layer, scope_id);

COMMENT ON TABLE config_layer_bounds IS
    'task-1859: per-layer narrowing bounds; effective = declaration constraint AND all applicable layer bounds';
COMMENT ON COLUMN config_layer_bounds.scope_id IS
    'instance/workspace-default use ''-'', user uses the user id, workspace uses the workspace id';

CREATE TABLE session_config_overrides (
    session_id  UUID         NOT NULL,
    config_key  VARCHAR(200) NOT NULL,
    value       TEXT,
    revision    BIGINT       NOT NULL DEFAULT 1,
    updated_by  VARCHAR(64),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (session_id, config_key),
    CONSTRAINT fk_session_config_overrides_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT fk_session_config_overrides_key
        FOREIGN KEY (config_key) REFERENCES config_keys ("key") ON DELETE CASCADE
);

COMMENT ON TABLE session_config_overrides IS
    'task-1859: Session desired values; sessions.config_snapshot stores the clamped effective values';
