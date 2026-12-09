-- task-2207: the Session grant layer.
--
-- Five-layer model (instance hard bounds -> workspace pool/defaults -> Agent template baseline ->
-- Session grant -> Run frozen snapshot). This migration adds the two durable halves:
--
--   session_grants   one row per Session: the Session's own narrowing of the workspace pool.
--   chat_run_grants  one row per Run: the exact grant document the Run was admitted with.
--
-- NULL and '[]' are different facts and are stored as such:
--   NULL   = inherit the layer above (workspace pool / bound skills / permission-narrowed credentials)
--   []     = the Session explicitly grants nothing
--   [..]   = the Session's concrete selection
--
-- Column notes:
--   mcp_servers   instance registry server NAMES (the workspace pool is name-keyed)
--   tool_names    issued MCP tool names (post-rewrite), narrowing within the selected servers
--   skill_ids     skill definition UUIDs
--   credential_ids credential UUIDs

CREATE TABLE session_grants (
    session_id     UUID         PRIMARY KEY,
    revision       BIGINT       NOT NULL DEFAULT 1,
    mcp_servers    JSONB,
    tool_names     JSONB,
    skill_ids      JSONB,
    credential_ids JSONB,
    updated_by     UUID,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_session_grants_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT ck_session_grants_revision CHECK (revision >= 1),
    CONSTRAINT ck_session_grants_mcp_servers CHECK (mcp_servers IS NULL OR jsonb_typeof(mcp_servers) = 'array'),
    CONSTRAINT ck_session_grants_tool_names CHECK (tool_names IS NULL OR jsonb_typeof(tool_names) = 'array'),
    CONSTRAINT ck_session_grants_skill_ids CHECK (skill_ids IS NULL OR jsonb_typeof(skill_ids) = 'array'),
    CONSTRAINT ck_session_grants_credential_ids CHECK (credential_ids IS NULL OR jsonb_typeof(credential_ids) = 'array')
);

COMMENT ON TABLE session_grants IS
    'task-2207: the Session''s own grant (narrowing only); NULL=inherit, []=none';

CREATE TABLE chat_run_grants (
    run_id     UUID         PRIMARY KEY,
    session_id UUID         NOT NULL,
    revision   BIGINT       NOT NULL,
    grant_document JSONB    NOT NULL,
    frozen_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_chat_run_grants_run
        FOREIGN KEY (run_id) REFERENCES chat_runs (id) ON DELETE CASCADE,
    CONSTRAINT fk_chat_run_grants_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT ck_chat_run_grants_document CHECK (jsonb_typeof(grant_document) = 'object')
);

CREATE INDEX idx_chat_run_grants_session ON chat_run_grants (session_id);

COMMENT ON TABLE chat_run_grants IS
    'task-2207: the grant document frozen at admission; runtime reads this, never the live Session';

-- ---------------------------------------------------------------------------------------------
-- Session configuration surface closure (task-2206 / task-2207).
--
-- These keys are creation-time templates, runtime facts owned by another column, or keys the
-- runtime never reads from the Session snapshot. Keeping them editable in the Session config face
-- is the "saved but does not take effect" defect this batch removes.
-- ---------------------------------------------------------------------------------------------
UPDATE config_keys
   SET session_surface = FALSE,
       session_overridable = FALSE
 WHERE "key" IN (
     'approval-policy.mode',
     'approval-policy.askActionClasses',
     'context-templates.defaultTemplate',
     'context-templates.providerModelDefaults',
     'context-templates.templates',
     'context-templates.userDefault',
     'agent-config.defaultAgentPrincipalId',
     'agent-config.defaultParticipants',
     'agent-config.presets',
     'agent-config.templates',
     'model-config.templates',
     'model-config.connectionDefaultTemplates',
     'model-config.providerModelBindings'
 );

-- RAG parameters are instance/user policy; the Run's retrieval reads them through ConfigService,
-- never through the Session snapshot.
UPDATE config_keys
   SET session_surface = FALSE,
       session_overridable = FALSE
 WHERE "key" LIKE 'rag.%';

-- Old desired values for these keys must not survive the declaration change: a stored override with
-- no writable face is exactly the "saved but never effective" shape this batch removes.
DELETE FROM session_config_overrides
 WHERE config_key IN (
     'approval-policy.mode',
     'approval-policy.askActionClasses',
     'context-templates.defaultTemplate',
     'context-templates.providerModelDefaults',
     'context-templates.templates',
     'context-templates.userDefault',
     'agent-config.defaultAgentPrincipalId',
     'agent-config.defaultParticipants',
     'agent-config.presets',
     'agent-config.templates',
     'model-config.templates',
     'model-config.connectionDefaultTemplates',
     'model-config.providerModelBindings'
 ) OR config_key LIKE 'rag.%';

-- Existing frozen snapshots: drop the same keys from values / bounds / effectiveBounds. The
-- snapshot digest is a client precondition token, not a content hash, so it is deliberately left
-- untouched (recomputing it here would break an in-flight PATCH's If-Match).
UPDATE sessions
   SET config_snapshot = jsonb_set(
           jsonb_set(
               jsonb_set(config_snapshot,
                         '{values}',
                         (SELECT COALESCE(jsonb_object_agg(key, value), '{}'::jsonb)
                            FROM jsonb_each(config_snapshot->'values')
                           WHERE key NOT IN (
                               'approval-policy.mode',
                               'approval-policy.askActionClasses',
                               'context-templates.defaultTemplate',
                               'context-templates.providerModelDefaults',
                               'context-templates.templates',
                               'context-templates.userDefault',
                               'agent-config.defaultAgentPrincipalId',
                               'agent-config.defaultParticipants',
                               'agent-config.presets',
                               'agent-config.templates',
                               'model-config.templates',
                               'model-config.connectionDefaultTemplates',
                               'model-config.providerModelBindings'
                           ) AND key NOT LIKE 'rag.%'), true),
               '{bounds}',
               (SELECT COALESCE(jsonb_object_agg(key, value), '{}'::jsonb)
                  FROM jsonb_each(config_snapshot->'bounds')
                 WHERE key NOT IN (
                     'approval-policy.mode',
                     'approval-policy.askActionClasses',
                     'context-templates.defaultTemplate',
                     'context-templates.providerModelDefaults',
                     'context-templates.templates',
                     'context-templates.userDefault',
                     'agent-config.defaultAgentPrincipalId',
                     'agent-config.defaultParticipants',
                     'agent-config.presets',
                     'agent-config.templates',
                     'model-config.templates',
                     'model-config.connectionDefaultTemplates',
                     'model-config.providerModelBindings'
                 ) AND key NOT LIKE 'rag.%'), true),
               '{effectiveBounds}',
               (SELECT COALESCE(jsonb_object_agg(key, value), '{}'::jsonb)
                  FROM jsonb_each(config_snapshot->'effectiveBounds')
                 WHERE key NOT IN (
                     'approval-policy.mode',
                     'approval-policy.askActionClasses',
                     'context-templates.defaultTemplate',
                     'context-templates.providerModelDefaults',
                     'context-templates.templates',
                     'context-templates.userDefault',
                     'agent-config.defaultAgentPrincipalId',
                     'agent-config.defaultParticipants',
                     'agent-config.presets',
                     'agent-config.templates',
                     'model-config.templates',
                     'model-config.connectionDefaultTemplates',
                     'model-config.providerModelBindings'
                 ) AND key NOT LIKE 'rag.%'), true)
 WHERE config_snapshot IS NOT NULL
   AND jsonb_typeof(config_snapshot->'values') = 'object';
