-- V212 (task-1649): workspace-level collaboration tasks and session/run execution links.
--
-- The workspace task is the durable authority. A task never belongs to one Session or Run;
-- execution links are many-to-one and are retired individually when an old Session is archived.
-- blocked_by/refs are opaque ids/pointers only: task state never copies announcement or decision
-- bodies. Completion is a CAS transition from in_progress to completed and is the only source of
-- the workspace_task.completed fact.

CREATE TABLE workspace_tasks (
    id                    uuid PRIMARY KEY,
    workspace_id          uuid         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    task_no               bigint       NOT NULL,
    subject               varchar(200) NOT NULL,
    description           text,
    acceptance_criteria   text,
    status                varchar(16)  NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'in_progress', 'completed', 'deleted')),
    blocked_by            jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(blocked_by) = 'array'),
    refs                  jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(refs) = 'array'),
    owner_kind            varchar(16)
        CHECK (owner_kind IS NULL OR owner_kind IN ('human', 'agent')),
    owner_principal_id    uuid,
    owner_name            varchar(128),
    created_by_user_id    uuid         NOT NULL,
    completed_by_user_id  uuid,
    completed_at          timestamptz,
    revision              bigint       NOT NULL DEFAULT 0,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_workspace_tasks_no UNIQUE (workspace_id, task_no),
    CONSTRAINT ck_workspace_tasks_owner_pair CHECK (
        (owner_kind IS NULL AND owner_principal_id IS NULL)
        OR (owner_kind IS NOT NULL AND owner_principal_id IS NOT NULL)
    ),
    CONSTRAINT ck_workspace_tasks_completed_shape CHECK (
        (status = 'completed' AND completed_at IS NOT NULL)
        OR (status <> 'completed' AND completed_at IS NULL)
    )
);

CREATE INDEX idx_workspace_tasks_board
    ON workspace_tasks (workspace_id, status, task_no);
CREATE INDEX idx_workspace_tasks_owner
    ON workspace_tasks (workspace_id, owner_principal_id)
    WHERE owner_principal_id IS NOT NULL;

CREATE TABLE task_execution_links (
    id                    uuid PRIMARY KEY,
    task_id               uuid         NOT NULL REFERENCES workspace_tasks (id) ON DELETE CASCADE,
    workspace_id          uuid         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    session_id            uuid         REFERENCES sessions (id) ON DELETE CASCADE,
    run_id                uuid         REFERENCES chat_runs (id) ON DELETE CASCADE,
    agent_principal_id    uuid         REFERENCES agent_principals (id) ON DELETE SET NULL,
    retired_at            timestamptz,
    retired_by_user_id    uuid,
    created_by_user_id    uuid         NOT NULL,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_task_execution_links_target CHECK (
        session_id IS NOT NULL OR run_id IS NOT NULL OR agent_principal_id IS NOT NULL
    )
);

CREATE INDEX idx_task_execution_links_task
    ON task_execution_links (task_id, created_at);
CREATE INDEX idx_task_execution_links_session
    ON task_execution_links (session_id, task_id)
    WHERE retired_at IS NULL;
CREATE INDEX idx_task_execution_links_run
    ON task_execution_links (run_id, task_id)
    WHERE retired_at IS NULL;
CREATE UNIQUE INDEX uq_task_execution_links_active
    ON task_execution_links (
        task_id,
        COALESCE(session_id, '00000000-0000-0000-0000-000000000000'::uuid),
        COALESCE(run_id, '00000000-0000-0000-0000-000000000000'::uuid),
        COALESCE(agent_principal_id, '00000000-0000-0000-0000-000000000000'::uuid)
    )
    WHERE retired_at IS NULL;

COMMENT ON TABLE workspace_tasks IS
    'task-1649 workspace-level authoritative task; TeamTask remains the separate read-only session tree board';
COMMENT ON COLUMN workspace_tasks.blocked_by IS
    'workspace_tasks.id array; blocked is derived from unfinished dependencies and gates start';
COMMENT ON COLUMN workspace_tasks.refs IS
    'typed {kind,id} pointers to decisions/announcements; bodies are never copied into the task';
COMMENT ON COLUMN workspace_tasks.revision IS
    'monotonic CAS revision; all mutations require the expected revision';
COMMENT ON TABLE task_execution_links IS
    'task-1649 many-to-many execution slice; retiring one old Session link never deletes the task';
