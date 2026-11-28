CREATE TABLE session_allowed_config (
    session_id UUID NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    key TEXT NOT NULL,
    constraint_json JSONB NOT NULL,
    source_layer TEXT NOT NULL,
    snapshot_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (session_id, key),
    CHECK (jsonb_typeof(constraint_json) = 'object')
);
