-- D-2009 / task-2050: reconcile the V267 memory lifecycle and dedupe predicates.
--
-- V267 wrote a bidirectional origin <-> state CHECK and three dedupe keys that keep every
-- non-deleted row. Both block the slices that were planned on top of it:
--   * task-2006 needs a tool write without refs to land as `candidate` (the tool candidate is
--     promoted only by an explicit channel later);
--   * task-2007 needs passive candidates and other rows to enter the failure chain
--     (`stale` / `superseded` / `invalidated`);
--   * task-2007 re-writes the same content after invalidation, so failed rows must not hold the
--     `(owner, principal[, subject], content_sha256)` key forever.
--
-- Forward-only ALTER/DROP/CREATE statements only. V267 is already committed and immutable.
--
-- The lifecycle CHECK becomes one rule: a passive origin may never be `active`. Passive writes
-- still start as candidates, and an explicit channel promotes the same row by rewriting its
-- origin together with the state. Deliberately absent: "a non-passive row must be `active`" and
-- "a passive row must be `candidate`". D-2009 allows `tool + candidate` (task-2006) and allows a
-- passive candidate to enter `stale` / `superseded` / `invalidated` (task-2007).

ALTER TABLE memories
    DROP CONSTRAINT ck_memories_lifecycle_passive;

ALTER TABLE memories
    ADD CONSTRAINT ck_memories_lifecycle_passive
        CHECK (origin NOT LIKE 'passive.%' OR lifecycle_state <> 'active');

-- Dedupe keys now cover only `live` rows: a soft-deleted row never blocks a re-write (V267),
-- and an invalidated/superseded row releases the content key (D-2009 §3, quoted verbatim:
-- "同时排除 invalidated 与 superseded"). `stale` deliberately stays inside the key: it is a
-- transient decay state that task-1917 may still revive, and D-2009 names only the two terminal
-- failure states. If task-2007 later needs `stale` out of the key, that is a new ruling, not a
-- silent widening here.
DROP INDEX IF EXISTS uq_memories_user_dedupe;
DROP INDEX IF EXISTS uq_memories_agent_dedupe;
DROP INDEX IF EXISTS uq_memories_agent_user_dedupe;

CREATE UNIQUE INDEX uq_memories_user_dedupe
    ON memories (user_id, content_sha256)
    WHERE owner_kind = 'user'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded');

CREATE UNIQUE INDEX uq_memories_agent_dedupe
    ON memories (principal_id, content_sha256)
    WHERE owner_kind = 'agent'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded');

CREATE UNIQUE INDEX uq_memories_agent_user_dedupe
    ON memories (principal_id, subject_user_id, content_sha256)
    WHERE owner_kind = 'agent_user'
      AND deleted_at IS NULL
      AND lifecycle_state NOT IN ('invalidated', 'superseded');

-- TTL / decay columns for task-1917. All nullable: V267 has no historical fact that could
-- justify inventing a validity window, and "no declared window" must stay distinguishable from
-- "valid from the epoch".
ALTER TABLE memories
    ADD COLUMN valid_from        TIMESTAMPTZ,
    ADD COLUMN valid_to          TIMESTAMPTZ,
    ADD COLUMN expires_at        TIMESTAMPTZ,
    ADD COLUMN decay_class       VARCHAR(16)
        CHECK (decay_class IS NULL OR decay_class IN ('none', 'slow', 'normal', 'fast')),
    ADD COLUMN last_accessed_at  TIMESTAMPTZ,
    ADD COLUMN access_count      BIGINT NOT NULL DEFAULT 0
        CHECK (access_count >= 0);

-- A declared window must be coherent; NULL means "not declared" on either side.
ALTER TABLE memories
    ADD CONSTRAINT ck_memories_validity_window
        CHECK (valid_from IS NULL OR valid_to IS NULL OR valid_to >= valid_from);

-- Sensitive-class gate for task-1931. `memory_kind` defaults to `general` because every V267
-- row was written before the column existed and none of them carries a reviewed classification;
-- the D-2009 "no inferred backfill" rule forbids guessing a sensitive kind. `injectable` defaults
-- to true to preserve the current injection semantics (active rows are injected today); the
-- sensitive kinds are filtered by task-1931's gate, not by a non-injectable default here.
ALTER TABLE memories
    ADD COLUMN memory_kind VARCHAR(16) NOT NULL DEFAULT 'general'
        CHECK (memory_kind IN ('general', 'credential', 'permission', 'identity', 'private_note')),
    ADD COLUMN injectable  BOOLEAN NOT NULL DEFAULT true;

COMMENT ON COLUMN memories.decay_class IS
    'task-2050/task-1917: bounded decay class; NULL = no decay policy declared.';
COMMENT ON COLUMN memories.memory_kind IS
    'task-2050/task-1931: general by default (no inferred sensitive classification); credential|permission|identity|private_note require the injection gate.';
COMMENT ON COLUMN memories.injectable IS
    'task-2050/task-1931: explicit injection marker; defaults true to preserve current active-row injection semantics.';
