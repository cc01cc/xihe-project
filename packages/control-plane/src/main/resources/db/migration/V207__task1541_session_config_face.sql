-- V207 (task-1541 / DEV-017 第五步): the session-config face — its write atom and its declared units.
--
-- Scope of this migration: the AUTHORIZATION face only ("who may rewrite one session's frozen
-- configuration") plus the unit half of the meta bounds the same card adds to
-- `GET /api/v1/config/{domain}/meta`. Reading is owned by the session read guard (owner or invited
-- human); the write asks the same guard for ownership first, so a session's creator needs no atom at all
-- (task-1528 established `role=OWNER` on the participant row). The atom only widens the write face
-- to workspace administrators who are NOT that session's creator; a second owner switch is
-- deliberately not introduced.
--
-- Number allocation (checks at implementation time, 2026-11-28): develop tree max = V203
-- (V204/V205/V206 were claimed by cards 1521/1522/1533 but are not on disk); V207 is the first
-- contiguous free number after the allocated band, and it is not reserved by any card.
--
-- Default grant set (the ruling this migration implements): WS_OWNER + WS_EDITOR yes, WS_VIEWER no
-- ("a read-only member cannot change the configuration"). ADMIN is included to preserve the fixed
-- instance-administrator set, not as extra privilege; a custom role that carries the atom and not a
-- role binding stays refused, which is why ADMIN gets its own seed row. SUPER_ADMIN holds every
-- action atom by definition (superAdminAtoms() derives from PermissionAtomCatalog.actionAtoms()), so
-- its rows are the mirror mandate of DefaultSetMigrationParityTest.
--
-- Atom catalog side (same batch, or DefaultSetMigrationParityTest goes red): ToolFaceRegistry's
-- constant, PermissionAtomCatalog ACTION_ATOM_NAMES, PermissionAtomLabels, SystemGrantPresetCatalog
-- ADMIN / WS_OWNER / WS_EDITOR seeds.
--
-- Shape note (measured, 2026-11-28): this file first copied V178/V157 verbatim and failed on a
-- fresh database with `relation "role_permissions" does not exist`. V182__task832_grant_preset_rename
-- renamed roles → grant_presets, role_permissions → grant_preset_atoms, role_bindings →
-- grant_preset_bindings, and V186 narrowed ck_grants_source to a closed set that no longer contains
-- 'role'. V157/V178 predate both, so their shape is unusable here; V187 is the post-rename template.
-- The file was edited **in place** rather than patched by a new V2xx: no database ever applied V207
-- (Flyway aborts before recording a failed version), so a follow-up migration would only add a step
-- that every fresh database has to walk through and leave V207 broken forever. Same ruling task-1532
-- recorded for V199 (evidence/2026-11-28-mcp-budget-fk: 「不新增 V2xx 补丁」).

-- ---------------------------------------------------------------------------------------------
-- 1) Preset-atom seeds (4 rows). Form follows V187 (post-rename table names).
-- ---------------------------------------------------------------------------------------------
INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern) VALUES
    ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_SESSION_CONFIG', '*'),  -- SUPER_ADMIN
    ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_SESSION_CONFIG', '*'),  -- ADMIN
    ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_SESSION_CONFIG', '*'),  -- WS_OWNER
    ('00000000-0000-4000-8000-000000000005', 'action:MANAGE_SESSION_CONFIG', '*')   -- WS_EDITOR
ON CONFLICT (role_id, action_class, resource_pattern) DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 2) Grantees that already exist: a seed row alone does not materialize grants for members bound
--    before this migration, so existing holders would be refused until something re-materialized
--    them. Shape follows V187:16-46 (source 'assigned', the atom's resource carried in the
--    permission object, scope taken from the binding). DISTINCT ON collapses a subject holding two
--    of the four presets in the same scope; the source='role' filter V157/V178 used is gone because
--    V186 removed that value from ck_grants_source.
--    origin_preset_id stays NULL exactly as V187 leaves it: an unattributed import group is the
--    established backfill shape, and PresetGrantMaterializer realigns the row on any later binding
--    change (it reconciles per import group, and the NULL arm degenerates to the (scope, atom) key).
-- ---------------------------------------------------------------------------------------------
INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id, permissions, source,
                    scope_type, scope_id, read_state)
SELECT DISTINCT ON (b.subject_type, b.subject_id, b.scope_type, b.scope_id)
       gen_random_uuid(),
       CASE WHEN b.granted_by IS NULL THEN NULL ELSE 'user' END,
       b.granted_by,
       b.subject_type, b.subject_id,
       jsonb_build_array(jsonb_build_object('actionClass', 'action:MANAGE_SESSION_CONFIG',
                                            'resource', '*')),
       'assigned', b.scope_type, b.scope_id, 'read'
FROM grant_preset_bindings b
JOIN grant_preset_atoms rp ON rp.role_id = b.role_id
WHERE rp.action_class = 'action:MANAGE_SESSION_CONFIG'
  AND b.role_id IN ('00000000-0000-4000-8000-000000000001',  -- SUPER_ADMIN
                    '00000000-0000-4000-8000-000000000002',  -- ADMIN
                    '00000000-0000-4000-8000-000000000004',  -- WS_OWNER
                    '00000000-0000-4000-8000-000000000005')  -- WS_EDITOR
  AND NOT EXISTS (
      SELECT 1 FROM grants g
      WHERE g.subject_type = b.subject_type
        AND g.subject_id = b.subject_id
        AND g.scope_type = b.scope_type
        AND g.scope_id IS NOT DISTINCT FROM b.scope_id
        AND g.permissions->0->>'actionClass' = rp.action_class);

-- ---------------------------------------------------------------------------------------------
-- 3) Declared units (task-1541 requirement 3: meta must carry per-key min/max/unit).
--
--    min/max already live in `config_keys.constraint`; `unit` is the member that was never needed
--    while nothing read it. It is added here as a **constraint member**, not as an eighth column:
--    the seven-column contract of DEV-017 §2 stays closed (D-1953 — no silent schema drift), and
--    `constraint` is exactly the "how to validate and present this value" column.
--    ConfigKeyValueValidator.CONSTRAINT_FIELDS gains `unit` in the same batch; without that,
--    ConfigKeyRegistry would reject these rows at startup with "unknown constraint field unit".
--
--    Only keys whose unit is a **fact of the key itself** get one. A unit is not derived from a
--    name pattern by the UI (that is inference, which the card forbids); it is declared here, and
--    a key without it renders no unit. Count-shaped keys (topK, chunkSize, keepRecentMessages,
--    loopWindowSize, *Depth) are deliberately left unlabelled: "5" needs no unit, and inventing
--    one per row is the second source of noise this table keeps out.
-- ---------------------------------------------------------------------------------------------
UPDATE config_keys AS k
SET "constraint" = k."constraint" || v.unit::jsonb
FROM (VALUES
    ('agent-config.systemToolTimeoutS',              '{"unit":"s"}'),
    ('agent-config.runMaxElapsedSeconds',            '{"unit":"s"}'),
    ('agent-config.runMaxElapsedSecondsCeiling',     '{"unit":"s"}'),
    ('job-policy.defaultTimeoutSecs',                '{"unit":"s"}'),
    ('job-policy.maxTimeoutSecs',                    '{"unit":"s"}'),
    ('model-config.defaults.summaryTimeoutMs',       '{"unit":"ms"}'),
    ('agent-config.toolOutputLimitBytes',            '{"unit":"B"}'),
    ('model-config.defaults.agentsMdMaxBytes',       '{"unit":"B"}'),
    ('model-config.defaults.envMaxBytes',            '{"unit":"B"}'),
    ('agent-config.runMaxTokens',                    '{"unit":"token"}'),
    ('agent-config.runMaxTokensCeiling',             '{"unit":"token"}'),
    ('model-config.defaults.maxInputTokens',         '{"unit":"token"}'),
    ('model-config.defaults.pruneWindowChars',       '{"unit":"char"}'),
    ('model-config.defaults.softThresholdPct',       '{"unit":"ratio"}'),
    ('model-config.defaults.hardThresholdPct',       '{"unit":"ratio"}'),
    ('model-config.defaults.recoveryBand',           '{"unit":"ratio"}')
) AS v(key, unit)
WHERE k."key" = v.key;
