-- task-2090: context source hashes are rebuildable cache rows scoped to one
-- declared root. The old rows have no root identity, so they can only have
-- represented the legacy workspace-wide read; discard them instead of guessing.
DELETE FROM context_source_hashes;

ALTER TABLE context_source_hashes
    DROP CONSTRAINT uq_context_source_hashes_workspace_source;

ALTER TABLE context_source_hashes
    ADD COLUMN root_id UUID NOT NULL;

ALTER TABLE context_source_hashes
    ADD CONSTRAINT uq_context_source_hashes_workspace_root_source
    UNIQUE (workspace_id, root_id, source_key);

COMMENT ON COLUMN context_source_hashes.root_id IS
    'Declared workspace root whose source read produced this hash; no primary-root fallback.';
