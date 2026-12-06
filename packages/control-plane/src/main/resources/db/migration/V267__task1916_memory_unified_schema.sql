-- task-1916 / task-2005 (V267): unified memory ownership.
--
-- One physical table for the three memory owners frozen by task-1908:
--   user       -> users.id, shared by every Agent the user works with
--   agent      -> agent_principals.id, private to the principal
--   agent_user -> agent_principals.id + users.id, owned by both sides
--
-- The legacy agent_memories table is retired in this same migration. There is no second
-- read/write path: every existing row was principal-scoped, so it maps to owner_kind=agent.
-- workspace_id is deliberately absent: V107 already made memory one set per principal, and
-- workspace remains only the authorization/audit context on the wire.
--
-- Forward-only cutover: recreating agent_memories from the previous V99/V107 shape cannot
-- represent user/agent_user rows or writes made after V267. Rollback therefore requires
-- restoring the pre-upgrade database, not running an inverse SQL script.

CREATE TABLE memories (
    id                    uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_kind            varchar(16)  NOT NULL,
    user_id               uuid         REFERENCES users (id) ON DELETE CASCADE,
    principal_id          uuid         REFERENCES agent_principals (id) ON DELETE CASCADE,
    subject_user_id       uuid         REFERENCES users (id) ON DELETE CASCADE,
    content               text         NOT NULL,
    content_sha256        varchar(64)  NOT NULL
        CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    origin                varchar(32)  NOT NULL
        CHECK (origin IN ('tool', 'ui', 'cli', 'passive.summary', 'passive.judge')),
    source_ref            varchar(256) NOT NULL
        CHECK (length(btrim(source_ref)) > 0),
    lifecycle_state       varchar(16)  NOT NULL DEFAULT 'active'
        CHECK (lifecycle_state IN ('candidate', 'active', 'stale', 'superseded', 'invalidated')),
    pinned                boolean      NOT NULL DEFAULT false,
    pinned_by             varchar(16)  CHECK (pinned_by IN ('ui', 'cli')),
    importance            real         NOT NULL DEFAULT 0.5
        CHECK (importance >= 0 AND importance <= 1),
    confidence            real         NOT NULL DEFAULT 0.5
        CHECK (confidence >= 0 AND confidence <= 1),
    conflict_group_id     uuid,
    supersedes_memory_id  uuid         REFERENCES memories (id) ON DELETE SET NULL,
    token_budget          integer
        CHECK (token_budget IS NULL OR token_budget >= 0),
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    deleted_at            timestamptz,
    CONSTRAINT ck_memories_content
        CHECK (length(btrim(content)) > 0 AND length(content) <= 8000),
    CONSTRAINT ck_memories_lifecycle_passive
        CHECK ((origin LIKE 'passive.%' AND lifecycle_state = 'candidate')
            OR (origin NOT LIKE 'passive.%' AND lifecycle_state <> 'candidate')),
    CONSTRAINT ck_memories_pin
        CHECK ((pinned AND pinned_by IS NOT NULL) OR (NOT pinned AND pinned_by IS NULL)),
    CONSTRAINT ck_memories_pin_requires_active
        CHECK (NOT pinned OR lifecycle_state = 'active'),
    -- Three-way ownership: exactly one owner shape, never a row that claims two.
    CONSTRAINT ck_memories_owner_user
        CHECK (owner_kind <> 'user'
            OR (user_id IS NOT NULL AND principal_id IS NULL AND subject_user_id IS NULL)),
    CONSTRAINT ck_memories_owner_agent
        CHECK (owner_kind <> 'agent'
            OR (user_id IS NULL AND principal_id IS NOT NULL AND subject_user_id IS NULL)),
    CONSTRAINT ck_memories_owner_agent_user
        CHECK (owner_kind <> 'agent_user'
            OR (user_id IS NULL AND principal_id IS NOT NULL AND subject_user_id IS NOT NULL)),
    CONSTRAINT ck_memories_owner_kind
        CHECK (owner_kind IN ('user', 'agent', 'agent_user'))
);

CREATE UNIQUE INDEX uq_memories_user_dedupe
    ON memories (user_id, content_sha256)
    WHERE owner_kind = 'user' AND deleted_at IS NULL;

CREATE UNIQUE INDEX uq_memories_agent_dedupe
    ON memories (principal_id, content_sha256)
    WHERE owner_kind = 'agent' AND deleted_at IS NULL;

CREATE UNIQUE INDEX uq_memories_agent_user_dedupe
    ON memories (principal_id, subject_user_id, content_sha256)
    WHERE owner_kind = 'agent_user' AND deleted_at IS NULL;

CREATE INDEX ix_memories_agent_active_injection
    ON memories (principal_id, pinned DESC, updated_at DESC)
    WHERE owner_kind = 'agent' AND deleted_at IS NULL AND lifecycle_state = 'active';

CREATE INDEX ix_memories_agent_user_active_injection
    ON memories (principal_id, subject_user_id, pinned DESC, updated_at DESC)
    WHERE owner_kind = 'agent_user' AND deleted_at IS NULL AND lifecycle_state = 'active';

CREATE INDEX ix_memories_user_active
    ON memories (user_id, pinned DESC, updated_at DESC)
    WHERE owner_kind = 'user' AND deleted_at IS NULL AND lifecycle_state = 'active';

CREATE TABLE memory_refs (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    memory_id   uuid         NOT NULL REFERENCES memories (id) ON DELETE CASCADE,
    ref_kind    varchar(32)  NOT NULL
        CHECK (ref_kind IN ('message', 'session', 'run', 'file', 'artifact', 'tool', 'event', 'other')),
    ref_id      varchar(256) NOT NULL
        CHECK (length(btrim(ref_id)) > 0),
    workspace_id uuid        REFERENCES workspaces (id) ON DELETE SET NULL,
    session_id  uuid         REFERENCES sessions (id) ON DELETE SET NULL,
    run_id      uuid         REFERENCES chat_runs (id) ON DELETE SET NULL,
    locator     varchar(512),
    excerpt_hash varchar(64)  CHECK (excerpt_hash IS NULL OR excerpt_hash ~ '^[0-9a-f]{64}$'),
    created_at  timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_memory_refs_memory_id ON memory_refs (memory_id);
CREATE INDEX ix_memory_refs_workspace ON memory_refs (workspace_id, created_at DESC)
    WHERE workspace_id IS NOT NULL;
CREATE INDEX ix_memory_refs_session ON memory_refs (session_id, created_at DESC)
    WHERE session_id IS NOT NULL;
CREATE INDEX ix_memory_refs_run ON memory_refs (run_id, created_at DESC)
    WHERE run_id IS NOT NULL;

INSERT INTO memories (
    id, owner_kind, principal_id, content, content_sha256, origin, source_ref,
    lifecycle_state, pinned, pinned_by, importance, confidence, token_budget,
    created_at, updated_at, deleted_at
)
SELECT
    id,
    'agent',
    principal_id,
    content,
    content_sha256,
    origin,
    source_ref,
    status,
    pinned,
    pinned_by,
    0.5,
    0.5,
    NULL,
    created_at,
    updated_at,
    deleted_at
FROM agent_memories;

DROP TABLE agent_memories;

COMMENT ON TABLE memories IS
    'task-1916/task-2005: one memory assertion, owner_kind = user|agent|agent_user; workspace is authorization context only.';
COMMENT ON TABLE memory_refs IS
    'task-1916/task-2005: structured provenance references; task-2006 owns writes, task-2007 owns invalidation.';
