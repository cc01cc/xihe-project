-- task-1525: soft-deleted users left their instance (and workspace) grant_preset_bindings rows
-- behind. Nothing can read them — every capability query joins users and requires
-- `deleted_at IS NULL` — but a full-set `PUT /api/v1/bindings` that echoes the current set
-- includes the orphan subject and is rejected with 409 USER_DELETED, so the whole admin surface
-- becomes unwritable. UserAdminService#softDelete now removes the rows in the same transaction;
-- this one-time pass clears the rows produced before that fix.
--
-- V199 belongs to task-1524 (mcp budget ledger); this card's migration is V200.
-- The row count is logged as a NOTICE so the evidence file can quote the real purge size.
DO $$
DECLARE
    purged INTEGER;
BEGIN
    DELETE FROM grant_preset_bindings b
    USING users u
    WHERE b.subject_type = 'user'
      AND b.subject_id = u.id
      AND u.deleted_at IS NOT NULL;
    GET DIAGNOSTICS purged = ROW_COUNT;
    RAISE NOTICE 'V200: purged % orphan grant_preset_bindings row(s) of soft-deleted users', purged;
END $$;
