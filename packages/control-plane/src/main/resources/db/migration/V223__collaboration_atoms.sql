-- task-1695: collaboration action atoms and their default grants.
--
-- Workspace tasks are a non-viewer workspace write face. Announcement publishing follows the same
-- owner/editor split. Decision proposal is available to every account and agent; making a decision
-- effective is human administration (WS_OWNER + ADMIN), never an agent default. Calendar writes are
-- personal by default, with the workspace roles carrying them when an occurrence names a workspace.

INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:ANNOUNCEMENT_PUBLISH', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:ANNOUNCEMENT_PUBLISH', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:ANNOUNCEMENT_PUBLISH', '*'),
    ('00000000-0000-4000-8000-000000000005', 'action:ANNOUNCEMENT_PUBLISH', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:DECISION_PROPOSE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:DECISION_PROPOSE', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:DECISION_PROPOSE', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:DECISION_PROPOSE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:DECISION_PROPOSE', '*'),
    ('00000000-0000-4000-8000-000000000005', 'action:DECISION_PROPOSE', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:DECISION_EFFECTIVE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:DECISION_EFFECTIVE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:DECISION_EFFECTIVE', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:WORKSPACE_TASK_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:WORKSPACE_TASK_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:WORKSPACE_TASK_MANAGE', '*'),
    ('00000000-0000-4000-8000-000000000005', 'action:WORKSPACE_TASK_MANAGE', '*'),

    ('00000000-0000-4000-8000-000000000001', 'action:CALENDAR_WRITE', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:CALENDAR_WRITE', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:CALENDAR_WRITE', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:CALENDAR_WRITE', '*'),
    ('00000000-0000-4000-8000-000000000004', 'action:CALENDAR_WRITE', '*'),
    ('00000000-0000-4000-8000-000000000005', 'action:CALENDAR_WRITE', '*')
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
        'action:ANNOUNCEMENT_PUBLISH',
        'action:DECISION_PROPOSE',
        'action:DECISION_EFFECTIVE',
        'action:WORKSPACE_TASK_MANAGE',
        'action:CALENDAR_WRITE')
  AND b.role_id IN (
        '00000000-0000-4000-8000-000000000001',
        '00000000-0000-4000-8000-000000000002',
        '00000000-0000-4000-8000-000000000003',
        '00000000-0000-4000-8000-000000000004',
        '00000000-0000-4000-8000-000000000005',
        '00000000-0000-4000-8000-000000000008')
  AND NOT EXISTS (
      SELECT 1
      FROM grants g
      WHERE g.subject_type = b.subject_type
        AND g.subject_id = b.subject_id
        AND g.scope_type = b.scope_type
        AND g.scope_id IS NOT DISTINCT FROM b.scope_id
        AND g.permissions->0->>'actionClass' = rp.action_class);
