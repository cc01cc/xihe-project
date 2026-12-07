-- task-2007: a deleted provenance row must not leave an injectable memory behind.
--
-- The service entry (AgentMemoryService#invalidateReferencedMemories) covers application paths
-- that know a source disappeared. These triggers close the raw-SQL gap recorded by task-1919:
-- deleting a memory_refs row directly, deleting its session, or deleting its run must still move
-- the parent memory to the terminal `invalidated` state. They deliberately do not create an audit
-- row; the service entry owns the actor/reason trail, and an automatic cascade has no authenticated
-- actor to attribute it to.
--
-- The update also unpins the row because V267 requires pinned => active. Existing invalidated /
-- superseded rows are left alone, so multiple refs of one memory produce one transition, not a
-- repeated rewrite.

CREATE OR REPLACE FUNCTION xihe_memory_refs_invalidate_memory(target_memory_id uuid)
RETURNS void
LANGUAGE plpgsql
AS $$
BEGIN
    UPDATE memories
       SET lifecycle_state = 'invalidated',
           pinned = false,
           pinned_by = NULL,
           updated_at = now()
     WHERE id = target_memory_id
       AND deleted_at IS NULL
       AND lifecycle_state NOT IN ('invalidated', 'superseded');
END;
$$;

CREATE OR REPLACE FUNCTION xihe_memory_refs_invalidate_memory_on_ref_delete()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(OLD.memory_id);
    RETURN OLD;
END;
$$;

CREATE TRIGGER trg_memory_refs_invalidate_memory
BEFORE DELETE ON memory_refs
FOR EACH ROW
EXECUTE FUNCTION xihe_memory_refs_invalidate_memory_on_ref_delete();

-- The two FK coordinates are `ON DELETE SET NULL` (V267), so deleting the session/run row does not
-- delete the memory_refs row and would otherwise silently leave the memory active. Invalidate before
-- the FK action clears the column.
CREATE OR REPLACE FUNCTION xihe_sessions_invalidate_memory_refs()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(r.memory_id)
       FROM memory_refs r
      WHERE r.session_id = OLD.id;
    RETURN OLD;
END;
$$;

CREATE TRIGGER trg_sessions_invalidate_memory_refs
BEFORE DELETE ON sessions
FOR EACH ROW
EXECUTE FUNCTION xihe_sessions_invalidate_memory_refs();

CREATE OR REPLACE FUNCTION xihe_chat_runs_invalidate_memory_refs()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(r.memory_id)
       FROM memory_refs r
      WHERE r.run_id = OLD.id;
    RETURN OLD;
END;
$$;

CREATE TRIGGER trg_chat_runs_invalidate_memory_refs
BEFORE DELETE ON chat_runs
FOR EACH ROW
EXECUTE FUNCTION xihe_chat_runs_invalidate_memory_refs();

COMMENT ON FUNCTION xihe_memory_refs_invalidate_memory(uuid) IS
    'task-2007: invalidate one live memory without deleting it; idempotent across multiple refs.';
