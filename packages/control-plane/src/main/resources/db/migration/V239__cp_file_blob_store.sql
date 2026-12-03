-- FILE-001: CP-owned immutable file content.
--
-- ChatAttachmentService still owns the storage_path implementation until FILE-002.
-- Keep that pre-cutover table in a separate namespace so the canonical `files`
-- table never has two shapes. No rows are copied, no dual-write is introduced,
-- and the legacy table is removed when FILE-002 finishes the service cutover.
ALTER TABLE files RENAME TO legacy_chat_attachment_files;

COMMENT ON TABLE legacy_chat_attachment_files IS
    'Pre-FILE-002 chat attachment storage; not part of the CP file contract';

CREATE TABLE blob_objects (
    id             UUID PRIMARY KEY,
    sha256         CHAR(64)     NOT NULL,
    size_bytes     BIGINT       NOT NULL,
    mime_type      VARCHAR(127),
    storage_backend VARCHAR(32) NOT NULL,
    storage_key    VARCHAR(512) NOT NULL,
    storage_format SMALLINT     NOT NULL DEFAULT 1,
    status         VARCHAR(16)  NOT NULL,
    verified_at    TIMESTAMPTZ,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_blob_objects_sha256 UNIQUE (sha256),
    CONSTRAINT uq_blob_objects_backend_key UNIQUE (storage_backend, storage_key),
    CONSTRAINT ck_blob_objects_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_blob_objects_size CHECK (size_bytes >= 0),
    CONSTRAINT ck_blob_objects_storage_backend CHECK (storage_backend IN ('local', 's3', 'r2')),
    CONSTRAINT ck_blob_objects_storage_key CHECK (
        storage_key <> ''
        AND storage_key !~ '(^|/)\.\.(/|$)'
        AND storage_key !~ '\\'
        AND left(storage_key, 1) <> '/'
    ),
    CONSTRAINT ck_blob_objects_storage_format CHECK (storage_format > 0),
    CONSTRAINT ck_blob_objects_status CHECK (
        status IN ('pending', 'committed', 'missing', 'quarantined', 'deleted')
    )
);

CREATE INDEX idx_blob_objects_status_created
    ON blob_objects (status, created_at);

CREATE TABLE files (
    id             UUID PRIMARY KEY,
    blob_id        UUID         NOT NULL,
    owner_user_id  UUID         NOT NULL,
    workspace_id   UUID,
    filename       VARCHAR(255) NOT NULL,
    kind           VARCHAR(32)  NOT NULL,
    status         VARCHAR(16)  NOT NULL DEFAULT 'active',
    metadata       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    deleted_at     TIMESTAMPTZ,
    CONSTRAINT fk_files_blob FOREIGN KEY (blob_id) REFERENCES blob_objects (id) ON DELETE RESTRICT,
    CONSTRAINT fk_files_owner FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_files_workspace FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE SET NULL,
    CONSTRAINT ck_files_filename CHECK (
        filename <> ''
        AND filename !~ '[/\\]'
        AND filename !~ '[\x00-\x1f]'
    ),
    CONSTRAINT ck_files_kind CHECK (
        kind IN ('chat_attachment', 'harness_attachment', 'generated')
    ),
    CONSTRAINT ck_files_status CHECK (status IN ('active', 'deleted')),
    CONSTRAINT ck_files_metadata_object CHECK (jsonb_typeof(metadata) = 'object'),
    CONSTRAINT ck_files_deleted_at CHECK (
        (status = 'active' AND deleted_at IS NULL)
        OR (status = 'deleted' AND deleted_at IS NOT NULL)
    )
);

CREATE INDEX idx_files_owner_created
    ON files (owner_user_id, created_at DESC);
CREATE INDEX idx_files_workspace_active
    ON files (workspace_id, created_at DESC)
    WHERE status = 'active';
CREATE INDEX idx_files_blob_active
    ON files (blob_id)
    WHERE status = 'active';

CREATE TABLE message_attachments (
    message_id UUID    NOT NULL,
    file_id    UUID    NOT NULL,
    position   INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_message_attachments PRIMARY KEY (message_id, file_id),
    CONSTRAINT uq_message_attachments_position UNIQUE (message_id, position),
    CONSTRAINT fk_message_attachments_message
        FOREIGN KEY (message_id) REFERENCES messages (id) ON DELETE CASCADE,
    CONSTRAINT fk_message_attachments_file
        FOREIGN KEY (file_id) REFERENCES files (id) ON DELETE CASCADE,
    CONSTRAINT ck_message_attachments_position CHECK (position >= 0)
);

CREATE INDEX idx_message_attachments_file
    ON message_attachments (file_id);

CREATE TABLE session_draft_files (
    session_id UUID    NOT NULL,
    file_id    UUID    NOT NULL,
    position   INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_session_draft_files PRIMARY KEY (session_id, file_id),
    CONSTRAINT uq_session_draft_files_position UNIQUE (session_id, position),
    CONSTRAINT fk_session_draft_files_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT fk_session_draft_files_file
        FOREIGN KEY (file_id) REFERENCES files (id) ON DELETE CASCADE,
    CONSTRAINT ck_session_draft_files_position CHECK (position >= 0)
);

CREATE INDEX idx_session_draft_files_file
    ON session_draft_files (file_id);

CREATE TABLE harness_attachment_links (
    id               UUID PRIMARY KEY,
    file_id          UUID,
    harness_event_id UUID,
    source_kind      VARCHAR(24) NOT NULL,
    source_ref       TEXT        NOT NULL,
    original_name    VARCHAR(255) NOT NULL,
    mime_type        VARCHAR(127),
    size_bytes       BIGINT      NOT NULL,
    status           VARCHAR(16) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_harness_attachment_links_file
        FOREIGN KEY (file_id) REFERENCES files (id) ON DELETE CASCADE,
    CONSTRAINT ck_harness_attachment_links_source_kind CHECK (
        source_kind IN ('inline_base64', 'file_path', 'db_blob', 'remote_url', 'other')
    ),
    CONSTRAINT ck_harness_attachment_links_status CHECK (
        status IN ('materialized', 'metadata_only', 'missing', 'rejected')
    ),
    CONSTRAINT ck_harness_attachment_links_file CHECK (
        (status = 'materialized' AND file_id IS NOT NULL)
        OR (status <> 'materialized' AND file_id IS NULL)
    ),
    CONSTRAINT ck_harness_attachment_links_size CHECK (size_bytes >= 0),
    CONSTRAINT ck_harness_attachment_links_source_ref CHECK (source_ref <> '')
);

CREATE INDEX idx_harness_attachment_links_event
    ON harness_attachment_links (harness_event_id);
CREATE INDEX idx_harness_attachment_links_file
    ON harness_attachment_links (file_id);

COMMENT ON TABLE blob_objects IS
    'Immutable physical bytes deduplicated by SHA-256; CP data plane only';
COMMENT ON TABLE files IS
    'Logical CP files; external identity is files.id, never sha256';
COMMENT ON TABLE legacy_chat_attachment_files IS
    'Pre-FILE-002 chat attachment storage; removed after binding cutover';
COMMENT ON COLUMN harness_attachment_links.harness_event_id IS
    'Logical reference until the harness_events owner starts materializing links';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
            blob_objects,
            files,
            message_attachments,
            session_draft_files,
            harness_attachment_links
        TO xihe_cp_app;
    END IF;
END
$$;
