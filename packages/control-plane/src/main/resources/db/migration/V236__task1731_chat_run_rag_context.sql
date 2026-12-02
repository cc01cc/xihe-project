-- task-1731: freeze the CP-retrieved RAG context on the Run.
--
-- Retrieval runs once, before the first Agent dispatch. The stored document is
-- the only source the dispatch payload may read, so a restart or a second
-- dispatch cannot silently re-query a different knowledge base state.
-- NULL means "this Run was admitted before task-1731 and never froze RAG".

ALTER TABLE chat_runs ADD COLUMN rag_context jsonb;

COMMENT ON COLUMN chat_runs.rag_context IS
    'task-1731: CP-frozen RAG retrieval (version/workspace/profile/state/matches/text); NULL means not captured';
