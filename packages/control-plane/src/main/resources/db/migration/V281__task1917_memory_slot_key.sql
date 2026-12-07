-- task-1917: the semantic slot key for same-slot supersede / conflict.
--
-- source_ref is provenance, not a slot: tool=runId, ui=userId and cli=command digest.
-- Reading it as a key would make any two UI memories of one user supersede each other.
-- The explicit write channel therefore supplies an optional slot_key; NULL means "no slot",
-- and those rows keep the V269 content_sha256 dedupe exactly as before.
--
-- A live row occupies a slot only while it is neither deleted nor in a terminal failure state
-- (`invalidated` / `superseded`), matching the V269 dedupe predicate. `stale` still occupies the
-- slot because task-1917 may revive it.
--
-- CONFLICT deliberately keeps both rows live and active. A partial unique index over all live
-- rows would make that impossible, so the index excludes `conflict_group_id IS NOT NULL`;
-- conflict members coexist inside one group, and any row that leaves the group rejoins the
-- one-live-row rule. No data backfill: NULL slot_key stays NULL.

ALTER TABLE memories
    ADD COLUMN slot_key VARCHAR(128)
        CHECK (slot_key IS NULL OR length(btrim(slot_key)) > 0);

CREATE UNIQUE INDEX uq_memories_user_slot
    ON memories (user_id, slot_key)
    WHERE owner_kind = 'user'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded')
      AND slot_key IS NOT NULL
      AND conflict_group_id IS NULL;

CREATE UNIQUE INDEX uq_memories_agent_slot
    ON memories (principal_id, slot_key)
    WHERE owner_kind = 'agent'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded')
      AND slot_key IS NOT NULL
      AND conflict_group_id IS NULL;

CREATE UNIQUE INDEX uq_memories_agent_user_slot
    ON memories (principal_id, subject_user_id, slot_key)
    WHERE owner_kind = 'agent_user'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded')
      AND slot_key IS NOT NULL
      AND conflict_group_id IS NULL;

COMMENT ON COLUMN memories.slot_key IS
    'task-1917: explicit semantic slot; source_ref remains provenance and is never a slot.';
