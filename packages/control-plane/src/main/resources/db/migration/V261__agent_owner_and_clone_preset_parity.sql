-- task-1855 / D-2002 + CLONE ruling: keep the Flyway-only preset projection aligned with the
-- code catalog.
--
-- V247 introduced the Agent Owner field, backfill and trigger, but did not project the new
-- owner atoms into grant_preset_atoms. V187 originally seeded action:clone into every agent
-- preset; the current default set keeps it on AGENT_DELEGATOR (and SUPER_ADMIN) only.
-- The code catalog is the authority; this migration is the SQL projection that
-- DefaultSetMigrationParityTest checks.

INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_READ', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_GOVERNANCE_READ', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_CONFIGURE', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_CONFIGURE', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_STOP', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_LIFECYCLE_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_TRANSFER', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_BREAK_GLASS', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:SPAWN_AGENT', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AGENT_GOVERNANCE_READ', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AGENT_CONFIGURE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AGENT_LIFECYCLE_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AGENT_OWNER_BREAK_GLASS', '*')
ON CONFLICT (role_id, action_class, resource_pattern) DO NOTHING;

DELETE FROM grant_preset_atoms
WHERE action_class = 'action:clone'
  AND role_id IN (
      '00000000-0000-4000-8000-000000000008',  -- AGENT_USER
      '00000000-0000-4000-8000-000000000009',  -- AGENT_READER
      '00000000-0000-4000-8000-000000000010'   -- AGENT_WORKER
  );

-- The historical V187 shipped clone to every agent preset and materialized it into existing
-- bindings. Deleting the preset atom does not rewrite those `grants` rows, and a materialized
-- row carries exactly one atom, so revoke the ordinary-agent clone rows here as well.
--
-- Scope rules:
--   * only single-atom `action:clone` rows of subjects bound to AGENT_USER/READER/WORKER;
--   * `origin_preset_id` NULL is allowed because the historical materialization did not record
--     provenance, but a row attributed to another preset is left alone;
--   * a subject that also holds AGENT_DELEGATOR or SUPER_ADMIN keeps its legitimate clone.
WITH ordinary_agent AS (
    SELECT DISTINCT b.subject_type, b.subject_id, b.scope_type, b.scope_id
    FROM grant_preset_bindings b
    WHERE b.role_id IN (
        '00000000-0000-4000-8000-000000000008',
        '00000000-0000-4000-8000-000000000009',
        '00000000-0000-4000-8000-000000000010'
    )
),
privileged_agent AS (
    SELECT DISTINCT b.subject_type, b.subject_id, b.scope_type, b.scope_id
    FROM grant_preset_bindings b
    JOIN grant_preset_atoms a
      ON a.role_id = b.role_id
     AND a.action_class = 'action:clone'
    WHERE b.role_id IN (
        '00000000-0000-4000-8000-000000000001',
        '00000000-0000-4000-8000-000000000007'
    )
)
DELETE FROM grants g
USING ordinary_agent o
WHERE g.subject_type = o.subject_type
  AND g.subject_id = o.subject_id
  AND g.scope_type = o.scope_type
  AND g.scope_id IS NOT DISTINCT FROM o.scope_id
  AND g.source = 'assigned'
  AND jsonb_typeof(g.permissions) = 'array'
  AND jsonb_array_length(g.permissions) = 1
  AND g.permissions->0->>'actionClass' = 'action:clone'
  AND COALESCE(g.permissions->0->>'resource', '*') = '*'
  AND (g.origin_preset_id IS NULL OR g.origin_preset_id IN (
      '00000000-0000-4000-8000-000000000008',
      '00000000-0000-4000-8000-000000000009',
      '00000000-0000-4000-8000-000000000010'
  ))
  AND NOT EXISTS (
      SELECT 1 FROM privileged_agent p
      WHERE p.subject_type = g.subject_type
        AND p.subject_id = g.subject_id
        AND p.scope_type = g.scope_type
        AND p.scope_id IS NOT DISTINCT FROM g.scope_id
  );
