-- task-1373 (split out of task-1365 C/D): drop two legacy single-value columns that contradict the
-- user ruling "there is no primary agent; a session/workspace has a many-to-many membership with
-- subjects, and the default responder is a multi-select, not a single flag".
--
-- 1) sessions.agent_permissions_snapshot — was the per-session frozen cap that
--    GrantAuthorizationService intersected as the "session path". After 1365 the session cap is
--    derived from session_participants, so this column has no reader left: it is dead storage that
--    keeps a second copy of an authorization input (exactly the "two sources of truth" the
--    capability layer forbids).
-- 2) workspace_agents.is_default (+ partial unique index ux_workspace_agents_default) — a workspace
--    could mark exactly one binding as "the default agent for new sessions". That is a single-value
--    answer to a many-to-many question; the session default chain now resolves from the participant
--    roster only.
--
-- D-1953 (no compatibility layer in the unpublished phase): no backfill, no deprecated alias, no
-- shadow column. Dev-stage data has no migration debt (D-215) — the acceptance is "usable from an
-- empty database", and both columns are dropped outright.
--
-- Drop order keeps the dependency chain explicit: partial index -> column, index before its table.
DROP INDEX IF EXISTS ux_workspace_agents_default;

ALTER TABLE workspace_agents DROP COLUMN IF EXISTS is_default;

ALTER TABLE sessions DROP COLUMN IF EXISTS agent_permissions_snapshot;
