-- task-1231 (D-1953): per-run credentials for the agent -> CP hop.
--
-- Before this migration the Agent authenticated to CP with one instance-wide secret
-- (`cp.agent-api-token`, env `XIHE_AGENT_API_TOKEN` / legacy `XIHE_CP_API_TOKEN`).
-- `InternalTokenFilter` only compared that string, so every request it accepted carried an
-- anonymous `internal-service` principal with no run / session / workspace / principal binding
-- (card fact (2)); `McpProxyController` then took the acting identity from the *request body*
-- (fact (3)) -- whoever held the secret could act as any session it could name.
--
-- This table makes the token the identity: one random credential per run, carrying
-- (run_id, session_id, workspace_id, agent_principal_id), revoked in the same transaction as
-- the run's terminal transition.
--
-- Design decisions that the database enforces, not service discipline:
--   1. Only the sha256 digest is stored. The secret itself is returned exactly once, in the
--      dispatch payload; a database dump therefore cannot mint run tokens (fact: the old
--      instance secret was readable from .env / docker-compose / application.properties).
--   2. `run_id` is UNIQUE: one live credential per run. Re-dispatch of the same run (the
--      CONTEXT_OVERFLOW at-most-once retry in ChatController) must reuse the row, not rotate it,
--      otherwise the retry would carry a token the agent never received.
--   3. `run_id` is an FK `ON DELETE CASCADE`, so deleting a run deletes its credential: no
--      orphan token can outlive the fact it authorises.
--   4. Nullable columns mirror `chat_runs` exactly, so a token can never claim a context the
--      run itself does not have: `workspace_id` is nullable because V145 made
--      `chat_runs.workspace_id` nullable (workspaceless sessions), and `agent_principal_id` is
--      nullable because V92 added it without NOT NULL. A token minted for a workspaceless run
--      must carry NULL, not an empty string -- the CHECK below rejects `''`.
--   5. `revoked_at >= issued_at` and `expires_at > issued_at` are CHECKs: a row that is born
--      expired or dies before it exists is a bug in the issuer, and must fail at INSERT.
--   6. `workspace_id` / `agent_principal_id` are typed UUID, so the "empty string is not absent
--      context" rule needs no CHECK: the type rejects `''` at input (measured on PostgreSQL
--      17.10 — `ERROR: invalid input syntax for type uuid: ""`). An earlier draft of this file
--      carried a `no_empty_context` CHECK; it was dead code and was removed.
-- Reversible: DROP TABLE agent_run_tokens (no existing table is altered; no data backfill).
-- Deliberately NOT done here: no alias, no grace period, no dual-write of the old instance
-- token -- D-1953 forbids compatibility layers before MVP, and the old path is deleted outright.

CREATE TABLE agent_run_tokens (
    id                UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    -- One credential per run; FK cascade means the token cannot outlive its run.
    run_id            UUID        NOT NULL UNIQUE REFERENCES chat_runs (id) ON DELETE CASCADE,
    -- Denormalised from chat_runs so the filter can authorise without a second read per request.
    session_id        UUID        NOT NULL,
    -- Mirrors V145: a workspaceless run legitimately has no workspace context.
    workspace_id      UUID,
    -- Mirrors V92: runs not bound to an AgentPrincipal have no principal context.
    agent_principal_id UUID,
    -- sha256(raw token), lowercase hex, server-computed. The raw value exists only in the
    -- dispatch response body and in the agent's run context.
    token_hash        CHAR(64)    NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    issued_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- Backstop only: the authoritative control is the terminal-transition revocation, not this
    -- deadline. A run must not be able to keep calling after the deadline either.
    expires_at        TIMESTAMPTZ NOT NULL,
    revoked_at        TIMESTAMPTZ,
    -- Who minted it. 'cp-dispatch' is the only production value today; kept as free text so a
    -- later spawn/continuation issuer is identifiable in the audit without a migration.
    issued_by         TEXT        NOT NULL CHECK (btrim(issued_by) <> ''),
    CONSTRAINT ck_agent_run_tokens_expiry_after_issue CHECK (expires_at > issued_at),
    CONSTRAINT ck_agent_run_tokens_revoke_after_issue
        CHECK (revoked_at IS NULL OR revoked_at >= issued_at)
);

-- Sweeper: "expired and still unrevoked" rows are the only ones that need periodic work;
-- revocation already indexes the hot path away implicitly via the UNIQUE run_id.
CREATE INDEX idx_agent_run_tokens_unrevoked_expiry
    ON agent_run_tokens (expires_at)
 WHERE revoked_at IS NULL;

-- Defence in depth for the denormalised columns: they must match the run they are bound to.
-- Without this, a bug in the issuer could mint a token whose claimed session differs from the
-- run's real session, and the filter would honour the token over the run (the exact failure this
-- card exists to remove). chat_runs is the source of truth; the trigger only forbids divergence.
CREATE FUNCTION agent_run_tokens_matches_run() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    run_found       BOOLEAN;
    run_session     UUID;
    run_workspace   UUID;
    run_principal   UUID;
BEGIN
    /* A BEFORE trigger fires before the FK constraint is checked, so without this guard a
     * missing parent run surfaces as "context diverges … run(<NULL>,<NULL>,<NULL>)" (measured:
     * probing with a nonexistent run_id produced exactly that). Say which case it is. */
    SELECT EXISTS (SELECT 1 FROM chat_runs WHERE id = NEW.run_id) INTO run_found;
    IF NOT run_found THEN
        RAISE EXCEPTION 'agent_run_tokens run_id % has no chat_runs row', NEW.run_id
            USING ERRCODE = 'foreign_key_violation';
    END IF;

    SELECT session_id, workspace_id, agent_principal_id
      INTO run_session, run_workspace, run_principal
      FROM chat_runs
     WHERE id = NEW.run_id;

    IF run_session IS DISTINCT FROM NEW.session_id
       OR run_workspace IS DISTINCT FROM NEW.workspace_id
       OR run_principal IS DISTINCT FROM NEW.agent_principal_id THEN
        RAISE EXCEPTION
            'agent_run_tokens context diverges from chat_runs (run_id=%): token(%,%,%) run(%,%,%)',
            NEW.run_id, NEW.session_id, NEW.workspace_id, NEW.agent_principal_id,
            run_session, run_workspace, run_principal
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_agent_run_tokens_matches_run
    BEFORE INSERT OR UPDATE OF session_id, workspace_id, agent_principal_id ON agent_run_tokens
    FOR EACH ROW EXECUTE FUNCTION agent_run_tokens_matches_run();
