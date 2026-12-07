-- task-1840: separate imported-history search from body read.
--
-- The catalog and agent reader already apply workspace + viewer-principal visibility. Both atoms
-- therefore join the ordinary USER and AGENT_USER defaults; ADMIN inherits USER, and SUPER_ADMIN
-- mirrors the whole action vocabulary. Workspace roles stay untouched because the instance USER
-- grant already reaches every workspace the subject can access.
--
-- Search is metadata-only. Read is the explicit body-injection face and remains separately
-- revocable. Existing subjects with USER/ADMIN/AGENT_USER bindings are backfilled once per atom.

INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:harness_history.search', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:harness_history.search', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:harness_history.search', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:harness_history.search', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:harness_history.read', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:harness_history.read', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:harness_history.read', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:harness_history.read', '*')
ON CONFLICT (role_id, action_class, resource_pattern) DO NOTHING;

INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id, permissions, source,
                    scope_type, scope_id, read_state)
SELECT DISTINCT ON (b.subject_type, b.subject_id, b.scope_type, b.scope_id, rp.action_class)
       gen_random_uuid(),
       CASE WHEN b.granted_by IS NULL THEN NULL ELSE 'user' END,
       b.granted_by,
       b.subject_type,
       b.subject_id,
       jsonb_build_array(jsonb_build_object('actionClass', rp.action_class, 'resource', '*')),
       'assigned',
       b.scope_type,
       b.scope_id,
       'read'
FROM grant_preset_bindings b
JOIN grant_preset_atoms rp ON rp.role_id = b.role_id
WHERE rp.action_class IN (
        'action:harness_history.search',
        'action:harness_history.read')
  AND b.role_id IN (
      '00000000-0000-4000-8000-000000000001',
      '00000000-0000-4000-8000-000000000002',
      '00000000-0000-4000-8000-000000000003',
      '00000000-0000-4000-8000-000000000008')
  AND NOT EXISTS (
      SELECT 1
      FROM grants g
      WHERE g.subject_type = b.subject_type
        AND g.subject_id = b.subject_id
        AND g.scope_type = b.scope_type
        AND g.scope_id IS NOT DISTINCT FROM b.scope_id
        AND g.permissions->0->>'actionClass' = rp.action_class);
