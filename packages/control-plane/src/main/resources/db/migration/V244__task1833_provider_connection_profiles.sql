-- task-1833: persist the provider endpoint/capability/header profile without
-- duplicating provider_connections.model_discovery, which remains the single
-- source for model-discovery intent.

ALTER TABLE provider_connections
    DROP CONSTRAINT IF EXISTS ck_provider_connection_discovery;

ALTER TABLE provider_connections
    ADD CONSTRAINT ck_provider_connection_discovery
    CHECK (model_discovery IN ('auto', 'remote-models', 'curated', 'manual'));

CREATE TABLE provider_connection_profiles (
    connection_id    UUID PRIMARY KEY,
    profile_version  SMALLINT    NOT NULL DEFAULT 1,
    profile_json     JSONB       NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_provider_connection_profiles_connection
        FOREIGN KEY (connection_id) REFERENCES provider_connections (id) ON DELETE CASCADE,
    CONSTRAINT ck_provider_connection_profiles_version
        CHECK (profile_version = 1),
    CONSTRAINT ck_provider_connection_profiles_json
        CHECK (jsonb_typeof(profile_json) = 'object')
);

COMMENT ON TABLE provider_connection_profiles IS
    'task-1833 provider profile: endpoint grants, capability snapshot/evidence and non-sensitive transport headers.';
COMMENT ON COLUMN provider_connection_profiles.profile_json IS
    'schemaVersion=1 profile document; model discovery remains provider_connections.model_discovery.';

-- Legacy rows are marked explicitly. The first verified update rewrites the
-- marker from the current connection, catalog and outbound policy.
INSERT INTO provider_connection_profiles (connection_id, profile_version, profile_json)
SELECT id,
       1,
       '{
          "schemaVersion": 1,
          "endpoint": {"mode": "legacy", "allowlist": []},
          "capability": {
            "profile": "catalog",
            "chat": false,
            "streaming": false,
            "tools": false,
            "vision": false,
            "embedding": false,
            "evidence": "V244_LEGACY",
            "overrides": {}
          },
          "transportHeaders": {}
        }'::jsonb
  FROM provider_connections
ON CONFLICT (connection_id) DO NOTHING;
