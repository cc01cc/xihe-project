-- task-1709: approval.requested is the hook wire value and its durable advice projection.
--
-- The hook document remains the declaration input. Advice execution reads only
-- trigger_subscriptions; this migration rewrites the retired action-class token, then
-- materializes one advice subscription per (workspace binding, principal, advisor kind).

UPDATE config
SET config_value = replace(config_value, '"approval.ask"', '"approval.requested"')
WHERE domain = 'agent-config'
  AND config_value LIKE '%"approval.ask"%';

UPDATE agent_principals
SET hooks = replace(hooks::text, '"approval.ask"', '"approval.requested"')::jsonb
WHERE hooks IS NOT NULL
  AND hooks::text LIKE '%"approval.ask"%';

UPDATE agent_principals
SET template_snapshot =
        replace(template_snapshot::text, '"approval.ask"', '"approval.requested"')::jsonb
WHERE template_snapshot::text LIKE '%"approval.ask"%';

-- One advice projection per owner and advisor kind. The empty expression also covers legacy
-- manually-created advice rows, so a write race cannot create a second row for the same kind.
CREATE UNIQUE INDEX uq_trigger_subscriptions_advice_owner_kind
    ON trigger_subscriptions (
        workspace_id,
        owner_principal_kind,
        owner_principal_id,
        event_type,
        COALESCE(action_spec ->> 'advisorKind', '')
    )
    WHERE handler_kind = 'advice' AND action_kind = 'advise';

COMMENT ON INDEX uq_trigger_subscriptions_advice_owner_kind IS
    'task-1709: hooks project idempotently to one advice subscription per workspace/owner/kind';

INSERT INTO trigger_subscriptions (
    id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
    filter_json, handler_kind, action_kind, action_spec, enabled, enabled_since,
    revision, created_by_principal_kind, created_by_principal_id
)
SELECT
    gen_random_uuid(),
    wa.workspace_id,
    'agent',
    ap.id,
    'approval.requested',
    '{}'::jsonb,
    'advice',
    'advise',
    jsonb_build_object('advisorKind', kinds.kind),
    TRUE,
    CURRENT_TIMESTAMP,
    0,
    'agent',
    ap.id
FROM agent_principals ap
JOIN workspace_agents wa ON wa.principal_id = ap.id
CROSS JOIN LATERAL (
    SELECT DISTINCT advisor ->> 'kind' AS kind
    FROM jsonb_array_elements(
        CASE
            WHEN jsonb_typeof(ap.hooks -> 'advisors') = 'array'
                THEN ap.hooks -> 'advisors'
            ELSE '[]'::jsonb
        END
    ) AS advisor
    WHERE COALESCE(advisor ->> 'kind', '') <> ''
      AND advisor -> 'on' ? 'approval.requested'
) AS kinds
WHERE ap.disabled_at IS NULL
ON CONFLICT DO NOTHING;

COMMENT ON COLUMN trigger_subscriptions.action_spec IS
    'task-1704/1709: typed action input; advice uses only {"advisorKind":"<kind>"}';
