-- task-1697: retire the whole-session permission tier.
--
-- Permission authority is member-scoped (`base ∩ session_permission`); the former
-- view/workspace/full tier must not participate in authorization or approval-mode resolution.
-- `sessions.approval_mode` remains the explicit manual/auto override and is no longer derived
-- from any permission tier.

ALTER TABLE sessions
    DROP CONSTRAINT IF EXISTS ck_sessions_permission_tier;

ALTER TABLE sessions
    DROP COLUMN IF EXISTS permission_tier;

COMMENT ON COLUMN sessions.approval_mode IS
    'task-1697: explicit manual/auto session override; NULL inherits approval-policy.mode';
