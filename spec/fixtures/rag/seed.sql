-- RAG persistence fixture for an isolated PostgreSQL 17 + pgvector database.
-- Run only after V235 has created document_chunks. Never run against a live instance.
--
-- The fixture intentionally inserts only document_chunks. Workspace, user and
-- profile identities are canonical JSON values consumed by the conformance runner;
-- they are not copied into a second production schema here.

BEGIN;
SELECT set_config('app.workspace_id', '11111111-1111-4111-8111-111111111111', true);

INSERT INTO document_chunks (
    id, content, embedding, metadata, workspace_id,
    connection_owner_type, connection_owner_id, provider_connection_id,
    api_type_id, api_type_version, model_id, dimension, doc_id, filename
) VALUES (
    'c1111111-1111-4111-8111-111111111111',
    'Alpha launch checklist: verify the release gate and publish the notes.',
    ARRAY(
        SELECT CASE WHEN i = 0 THEN 1.0::real ELSE 0.0::real END
        FROM generate_series(0, 767) AS i
    )::vector,
    '{"fixture":"rag-persistence-v1","ordinal":0}'::jsonb,
    '11111111-1111-4111-8111-111111111111',
    'WORKSPACE',
    '11111111-1111-4111-8111-111111111111',
    'a1111111-1111-4111-8111-111111111111',
    'dashscope-multimodal-embedding',
    1,
    'tongyi-embedding-vision-flash-2026-03-06',
    768,
    'd1111111-1111-4111-8111-111111111111',
    'alpha-launch.md'
) ON CONFLICT (id) DO NOTHING;

INSERT INTO document_chunks (
    id, content, embedding, metadata, workspace_id,
    connection_owner_type, connection_owner_id, provider_connection_id,
    api_type_id, api_type_version, model_id, dimension, doc_id, filename
) VALUES (
    'c1111111-1111-4111-8111-111111111112',
    'Alpha launch owner: Alice. The rollout is approved for the next window.',
    ARRAY(
        SELECT CASE WHEN i = 1 THEN 1.0::real ELSE 0.0::real END
        FROM generate_series(0, 767) AS i
    )::vector,
    '{"fixture":"rag-persistence-v1","ordinal":1}'::jsonb,
    '11111111-1111-4111-8111-111111111111',
    'WORKSPACE',
    '11111111-1111-4111-8111-111111111111',
    'a1111111-1111-4111-8111-111111111111',
    'dashscope-multimodal-embedding',
    1,
    'tongyi-embedding-vision-flash-2026-03-06',
    768,
    'd1111111-1111-4111-8111-111111111111',
    'alpha-launch.md'
) ON CONFLICT (id) DO NOTHING;

COMMIT;

BEGIN;
SELECT set_config('app.workspace_id', '22222222-2222-4222-8222-222222222222', true);

INSERT INTO document_chunks (
    id, content, embedding, metadata, workspace_id,
    connection_owner_type, connection_owner_id, provider_connection_id,
    api_type_id, api_type_version, model_id, dimension, doc_id, filename
) VALUES (
    'c2222222-2222-4222-8222-222222222221',
    'Beta incident notes: the rollback was completed by Bob.',
    ARRAY(
        SELECT CASE WHEN i = 0 THEN 1.0::real ELSE 0.0::real END
        FROM generate_series(0, 767) AS i
    )::vector,
    '{"fixture":"rag-persistence-v1","ordinal":0}'::jsonb,
    '22222222-2222-4222-8222-222222222222',
    'WORKSPACE',
    '22222222-2222-4222-8222-222222222222',
    'b2222222-2222-4222-8222-222222222222',
    'dashscope-multimodal-embedding',
    1,
    'tongyi-embedding-vision-flash-2026-03-06',
    768,
    'd2222222-2222-4222-8222-222222222222',
    'beta-incident.md'
) ON CONFLICT (id) DO NOTHING;

INSERT INTO document_chunks (
    id, content, embedding, metadata, workspace_id,
    connection_owner_type, connection_owner_id, provider_connection_id,
    api_type_id, api_type_version, model_id, dimension, doc_id, filename
) VALUES (
    'c2222222-2222-4222-8222-222222222222',
    'Beta incident follow-up: add the missing regression test.',
    ARRAY(
        SELECT CASE WHEN i = 1 THEN 1.0::real ELSE 0.0::real END
        FROM generate_series(0, 767) AS i
    )::vector,
    '{"fixture":"rag-persistence-v1","ordinal":1}'::jsonb,
    '22222222-2222-4222-8222-222222222222',
    'WORKSPACE',
    '22222222-2222-4222-8222-222222222222',
    'b2222222-2222-4222-8222-222222222222',
    'dashscope-multimodal-embedding',
    1,
    'tongyi-embedding-vision-flash-2026-03-06',
    768,
    'd2222222-2222-4222-8222-222222222222',
    'beta-incident.md'
) ON CONFLICT (id) DO NOTHING;

COMMIT;

-- Alpha context sees exactly its two chunks.
BEGIN;
SELECT set_config('app.workspace_id', '11111111-1111-4111-8111-111111111111', true);
SELECT count(*) AS alpha_visible_chunks FROM document_chunks;
COMMIT;

-- Beta context sees exactly its two chunks; alpha rows are invisible.
BEGIN;
SELECT set_config('app.workspace_id', '22222222-2222-4222-8222-222222222222', true);
SELECT count(*) AS beta_visible_chunks FROM document_chunks;
COMMIT;
