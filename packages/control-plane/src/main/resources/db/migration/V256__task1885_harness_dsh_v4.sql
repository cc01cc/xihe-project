-- task-1885: DSH session.v4 versioned projection domain.
--
-- These tables are normalized projections, not XH native sessions or tasks.
-- Raw snapshot/replay remains task-1886. All rows are workspace isolated.

CREATE TABLE harness_dsh_v4_sessions (
    id                        UUID PRIMARY KEY,
    workspace_id              UUID         NOT NULL,
    source_id                 UUID         NOT NULL,
    source_session_id         TEXT         NOT NULL,
    parent_session_id         TEXT,
    origin                    VARCHAR(32),
    delegation_depth          INTEGER      NOT NULL DEFAULT 0,
    format_version            INTEGER      NOT NULL,
    adapter_version           VARCHAR(64)  NOT NULL,
    normalized_schema_version VARCHAR(64)  NOT NULL,
    title                     TEXT,
    cwd_label                 TEXT,
    started_at                TIMESTAMPTZ,
    ended_at                  TIMESTAMPTZ,
    agent_preset              TEXT,
    completeness              VARCHAR(16)  NOT NULL DEFAULT 'full',
    source_hash               VARCHAR(128),
    last_imported_at          TIMESTAMPTZ,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_sessions_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_sessions_source
        FOREIGN KEY (workspace_id, source_id)
        REFERENCES harness_sources (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_sessions_key
        UNIQUE (workspace_id, source_session_id),
    CONSTRAINT uq_dsh_v4_sessions_scope_id
        UNIQUE (workspace_id, id),
    CONSTRAINT ck_dsh_v4_sessions_depth CHECK (delegation_depth >= 0),
    CONSTRAINT ck_dsh_v4_sessions_version CHECK (format_version > 0),
    CONSTRAINT ck_dsh_v4_sessions_completeness
        CHECK (completeness IN ('full', 'partial', 'metadata_only'))
);

CREATE INDEX idx_dsh_v4_sessions_parent
    ON harness_dsh_v4_sessions (workspace_id, parent_session_id);

CREATE TABLE harness_dsh_v4_session_edges (
    id                 UUID PRIMARY KEY,
    workspace_id       UUID        NOT NULL,
    session_id         UUID        NOT NULL,
    parent_session_id  TEXT        NOT NULL,
    child_session_id   TEXT        NOT NULL,
    relation_type      VARCHAR(32) NOT NULL,
    depth              INTEGER     NOT NULL DEFAULT 0,
    source_seq         BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_edges_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_edges_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_edges_key
        UNIQUE (workspace_id, parent_session_id, child_session_id, relation_type),
    CONSTRAINT ck_dsh_v4_edges_depth CHECK (depth >= 0)
);

CREATE INDEX idx_dsh_v4_edges_child
    ON harness_dsh_v4_session_edges (workspace_id, child_session_id);

CREATE TABLE harness_dsh_v4_events (
    id                UUID PRIMARY KEY,
    workspace_id      UUID         NOT NULL,
    session_id        UUID         NOT NULL,
    source_seq        BIGINT       NOT NULL,
    frame_no          INTEGER      NOT NULL,
    line_no           INTEGER      NOT NULL,
    event_type        VARCHAR(128) NOT NULL,
    role              VARCHAR(32),
    tool_name         VARCHAR(128),
    occurred_at       TIMESTAMPTZ,
    content_text      TEXT         NOT NULL DEFAULT '',
    data_json         TEXT         NOT NULL DEFAULT '',
    content_hash      VARCHAR(128) NOT NULL,
    payload_file_id   UUID,
    payload_truncated BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_events_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_events_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_events_key
        UNIQUE (workspace_id, session_id, source_seq),
    CONSTRAINT ck_dsh_v4_events_seq CHECK (source_seq >= 0),
    CONSTRAINT ck_dsh_v4_events_frame CHECK (frame_no >= 0 AND line_no >= 0),
    CONSTRAINT ck_dsh_v4_events_event_type CHECK (event_type <> ''),
    CONSTRAINT ck_dsh_v4_events_hash CHECK (content_hash <> '')
);

CREATE INDEX idx_dsh_v4_events_session_seq
    ON harness_dsh_v4_events (workspace_id, session_id, source_seq);

CREATE INDEX idx_dsh_v4_events_type
    ON harness_dsh_v4_events (workspace_id, event_type);

CREATE TABLE harness_dsh_v4_tasks (
    id                UUID PRIMARY KEY,
    workspace_id      UUID        NOT NULL,
    session_id        UUID        NOT NULL,
    team_id           TEXT        NOT NULL,
    task_id           TEXT        NOT NULL,
    revision          BIGINT      NOT NULL,
    subject           TEXT        NOT NULL DEFAULT '',
    description       TEXT        NOT NULL DEFAULT '',
    status            VARCHAR(32) NOT NULL,
    owner_id          TEXT,
    owner_name        TEXT,
    blocked_by        JSONB       NOT NULL DEFAULT '[]'::jsonb,
    write_scopes      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    source_seq_first  BIGINT      NOT NULL DEFAULT 0,
    source_seq_last   BIGINT      NOT NULL DEFAULT 0,
    deleted           BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_tasks_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_tasks_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_tasks_key
        UNIQUE (workspace_id, session_id, team_id, task_id),
    CONSTRAINT ck_dsh_v4_tasks_revision CHECK (revision >= 0),
    CONSTRAINT ck_dsh_v4_tasks_seq
        CHECK (source_seq_first >= 0 AND source_seq_last >= source_seq_first)
);

CREATE INDEX idx_dsh_v4_tasks_board
    ON harness_dsh_v4_tasks (workspace_id, session_id, status, task_id);

CREATE TABLE harness_dsh_v4_todos (
    id            UUID PRIMARY KEY,
    workspace_id  UUID        NOT NULL,
    session_id    UUID        NOT NULL,
    snapshot_seq  BIGINT      NOT NULL,
    position      INTEGER     NOT NULL,
    content       TEXT        NOT NULL,
    status        VARCHAR(32) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_todos_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_todos_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_todos_key
        UNIQUE (workspace_id, session_id, position),
    CONSTRAINT ck_dsh_v4_todos_seq CHECK (snapshot_seq >= 0),
    CONSTRAINT ck_dsh_v4_todos_position CHECK (position >= 0)
);

CREATE TABLE harness_dsh_v4_subagents (
    id                UUID PRIMARY KEY,
    workspace_id      UUID        NOT NULL,
    session_id        UUID        NOT NULL,
    child_session_id  TEXT,
    kind              VARCHAR(32) NOT NULL,
    label             TEXT,
    mode              TEXT,
    edge_matched      BOOLEAN     NOT NULL DEFAULT FALSE,
    source_seq        BIGINT      NOT NULL DEFAULT 0,
    payload_json      TEXT        NOT NULL DEFAULT '',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_subagents_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_subagents_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT uq_dsh_v4_subagents_key
        UNIQUE (workspace_id, session_id, child_session_id, kind),
    CONSTRAINT ck_dsh_v4_subagents_kind
        CHECK (kind IN ('catalog', 'descriptor')),
    CONSTRAINT ck_dsh_v4_subagents_seq CHECK (source_seq >= 0)
);

CREATE INDEX idx_dsh_v4_subagents_child
    ON harness_dsh_v4_subagents (workspace_id, child_session_id);

CREATE TABLE harness_dsh_v4_attachments (
    id            UUID PRIMARY KEY,
    workspace_id  UUID        NOT NULL,
    session_id    UUID        NOT NULL,
    event_seq     BIGINT      NOT NULL,
    file_id       UUID,
    source_kind   VARCHAR(32) NOT NULL,
    source_ref    TEXT        NOT NULL,
    original_name TEXT,
    mime_type     TEXT,
    size_bytes    BIGINT      NOT NULL DEFAULT 0,
    status        VARCHAR(32) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_dsh_v4_attachments_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_attachments_session
        FOREIGN KEY (workspace_id, session_id)
        REFERENCES harness_dsh_v4_sessions (workspace_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_dsh_v4_attachments_file
        FOREIGN KEY (file_id) REFERENCES files (id) ON DELETE SET NULL,
    CONSTRAINT uq_dsh_v4_attachments_key
        UNIQUE (workspace_id, session_id, event_seq, source_ref),
    CONSTRAINT ck_dsh_v4_attachments_size CHECK (size_bytes >= 0)
);

ALTER TABLE harness_dsh_v4_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_sessions FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_session_edges ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_session_edges FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_events FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_tasks ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_tasks FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_todos ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_todos FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_subagents ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_subagents FORCE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_attachments ENABLE ROW LEVEL SECURITY;
ALTER TABLE harness_dsh_v4_attachments FORCE ROW LEVEL SECURITY;

CREATE POLICY harness_dsh_v4_sessions_workspace_isolation
    ON harness_dsh_v4_sessions
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_session_edges_workspace_isolation
    ON harness_dsh_v4_session_edges
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_events_workspace_isolation
    ON harness_dsh_v4_events
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_tasks_workspace_isolation
    ON harness_dsh_v4_tasks
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_todos_workspace_isolation
    ON harness_dsh_v4_todos
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_subagents_workspace_isolation
    ON harness_dsh_v4_subagents
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

CREATE POLICY harness_dsh_v4_attachments_workspace_isolation
    ON harness_dsh_v4_attachments
    USING (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid)
    WITH CHECK (workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
            harness_dsh_v4_sessions,
            harness_dsh_v4_session_edges,
            harness_dsh_v4_events,
            harness_dsh_v4_tasks,
            harness_dsh_v4_todos,
            harness_dsh_v4_subagents,
            harness_dsh_v4_attachments
        TO xihe_cp_app;
    END IF;
END
$$;

COMMENT ON TABLE harness_dsh_v4_sessions IS
    'task-1885: DSH session.v4 header; not an XH session';
COMMENT ON TABLE harness_dsh_v4_tasks IS
    'task-1885: DSH team/task projection; not workspace_tasks/team_tasks';
COMMENT ON TABLE harness_dsh_v4_events IS
    'task-1885: typed event projection with source seq/frame/line';
