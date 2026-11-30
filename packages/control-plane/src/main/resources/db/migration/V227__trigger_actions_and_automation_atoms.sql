-- task-1708: the two automation management atoms and their default role rows.
--
-- SELF_MANAGE is the per-owner face used by the subscription HTTP CRUD. MANAGE is the workspace
-- face and is deliberately absent from AGENT_USER: an agent is a grantee, not an administrator of
-- other owners' subscriptions. Both atoms are appended to the persisted vocabulary; existing role
-- rows are preserved.

INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:AUTOMATION_SELF_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AUTOMATION_SELF_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:AUTOMATION_SELF_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:AUTOMATION_SELF_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:AUTOMATION_SELF_MANAGE', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:AUTOMATION_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:AUTOMATION_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:AUTOMATION_MANAGE', '*')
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
        'action:AUTOMATION_SELF_MANAGE',
        'action:AUTOMATION_MANAGE')
  AND NOT EXISTS (
      SELECT 1
      FROM grants g
      WHERE g.subject_type = b.subject_type
        AND g.subject_id = b.subject_id
        AND g.scope_type = b.scope_type
        AND g.scope_id IS NOT DISTINCT FROM b.scope_id
        AND g.permissions->0->>'actionClass' = rp.action_class);
