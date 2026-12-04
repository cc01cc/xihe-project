-- task-1886: session-level raw zstd snapshots for replay.
--
-- Raw bytes live in CP files/blob_objects. PostgreSQL stores metadata,
-- per-frame hashes and the CP file reference only, never the snapshot bytes.

CREATE TABLE harness_raw_snapshots (
    id                     UUID PRIMARY KEY,
    workspace_id           UUID         NOT NULL,
    source_id              UUID         NOT NULL,
    source_session_id      TEXT         NOT NULL,
    harness_kind           VARCHAR(32)  NOT NULL,
    format_family          VARCHAR(64)  NOT NULL,
    format_version         INTEGER      NOT NULL,
    adapter_version        VARCHAR(64)  NOT NULL,
    compression            VARCHAR(32)  NOT NULL,
    byte_size              BIGINT       NOT NULL,
    byte_hash              VARCHAR(128) NOT NULL,
    frame_count            INTEGER      NOT NULL,
    session_header_json    TEXT         NOT NULL,
    storage_file_id        UUID,
    projection_hash        VARCHAR(128),
    event_count            INTEGER      NOT NULL DEFAULT 0,
    edge_count             INTEGER      NOT NULL DEFAULT 0,
    task_count             INTEGER      NOT NULL DEFAULT 0,
    todo_count             INTEGER      NOT NULL DEFAULT 0,
    subagent_count         INTEGER      NOT NULL DEFAULT 0,
    status                 VARCHAR(16)  NOT NULL DEFAULT 'current',
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    last_replayed_at       TIMESTAMPTZ,
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_raw_snapshots_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_raw_snapshots_source
        FOREIGN KEY (workspace_id, source_id)
        REFERENCES harness_sources (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_raw_snapshots_file
        FOREIGN KEY (storage_file_id) REFERENCES files (id) ON DELETE SET NULL,
    CONSTRAINT uq_raw_snapshots_session
        UNIQUE (workspace_id, source_session_id),
    CONSTRAINT uq_raw_snapshots_scope_id
        UNIQUE (workspace_id, id),
    CONSTRAINT ck_raw_snapshots_size CHECK (byte_size > 0),
    CONSTRAINT ck_raw_snapshots_hash CHECK (byte_hash <> ''),
    CONSTRAINT ck_raw_snapshots_frames CHECK (frame_count > 0),
    CONSTRAINT ck_raw_snapshots_version CHECK (format_version > 0),
    CONSTRAINT ck_raw_snapshots_counts
        CHECK (event_count >= 0 AND edge_count >= 0 AND task_count >= 0
            AND todo_count >= 0 AND subagent_count >= 0),
    CONSTRAINT ck_raw_snapshots_status
        CHECK (status IN ('current', 'stale', 'missing'))
);

CREATE INDEX idx_raw_snapshots_workspace_created
    ON harness_raw_snapshots (workspace_id, created_at DESC);

CREATE TABLE harness_raw_frames (
    id                 UUID PRIMARY KEY,
    workspace_id       UUID         NOT NULL,
    snapshot_id        UUID         NOT NULL,
    frame_no           INTEGER      NOT NULL,
    byte_offset        BIGINT       NOT NULL,
    compressed_size    INTEGER      NOT NULL,
    compressed_hash    VARCHAR(128) NOT NULL,
    uncompressed_size  INTEGER      NOT NULL,
    record_count       INTEGER      NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_raw_frames_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_raw_frames_snapshot
        FOREIGN KEY (workspace_id, snapshot_id)
        REFERENCES harness_raw_snapshots (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_raw_frames_key
        UNIQUE (workspace_id, snapshot_id, frame_no),
    CONSTRAINT ck_raw_frames_no CHECK (frame_no > 0),
    CONSTRAINT ck_raw_frames_offset CHECK (byte_offset >= 0),
    CONSTRAINT ck_raw_frames_sizes CHECK (compressed_size > 0 AND uncompressed_size >= 0),
    CONSTRAINT ck_raw_frames_records CHECK (record_count >= 0),
    CONSTRAINT ck_raw_frames_hash CHECK (compressed_hash <> '')
);

CREATE INDEX idx_raw_frames_snapshot
    ON harness_raw_frames (workspace_id, snapshot_id, frame_no);

ALTER TABLE harness_raw_snapshots ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_raw_snapshots FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_raw_frames ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_raw_frames FORCE ROW LEVEL SECURITY;

CREATE POLICY harness_raw_snapshots_workspace_isolation
    ON harness_raw_snapshots
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_raw_frames_workspace_isolation
    ON harness_raw_frames
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
            harness_raw_snapshots,
            harness_raw_frames
        TO xihe_cp_app;
    END IF;
END
$$;

COMMENT ON TABLE harness_raw_snapshots IS
    'task-1886: original zstd session bytes in CP BlobStore; metadata only';
COMMENT ON TABLE harness_raw_frames IS
    'task-1886: compressed frame ranges and hashes for replay';
