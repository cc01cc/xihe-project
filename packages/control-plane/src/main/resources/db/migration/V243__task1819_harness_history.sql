-- task-1819: CP-owned external harness history.
--
-- Imported history is not an XH session. It is source-scoped, private by
-- default, and isolated by workspace. Bytes remain in files/blob_objects;
-- this schema only stores references and text projections.

CREATE TABLE harness_sources (
    id              UUID PRIMARY KEY,
    workspace_id    UUID         NOT NULL,
    source_kind     VARCHAR(32)  NOT NULL,
    source_id       TEXT         NOT NULL,
    label           VARCHAR(255) NOT NULL,
    owner_user_id   UUID         NOT NULL,
    visibility      VARCHAR(16)  NOT NULL DEFAULT 'private',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    last_import_at  TIMESTAMPTZ,
    CONSTRAINT fk_harness_sources_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_sources_owner
        FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_sources_scope_id UNIQUE (workspace_id, id),
    CONSTRAINT uq_harness_sources_key UNIQUE (workspace_id, source_kind, source_id),
    CONSTRAINT ck_harness_sources_kind CHECK (source_kind <> ''),
    CONSTRAINT ck_harness_sources_id CHECK (source_id <> ''),
    CONSTRAINT ck_harness_sources_label CHECK (label <> ''),
    CONSTRAINT ck_harness_sources_visibility
        CHECK (visibility IN ('private', 'workspace_shared'))
);

CREATE INDEX idx_harness_sources_workspace_import
    ON harness_sources (workspace_id, last_import_at DESC);

CREATE TABLE harness_sessions (
    id                 UUID PRIMARY KEY,
    workspace_id       UUID         NOT NULL,
    source_id          UUID         NOT NULL,
    source_session_id  TEXT         NOT NULL,
    title              TEXT,
    cwd_label          TEXT,
    started_at         TIMESTAMPTZ,
    ended_at           TIMESTAMPTZ,
    source_hash        VARCHAR(128) NOT NULL,
    cursor             TEXT,
    owner_user_id      UUID         NOT NULL,
    visibility         VARCHAR(16)  NOT NULL DEFAULT 'private',
    last_imported_at   TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_harness_sessions_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_sessions_source
        FOREIGN KEY (workspace_id, source_id)
        REFERENCES harness_sources (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_sessions_owner
        FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_sessions_scope_id UNIQUE (workspace_id, id),
    CONSTRAINT uq_harness_sessions_key
        UNIQUE (workspace_id, source_id, source_session_id),
    CONSTRAINT ck_harness_sessions_source_hash CHECK (source_hash <> ''),
    CONSTRAINT ck_harness_sessions_visibility
        CHECK (visibility IN ('private', 'workspace_shared'))
);

CREATE INDEX idx_harness_sessions_workspace_import
    ON harness_sessions (workspace_id, last_imported_at DESC);

CREATE TABLE harness_events (
    id               UUID PRIMARY KEY,
    workspace_id     UUID         NOT NULL,
    session_id       UUID         NOT NULL,
    source_event_id  TEXT         NOT NULL,
    sequence         BIGINT       NOT NULL,
    role             VARCHAR(32),
    event_type       VARCHAR(64),
    content_text     TEXT         NOT NULL DEFAULT '',
    tool_name        VARCHAR(128),
    occurred_at      TIMESTAMPTZ,
    content_hash     VARCHAR(128) NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_harness_events_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_events_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_events_scope_id UNIQUE (workspace_id, id),
    CONSTRAINT uq_harness_events_key
        UNIQUE (workspace_id, session_id, source_event_id),
    CONSTRAINT ck_harness_events_source_event_id CHECK (source_event_id <> ''),
    CONSTRAINT ck_harness_events_sequence CHECK (sequence >= 0),
    CONSTRAINT ck_harness_events_content_hash CHECK (content_hash <> '')
);

CREATE INDEX idx_harness_events_session_sequence
    ON harness_events (workspace_id, session_id, sequence);

CREATE TABLE harness_event_chunks (
    id            UUID PRIMARY KEY,
    workspace_id  UUID        NOT NULL,
    event_id      UUID        NOT NULL,
    chunk_no      INTEGER     NOT NULL,
    chunk_text    TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_harness_event_chunks_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_harness_event_chunks_event
        FOREIGN KEY (workspace_id, event_id)
        REFERENCES harness_events (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_harness_event_chunks_key
        UNIQUE (workspace_id, event_id, chunk_no),
    CONSTRAINT ck_harness_event_chunks_no CHECK (chunk_no >= 0),
    CONSTRAINT ck_harness_event_chunks_text CHECK (chunk_text <> '')
);

CREATE INDEX idx_harness_event_chunks_search
    ON harness_event_chunks
    USING gin (to_tsvector('simple', chunk_text));

ALTER TABLE harness_attachment_links
    ADD COLUMN workspace_id UUID;

-- V239 created this table before a harness event parent existed. Rows without
-- a current event parent are unusable legacy metadata and cannot be attached
-- to the new workspace/event scoped contract.
DELETE FROM harness_attachment_links AS link
WHERE link.harness_event_id IS NULL
   OR NOT EXISTS (
       SELECT 1
       FROM harness_events AS event
       WHERE event.id = link.harness_event_id
   );

UPDATE harness_attachment_links AS link
SET workspace_id = event.workspace_id
FROM harness_events AS event
WHERE link.harness_event_id = event.id;

ALTER TABLE harness_attachment_links
    ALTER COLUMN workspace_id SET NOT NULL,
    ALTER COLUMN harness_event_id SET NOT NULL;

ALTER TABLE harness_attachment_links
    ADD CONSTRAINT fk_harness_attachment_links_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    ADD CONSTRAINT fk_harness_attachment_links_event
        FOREIGN KEY (workspace_id, harness_event_id)
        REFERENCES harness_events (workspace_id, id) ON DELETE CASCADE,
    ADD CONSTRAINT uq_harness_attachment_links_key
        UNIQUE (workspace_id, harness_event_id, source_kind, source_ref);

CREATE INDEX idx_harness_attachment_links_workspace_event
    ON harness_attachment_links (workspace_id, harness_event_id);

ALTER TABLE harness_sources ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_sources FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_sessions FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_events FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_event_chunks ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_event_chunks FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_attachment_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_attachment_links FORCE ROW LEVEL SECURITY;

CREATE POLICY harness_sources_workspace_isolation
    ON harness_sources
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_sessions_workspace_isolation
    ON harness_sessions
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_events_workspace_isolation
    ON harness_events
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_event_chunks_workspace_isolation
    ON harness_event_chunks
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_attachment_links_workspace_isolation
    ON harness_attachment_links
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
            harness_sources,
            harness_sessions,
            harness_events,
            harness_event_chunks,
            harness_attachment_links
        TO xihe_cp_app;
    END IF;
END
$$;

COMMENT ON TABLE harness_sources IS
    'task-1819: read-only external harness source; private by default';
COMMENT ON TABLE harness_sessions IS
    'task-1819: source session projection; not an XH session';
COMMENT ON TABLE harness_events IS
    'task-1819: source event projection with stable source_event_id';
COMMENT ON TABLE harness_event_chunks IS
    'task-1819: FTS chunk projection; embeddings are post-MVP';
COMMENT ON TABLE harness_attachment_links IS
    'task-1819: typed attachment reference; bytes stay in files/blob_objects';
