-- task-1688: member-scoped permission subset.
--
-- NULL means "inherit the principal's live base permission". An empty array is an explicit
-- no-permission value. No backfill: existing participants keep NULL and thereby inherit.
ALTER TABLE session_participants
    ADD COLUMN session_permission text[];

COMMENT ON COLUMN session_participants.session_permission IS
    'task-1688: compact JSON permission atoms; NULL inherits the principal base permission';
