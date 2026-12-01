-- task-1728: CP owns the RAG data plane.
--
-- The table is created by the migration role, so its owner stays the migrator.
-- Runtime access is authorized by the workspace-scoped RLS policy below; the
-- CP application role must not need ownership, BYPASSRLS, or DDL privileges.

CREATE TABLE document_chunks (
    id                     UUID         PRIMARY KEY,
    content                TEXT         NOT NULL,
    embedding              vector(768)  NOT NULL,
    metadata               JSONB        NOT NULL DEFAULT '{}'::jsonb,
    workspace_id           UUID         NOT NULL,
    connection_owner_type  VARCHAR(16)  NOT NULL,
    connection_owner_id    TEXT         NOT NULL,
    provider_connection_id UUID         NOT NULL,
    api_type_id            TEXT         NOT NULL,
    api_type_version       INTEGER      NOT NULL,
    model_id               TEXT         NOT NULL,
    dimension              INTEGER      NOT NULL,
    doc_id                 UUID         NOT NULL,
    filename               TEXT         NOT NULL,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_document_chunks_owner_type CHECK (
        connection_owner_type IN ('WORKSPACE', 'USER', 'INSTANCE')
    ),
    CONSTRAINT ck_document_chunks_dimension CHECK (dimension = 768),
    CONSTRAINT ck_document_chunks_vector_dims CHECK (vector_dims(embedding) = 768)
);

CREATE INDEX document_chunks_partition_idx
    ON document_chunks (
        workspace_id,
        connection_owner_type,
        connection_owner_id,
        provider_connection_id,
        api_type_id,
        api_type_version,
        model_id,
        dimension,
        doc_id
    );

CREATE INDEX document_chunks_embedding_hnsw_idx
    ON document_chunks USING hnsw (embedding vector_cosine_ops);

ALTER TABLE document_chunks ENABLE ROW LEVEL SECURITY;
ALTER TABLE document_chunks FORCE ROW LEVEL SECURITY;

CREATE POLICY document_chunks_workspace_isolation
    ON document_chunks
    USING (
        workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
    )
    WITH CHECK (
        workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
    );

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE document_chunks TO xihe_cp_app';
    END IF;
END
$$;

COMMENT ON TABLE document_chunks IS
    'task-1728: CP-owned RAG chunks; RLS isolates every operation by app.workspace_id';
COMMENT ON COLUMN document_chunks.metadata IS
    'Non-secret chunk metadata only; never credentials, prompt payloads, or provider responses';
COMMENT ON COLUMN document_chunks.embedding IS
    'Pinned 768-dimensional embedding; HNSW cosine index supports partition-first retrieval';
