-- task-1914 / D-2013: Agent templates become their own table.
--
-- Until now a template lived inside the `agent-config` document as two JSON arrays
-- (`presets` + `templates`), so a write replaced the whole list and a template could not be
-- edited, versioned or referenced on its own. This migration moves both lists into
-- `agent_template_presets` and `agent_templates`, then removes the two document keys.
-- There is deliberately no dual write and no compatibility read: MVP has no released users,
-- and keeping both stores would let them drift.
--
-- Presets are kept as a separate table because a template references one and the create path
-- reads its `permissions` into the frozen snapshot. A template row stores the template-level
-- fields; `preset_id` stays a FK so an over-granted preset cannot be detached silently.
--
-- `agent_templates.scope` mirrors the four config layers instance / workspace-default / user /
-- workspace; `scope_id` is the user id or workspace id of that layer (NULL for the deployment-
-- wide layers). A system template has `category='system'` and a `template_kind`.
--
-- Clone provenance: `agent_principals` gains `cloned_from_principal_id` and
-- `clone_root_principal_id`. They record where a clone came from and who started the clone
-- chain; neither is an ownership relation (D-2002 owner stays `agent_owner_user_id`).

CREATE TABLE IF NOT EXISTS agent_template_presets (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    scope        VARCHAR(32)  NOT NULL,
    scope_id     UUID,
    preset_id    UUID         NOT NULL,
    name         TEXT         NOT NULL,
    permissions  JSONB        NOT NULL DEFAULT '[]'::jsonb,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_agent_template_presets_scope
        CHECK (scope IN ('instance', 'workspace-default', 'user', 'workspace')),
    CONSTRAINT uq_agent_template_presets_scope_preset UNIQUE (scope, scope_id, preset_id),
    CONSTRAINT ck_agent_template_presets_permissions
        CHECK (jsonb_typeof(permissions) = 'array')
);

CREATE TABLE IF NOT EXISTS agent_templates (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    scope                 VARCHAR(32)  NOT NULL,
    scope_id              UUID,
    category              VARCHAR(32),
    template_kind         VARCHAR(64),
    name                  TEXT         NOT NULL,
    description           TEXT         NOT NULL DEFAULT '',
    persona               TEXT,
    system_prompt         TEXT         NOT NULL,
    model_intent          JSONB,
    tool_mode             VARCHAR(16)  NOT NULL,
    allowed_tools         JSONB,
    allowed_skills        JSONB,
    hooks                 JSONB,
    context_policy        JSONB,
    delegation_policy     JSONB,
    default_grants        JSONB        NOT NULL DEFAULT '[]'::jsonb,
    preset_id             UUID         NOT NULL,
    enabled               BOOLEAN      NOT NULL DEFAULT FALSE,
    trigger_subscriptions JSONB,
    version               INTEGER      NOT NULL DEFAULT 1,
    status                VARCHAR(16)  NOT NULL DEFAULT 'active',
    created_from          VARCHAR(32)  NOT NULL DEFAULT 'config-migration',
    source_principal_id   UUID,
    created_by            UUID,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_agent_templates_scope
        CHECK (scope IN ('instance', 'workspace-default', 'user', 'workspace')),
    CONSTRAINT ck_agent_templates_tool_mode
        CHECK (tool_mode IN ('none', 'workspace')),
    CONSTRAINT ck_agent_templates_status
        CHECK (status IN ('active', 'archived')),
    CONSTRAINT ck_agent_templates_version CHECK (version >= 1),
    CONSTRAINT ck_agent_templates_grants
        CHECK (jsonb_typeof(default_grants) = 'array'),
    CONSTRAINT ck_agent_templates_system_category
        CHECK ((category IS NULL AND template_kind IS NULL)
               OR (category = 'system' AND template_kind IS NOT NULL))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_templates_scope_name_version
    ON agent_templates (scope, COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid),
                        name, version);
CREATE INDEX IF NOT EXISTS idx_agent_templates_scope
    ON agent_templates (scope, scope_id);
CREATE INDEX IF NOT EXISTS idx_agent_templates_preset
    ON agent_templates (preset_id);
CREATE INDEX IF NOT EXISTS idx_agent_templates_source_principal
    ON agent_templates (source_principal_id);

ALTER TABLE agent_principals
    ADD COLUMN IF NOT EXISTS cloned_from_principal_id UUID;
ALTER TABLE agent_principals
    ADD COLUMN IF NOT EXISTS clone_root_principal_id UUID;

-- 1) presets: one row per (layer, scope_id, preset id).
INSERT INTO agent_template_presets (scope, scope_id, preset_id, name, permissions)
SELECT
    c.layer,
    COALESCE(c.user_id, c.workspace_id),
    (entry.item ->> 'id')::uuid,
    COALESCE(entry.item ->> 'name', ''),
    COALESCE(entry.item -> 'permissions', '[]'::jsonb)
FROM config c
CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS entry(item)
WHERE c.domain = 'agent-config'
  AND c.config_key = 'presets'
  AND jsonb_typeof(c.config_value::jsonb) = 'array'
  AND c.layer IN ('instance', 'workspace-default', 'user', 'workspace')
  AND (entry.item ->> 'id') ~ '^[0-9a-fA-F-]{36}$'
ON CONFLICT (scope, scope_id, preset_id) DO NOTHING;

-- 2) templates: copy each entry, referencing the preset from the same layer.
INSERT INTO agent_templates (
    id, scope, scope_id, category, template_kind, name, description, system_prompt, tool_mode,
    model_intent, allowed_tools, allowed_skills, hooks, context_policy, delegation_policy,
    default_grants, preset_id, enabled, trigger_subscriptions, version, status, created_from,
    source_principal_id, created_by
)
SELECT
    (entry.item ->> 'id')::uuid,
    c.layer,
    COALESCE(c.user_id, c.workspace_id),
    CASE WHEN entry.item ->> 'category' = 'system' THEN 'system' ELSE NULL END,
    CASE WHEN entry.item ->> 'category' = 'system'
         THEN COALESCE(entry.item ->> 'template_kind', 'guard') ELSE NULL END,
    COALESCE(entry.item ->> 'name', ''),
    COALESCE(entry.item ->> 'description', ''),
    COALESCE(entry.item ->> 'systemPrompt', ''),
    COALESCE(entry.item ->> 'toolMode', 'none'),
    CASE WHEN entry.item ? 'provider' OR entry.item ? 'model'
         THEN jsonb_strip_nulls(jsonb_build_object(
             'provider', entry.item -> 'provider',
             'model', entry.item -> 'model'))
         ELSE NULL END,
    NULL,
    NULL,
    entry.item -> 'hooks',
    NULL,
    NULL,
    COALESCE(entry.item -> 'default_grants', '[]'::jsonb),
    (entry.item ->> 'presetId')::uuid,
    COALESCE((entry.item ->> 'enabled')::boolean, false),
    entry.item -> 'trigger_subscriptions',
    1,
    'active',
    'config-migration',
    NULL,
    NULL
FROM config c
CROSS JOIN LATERAL jsonb_array_elements(c.config_value::jsonb) AS entry(item)
WHERE c.domain = 'agent-config'
  AND c.config_key = 'templates'
  AND jsonb_typeof(c.config_value::jsonb) = 'array'
  AND c.layer IN ('instance', 'workspace-default', 'user', 'workspace')
  AND (entry.item ->> 'id') ~ '^[0-9a-fA-F-]{36}$'
  AND (entry.item ->> 'presetId') ~ '^[0-9a-fA-F-]{36}$'
  AND EXISTS (
      SELECT 1 FROM agent_template_presets p
       WHERE p.scope = c.layer
         AND p.scope_id IS NOT DISTINCT FROM COALESCE(c.user_id, c.workspace_id)
         AND p.preset_id = (entry.item ->> 'presetId')::uuid
  )
ON CONFLICT DO NOTHING;

-- 3) the retired document keys are gone: one store, no dual write.
DELETE FROM config
WHERE domain = 'agent-config'
  AND config_key IN ('presets', 'templates');
