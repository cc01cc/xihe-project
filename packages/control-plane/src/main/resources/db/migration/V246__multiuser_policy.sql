-- MULTIUSER-001: the instance-scope multiuser policy.
--
-- Five declared keys, all defaulting to 0 = unlimited so the declaration adds an observable
-- policy without changing current behaviour. The values are read through ConfigService, which is
-- the single config source; there is no second usage ledger table.
--
-- Layering: instance only. These are deployment-level caps (how many accounts/workspaces/sessions
-- one instance may hold), not workspace-tunable knobs. A workspace owner cannot raise their own
-- instance quota.

INSERT INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only
) VALUES
    ('multiuser-policy.maxUsers', 'int', '0'::jsonb,
        '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('multiuser-policy.maxWorkspacesPerUser', 'int', '0'::jsonb,
        '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('multiuser-policy.maxActiveSessionsPerUser', 'int', '0'::jsonb,
        '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('multiuser-policy.maxBlobBytesPerUser', 'int', '0'::jsonb,
        '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('multiuser-policy.maxHarnessImportBytesPerUser', 'int', '0'::jsonb,
        '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false);
