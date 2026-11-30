-- task-1658: agent principals are organization members, not personal/instance-owned resources.
--
-- The two former INSTANCE rows classes become ordinary organization members without a rewrite:
--   * builtin presets already carry origin='SYSTEM_PRESET' + preset_id and keep that provenance;
--   * instance-door platform agents already carry their creating administrator in
--     created_by_user_id and origin='USER'.
-- There is no second owner column or compatibility view to preserve. Visibility and management now
-- come from membership, role bindings, explicit workspace bindings and the management atom.
--
-- Reversible only by restoring the old columns and the historical values from backup. The columns
-- are intentionally dropped in one migration; no application code reads them after this card.

-- Backfill: former INSTANCE rows become ordinary system-created members. Their created_by_user_id
-- already names the installing administrator, and SYSTEM_PRESET remains the only system provenance.
UPDATE agent_principals
SET origin = 'USER'
WHERE ownership = 'INSTANCE' AND origin <> 'SYSTEM_PRESET';

DROP INDEX IF EXISTS idx_agent_principals_ownership_instance;
DROP INDEX IF EXISTS idx_agent_principals_owner;

ALTER TABLE agent_principals
    DROP CONSTRAINT IF EXISTS ck_agent_principals_ownership_preset;
ALTER TABLE agent_principals
    DROP CONSTRAINT IF EXISTS ck_agent_principals_ownership;
ALTER TABLE agent_principals
    DROP CONSTRAINT IF EXISTS fk_agent_principals_owner_user;

ALTER TABLE agent_principals DROP COLUMN IF EXISTS ownership;
ALTER TABLE agent_principals DROP COLUMN IF EXISTS owner_user_id;
