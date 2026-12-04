-- task-1884: versioned harness ingress and detection metadata.
--
-- External history stays outside XH native sessions/messages/runs/tasks.
-- This migration adds the XH-owned access layer only: source detection
-- columns plus durable import jobs/items. Normalized projection domains are
-- created by later versioned slices (task-1885/1886).

ALTER TABLE harness_sources
    ADD COLUMN IF NOT EXISTS format_family VARCHAR(64),
    ADD COLUMN IF NOT EXISTS detected_format_version INTEGER,
    ADD COLUMN IF NOT EXISTS adapter_version VARCHAR(64),
    ADD COLUMN IF NOT EXISTS detection_confidence VARCHAR(16),
    ADD COLUMN IF NOT EXISTS detection_evidence TEXT,
    ADD COLUMN IF NOT EXISTS capabilities JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS last_detected_at TIMESTAMPTZ;

ALTER TABLE harness_sources
    ADD CONSTRAINT ck_harness_sources_detection_confidence
        CHECK (detection_confidence IS NULL
            OR detection_confidence IN ('high', 'low', 'unverified')),
    ADD CONSTRAINT ck_harness_sources_format_version
        CHECK (detected_format_version IS NULL OR detected_format_version > 0);

ALTER TABLE harness_sessions
    ADD COLUMN IF NOT EXISTS source_format_version INTEGER,
    ADD COLUMN IF NOT EXISTS adapter_version VARCHAR(64),
    ADD COLUMN IF NOT EXISTS normalized_schema_version VARCHAR(64),
    ADD COLUMN IF NOT EXISTS completeness VARCHAR(16) NOT NULL DEFAULT 'full',
    ADD COLUMN IF NOT EXISTS projection_domain VARCHAR(128);

ALTER TABLE harness_sessions
    ADD CONSTRAINT ck_harness_sessions_completeness
        CHECK (completeness IN ('full', 'partial', 'metadata_only')),
    ADD CONSTRAINT ck_harness_sessions_source_format_version
        CHECK (source_format_version IS NULL OR source_format_version > 0);

CREATE TABLE harness_imports (
    id                        UUID PRIMARY KEY,
    workspace_id              UUID         NOT NULL,
    source_kind               VARCHAR(32)  NOT NULL,
    source_id                 TEXT         NOT NULL,
    owner_user_id             UUID         NOT NULL,
    status                    VARCHAR(32)  NOT NULL,
    dry_run                   BOOLEAN      NOT NULL DEFAULT FALSE,
    format_family             VARCHAR(64),
    format_version            INTEGER,
    adapter_version           VARCHAR(64),
    normalized_schema_version VARCHAR(64),
    projection_domain         VARCHAR(128),
    listed_count              INTEGER      NOT NULL DEFAULT 0,
    imported_count            INTEGER      NOT NULL DEFAULT 0,
    skipped_count             INTEGER      NOT NULL DEFAULT 0,
    failed_count              INTEGER      NOT NULL DEFAULT 0,
    error_code                VARCHAR(64),
    started_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at               TIMESTAMPTZ,
    CONSTRAINT fk_harness_imports_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_imports_owner
        FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_imports_scope_id UNIQUE (workspace_id, id),
    CONSTRAINT ck_harness_imports_source_kind CHECK (source_kind <> ''),
    CONSTRAINT ck_harness_imports_source_id CHECK (source_id <> ''),
    CONSTRAINT ck_harness_imports_status
        CHECK (status IN ('running', 'completed', 'completed_with_failures', 'failed')),
    CONSTRAINT ck_harness_imports_counts
        CHECK (listed_count >= 0 AND imported_count >= 0
            AND skipped_count >= 0 AND failed_count >= 0),
    CONSTRAINT ck_harness_imports_format_version
        CHECK (format_version IS NULL OR format_version > 0)
);

CREATE INDEX idx_harness_imports_workspace_started
    ON harness_imports (workspace_id, started_at DESC);

CREATE INDEX idx_harness_imports_workspace_status
    ON harness_imports (workspace_id, status, started_at DESC);

CREATE TABLE harness_import_items (
    id                        UUID PRIMARY KEY,
    workspace_id              UUID         NOT NULL,
    import_id                 UUID         NOT NULL,
    source_session_id         TEXT         NOT NULL,
    status                    VARCHAR(32)  NOT NULL,
    cursor                    TEXT,
    completeness              VARCHAR(16),
    format_family             VARCHAR(64),
    format_version            INTEGER,
    adapter_version           VARCHAR(64),
    normalized_schema_version VARCHAR(64),
    projection_domain         VARCHAR(128),
    detection_confidence      VARCHAR(16),
    detection_evidence        TEXT,
    event_count               INTEGER      NOT NULL DEFAULT 0,
    chunk_count               INTEGER      NOT NULL DEFAULT 0,
    attachment_count          INTEGER      NOT NULL DEFAULT 0,
    retry_count               INTEGER      NOT NULL DEFAULT 0,
    error_code                VARCHAR(64),
    error_detail              TEXT,
    started_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at               TIMESTAMPTZ,
    CONSTRAINT fk_harness_import_items_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_import_items_import
        FOREIGN KEY (workspace_id, import_id)
        REFERENCES harness_imports (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_import_items_key
        UNIQUE (workspace_id, import_id, source_session_id),
    CONSTRAINT ck_harness_import_items_source_session CHECK (source_session_id <> ''),
    CONSTRAINT ck_harness_import_items_status
        CHECK (status IN ('imported', 'skipped', 'metadata_only', 'failed',
            'would_import', 'would_skip')),
    CONSTRAINT ck_harness_import_items_completeness
        CHECK (completeness IS NULL
            OR completeness IN ('full', 'partial', 'metadata_only')),
    CONSTRAINT ck_harness_import_items_detection
        CHECK (detection_confidence IS NULL
            OR detection_confidence IN ('high', 'low', 'unverified')),
    CONSTRAINT ck_harness_import_items_counts
        CHECK (event_count >= 0 AND chunk_count >= 0 AND attachment_count >= 0
            AND retry_count >= 0),
    CONSTRAINT ck_harness_import_items_format_version
        CHECK (format_version IS NULL OR format_version > 0)
);

CREATE INDEX idx_harness_import_items_import_status
    ON harness_import_items (workspace_id, import_id, status);

CREATE INDEX idx_harness_import_items_workspace_session
    ON harness_import_items (workspace_id, source_session_id, started_at DESC);

ALTER TABLE harness_imports ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_imports FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_import_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_import_items FORCE ROW LEVEL SECURITY;

CREATE POLICY harness_imports_workspace_isolation
    ON harness_imports
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_import_items_workspace_isolation
    ON harness_import_items
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
            harness_imports,
            harness_import_items
        TO xihe_cp_app;
    END IF;
END
$$;

COMMENT ON TABLE harness_imports IS
    'task-1884: XH-owned harness import job; not a normalized projection';
COMMENT ON TABLE harness_import_items IS
    'task-1884: per-session detection and outcome; no message bodies';
COMMENT ON COLUMN harness_sources.format_family IS
    'task-1884: detected source storage family, for example dsh.session';
COMMENT ON COLUMN harness_sessions.completeness IS
    'task-1884: full, partial or metadata_only projection completeness';
