-- task-1880: durable inter-session messages inside one root session tree.
--
-- Scope: a message is directed at one target Session and belongs to the same team (root session
-- tree) and workspace. It is NOT a second session/message state source: nothing injects it into an
-- Agent context automatically. context_eligible defaults to false, and a caller that explicitly
-- injects a row records injected_at/injected_run_id on that row (the audit trail of the injection).
--
-- Direction is explicit: from_session_id <> to_session_id. Body is bounded at the writer edge and
-- again by a CHECK so a malformed client cannot persist an unbounded payload.

CREATE TABLE inter_session_messages (
    id                uuid          PRIMARY KEY,
    workspace_id      uuid          NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    root_session_id   uuid          NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    from_session_id   uuid          NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    from_run_id       uuid          REFERENCES chat_runs (id) ON DELETE SET NULL,
    to_session_id     uuid          NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    body              text          NOT NULL CHECK (length(body) BETWEEN 1 AND 8000),
    context_eligible  boolean       NOT NULL DEFAULT false,
    created_at        timestamptz   NOT NULL DEFAULT now(),
    injected_at       timestamptz,
    injected_run_id   uuid          REFERENCES chat_runs (id) ON DELETE SET NULL,
    CONSTRAINT chk_inter_session_messages_distinct_sessions
        CHECK (from_session_id <> to_session_id),
    CONSTRAINT chk_inter_session_messages_injection_pair
        CHECK ((injected_at IS NULL) = (injected_run_id IS NULL))
);

CREATE INDEX idx_inter_session_messages_target
    ON inter_session_messages (to_session_id, created_at DESC);
CREATE INDEX idx_inter_session_messages_root
    ON inter_session_messages (root_session_id, created_at DESC);
