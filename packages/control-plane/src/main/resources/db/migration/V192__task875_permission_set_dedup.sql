-- task-875: content-hash shared storage for the three snapshot carriers.
--
-- The three-level model stays exactly as it is (grants rows / binding
-- `permissions_snapshot` / session `agent_permissions_snapshot`): every carrier
-- still freezes its OWN point-in-time value. What changes is only HOW the bytes
-- are stored — identical canonical atom sets are stored once and referenced by
-- their sha256 instead of being duplicated per row.
--
-- No diff compression (a delta chain amplifies on backtrack), no backfill
-- (D-215: dev-stage data has no migration debt; the acceptance is "usable from an
-- empty database").

CREATE TABLE IF NOT EXISTS permission_sets (
    hash       char(64)    PRIMARY KEY,
    atoms      jsonb       NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

COMMENT ON TABLE permission_sets IS
    'task-875: canonical atom sets keyed by sha256; referenced from workspace_agents.permissions_snapshot / sessions.agent_permissions_snapshot as {"$permSet":"<hash>"}';

COMMENT ON COLUMN permission_sets.hash IS
    'sha256 of the canonical JSON (atoms sorted by actionClass,resource and de-duplicated)';

COMMENT ON COLUMN permission_sets.atoms IS
    'the canonical atom array itself; the single source for every carrier that references this hash';
