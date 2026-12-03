CREATE TABLE scratchpad_notes (
    id uuid PRIMARY KEY,
    owner_principal_type varchar(24) NOT NULL
        CHECK (owner_principal_type IN ('user', 'agent_principal')),
    owner_principal_id uuid NOT NULL,
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    scope varchar(16) NOT NULL DEFAULT 'private' CHECK (scope = 'private'),
    title varchar(200) NOT NULL,
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 8000),
    refs jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(refs) = 'array'),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX idx_scratchpad_owner_workspace_updated
    ON scratchpad_notes (owner_principal_type, owner_principal_id, workspace_id, updated_at DESC);

CREATE INDEX idx_scratchpad_expiry
    ON scratchpad_notes (expires_at);

ALTER TABLE scratchpad_notes ENABLE ROW LEVEL SECURITY;
ALTER TABLE scratchpad_notes FORCE ROW LEVEL SECURITY;

CREATE POLICY scratchpad_notes_workspace_isolation
    ON scratchpad_notes
    USING (
        workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
    )
    WITH CHECK (
        workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
    );

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scratchpad_notes TO xihe_cp_app';
    END IF;
END
$$;

INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:scratchpad.self_manage', '*'),
    ('00000000-0000-4000-8000-000000000002', 'action:scratchpad.self_manage', '*'),
    ('00000000-0000-4000-8000-000000000003', 'action:scratchpad.self_manage', '*'),
    ('00000000-0000-4000-8000-000000000008', 'action:scratchpad.self_manage', '*'),
    ('00000000-0000-4000-8000-000000000001', 'action:scratchpad.admin_read', '*')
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
WHERE rp.action_class IN ('action:scratchpad.self_manage', 'action:scratchpad.admin_read')
  AND b.role_id IN (
      '00000000-0000-4000-8000-000000000001',
      '00000000-0000-4000-8000-000000000002',
      '00000000-0000-4000-8000-000000000003',
      '00000000-0000-4000-8000-000000000008')
  AND (rp.action_class <> 'action:scratchpad.admin_read'
       OR b.role_id = '00000000-0000-4000-8000-000000000001')
  AND NOT EXISTS (
      SELECT 1
      FROM grants g
      WHERE g.subject_type = b.subject_type
        AND g.subject_id = b.subject_id
        AND g.scope_type = b.scope_type
        AND g.scope_id IS NOT DISTINCT FROM b.scope_id
        AND g.permissions->0->>'actionClass' = rp.action_class);
