-- task-1880: durable projection for every child of a spawn fan-out.
--
-- V191 kept one parent-side anchor only. That is enough for a single child, but a parent
-- suspended on N children must join on the complete set. This table is the join projection,
-- not a second delegation budget: delegation_policy.maxCount remains the only fan-out ceiling.
-- Child terminalization marks the row joined; deletion of either run cascades the projection.

CREATE TABLE chat_run_child_joins (
    workspace_id    uuid        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    parent_run_id   uuid        NOT NULL REFERENCES chat_runs (id) ON DELETE CASCADE,
    child_run_id    uuid        NOT NULL REFERENCES chat_runs (id) ON DELETE CASCADE,
    tool_call_id    uuid        NOT NULL,
    state           varchar(16) NOT NULL DEFAULT 'waiting',
    terminal_status varchar(16),
    created_at      timestamptz NOT NULL DEFAULT now(),
    joined_at       timestamptz,
    CONSTRAINT pk_chat_run_child_joins PRIMARY KEY (parent_run_id, child_run_id),
    CONSTRAINT uq_chat_run_child_joins_child UNIQUE (child_run_id),
    CONSTRAINT uq_chat_run_child_joins_tool UNIQUE (parent_run_id, tool_call_id),
    CONSTRAINT ck_chat_run_child_joins_state
        CHECK (state IN ('waiting', 'joined')),
    CONSTRAINT ck_chat_run_child_joins_joined_at
        CHECK ((state = 'joined') = (joined_at IS NOT NULL))
);

CREATE INDEX idx_chat_run_child_joins_parent_state
    ON chat_run_child_joins (parent_run_id, state);

CREATE INDEX idx_chat_run_child_joins_workspace
    ON chat_run_child_joins (workspace_id, created_at DESC);

-- V254 modelled injected_at/injected_run_id as an all-or-nothing pair, but the FK on
-- injected_run_id is ON DELETE SET NULL. Deleting an injection run therefore cleared only the
-- reference and violated the pair check. Keep injected_at as the durable injection fact and allow
-- the run reference to disappear with its deleted row.
ALTER TABLE inter_session_messages
    DROP CONSTRAINT chk_inter_session_messages_injection_pair,
    ADD CONSTRAINT chk_inter_session_messages_injection_pair
        CHECK (injected_run_id IS NULL OR injected_at IS NOT NULL);
