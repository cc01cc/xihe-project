-- task-1857: tool descriptors and their three-layer configuration values.
--
-- The descriptor is the schema-driven contract for one tool. It deliberately does not duplicate
-- tool_faces (classification/approval shape); this table only owns display metadata, configurable
-- parameter JSON Schema, defaults, hard bounds, levels and the capability atom.
--
-- tool_settings is keyed by (tool_id, layer, scope_id):
--   instance  = '-'
--   workspace = workspace UUID
--   session   = session UUID
-- Workspace rows may carry narrower bounds; session rows carry values only.

CREATE TABLE tool_descriptors (
    id                  TEXT        PRIMARY KEY,
    display_name        TEXT        NOT NULL,
    description         TEXT        NOT NULL,
    source              TEXT        NOT NULL,
    parameter_schema    JSONB       NOT NULL,
    instance_defaults   JSONB       NOT NULL,
    hard_bounds         JSONB       NOT NULL,
    configurable_levels TEXT        NOT NULL,
    capability_atom     TEXT        NOT NULL,
    enabled             BOOLEAN     NOT NULL DEFAULT TRUE,
    revision            BIGINT      NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_tool_descriptors_source
        CHECK (source IN ('RUNTIME', 'MCP')),
    CONSTRAINT ck_tool_descriptors_schema
        CHECK (jsonb_typeof(parameter_schema) = 'object'),
    CONSTRAINT ck_tool_descriptors_defaults
        CHECK (jsonb_typeof(instance_defaults) = 'object'),
    CONSTRAINT ck_tool_descriptors_bounds
        CHECK (jsonb_typeof(hard_bounds) = 'object'),
    CONSTRAINT ck_tool_descriptors_levels
        CHECK (configurable_levels IN ('', 'instance', 'workspace', 'session',
               'instance,workspace', 'instance,session',
               'instance,workspace,session')),
    CONSTRAINT ck_tool_descriptors_atom
        CHECK (length(capability_atom) > 0)
);

CREATE TABLE tool_settings (
    tool_id     TEXT        NOT NULL,
    layer       TEXT        NOT NULL,
    scope_id    TEXT        NOT NULL,
    values_json JSONB       NOT NULL,
    bounds_json JSONB       NOT NULL DEFAULT '{}'::jsonb,
    revision    BIGINT      NOT NULL DEFAULT 1,
    updated_by  TEXT        NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tool_id, layer, scope_id),
    CONSTRAINT fk_tool_settings_descriptor
        FOREIGN KEY (tool_id) REFERENCES tool_descriptors (id) ON DELETE CASCADE,
    CONSTRAINT ck_tool_settings_layer
        CHECK (layer IN ('instance', 'workspace', 'session')),
    CONSTRAINT ck_tool_settings_scope
        CHECK ((layer = 'instance' AND scope_id = '-')
            OR (layer = 'workspace' AND scope_id <> '-')
            OR (layer = 'session' AND scope_id <> '-')),
    CONSTRAINT ck_tool_settings_values
        CHECK (jsonb_typeof(values_json) = 'object'),
    CONSTRAINT ck_tool_settings_bounds
        CHECK (jsonb_typeof(bounds_json) = 'object')
);

CREATE INDEX ix_tool_settings_scope
    ON tool_settings (layer, scope_id);

COMMENT ON TABLE tool_descriptors IS
    'task-1857 tool descriptor: parameter schema, instance defaults, hard bounds, levels and capability atom.';
COMMENT ON TABLE tool_settings IS
    'task-1857 three-layer tool settings; workspace bounds may only narrow instance hard bounds.';
