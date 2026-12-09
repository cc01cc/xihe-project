-- V295 / task-2197 (supersedes D-801): a Session has members and a 0..N default TO set — no PRIMARY
-- role, no default-responder fallback, and no owner participant row.
--
-- 1) The owner is sessions.user_id. A HUMAN OWNER roster row made the owner look like a
--    TO/CC member and inflated the composer target set; remove it.
DELETE FROM session_participants WHERE role = 'OWNER';

-- 2) Legacy PRIMARY rows become ordinary MEMBERs that carry the default-TO delivery flag. The
--    roster row is kept (history/cursors survive); only the single-role semantics die.
UPDATE session_participants
SET role = 'MEMBER',
    delivery_defaults = CASE
        WHEN delivery_defaults IS NULL THEN ARRAY['to']::text[]
        WHEN 'to' = ANY (delivery_defaults) THEN delivery_defaults
        ELSE delivery_defaults || 'to'::text
    END
WHERE role = 'PRIMARY';

-- 3) Drop the uniqueness/kind constraints that encoded "exactly one PRIMARY".
DROP INDEX IF EXISTS uq_session_participants_primary;
ALTER TABLE session_participants DROP CONSTRAINT IF EXISTS ck_session_participants_primary_kind;

-- 4) Remove OWNER and PRIMARY from the role vocabulary. OWNER is now a derived read concept
--    (sessions.user_id), not a participant role.
DROP INDEX IF EXISTS uq_session_participants_owner;
ALTER TABLE session_participants DROP CONSTRAINT IF EXISTS ck_session_participants_owner_kind;
ALTER TABLE session_participants DROP CONSTRAINT IF EXISTS ck_session_participants_role;
ALTER TABLE session_participants
    ADD CONSTRAINT ck_session_participants_role CHECK (role IN ('MEMBER', 'GUARD'));
