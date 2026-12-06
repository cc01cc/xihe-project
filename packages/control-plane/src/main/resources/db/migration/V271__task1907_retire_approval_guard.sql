-- task-1907 / D-2008: retire the approval guard preset and its advice projection.
--
-- Activity-based scope. The guard was a preset principal + template hook + durable advice
-- subscription. The advisor implementation and the UI block are already gone (abdb64479), so the
-- only remaining product state is:
--   1. the V95/V97 template and preset document (id ...a2 / ...a1) with its "guard" advisor;
--   2. the approval.requested advice subscriptions V228 materialized for every principal whose
--      hooks still declared that kind.
--
-- MVP is unreleased. There is no compatibility layer, no alias, no second read path. The advice
-- channel itself stays: its table, TriggerAdviceService, approval.requested and the generic
-- trigger path remain, and they are the only survivor of this migration.
--
-- Principal rows are not deleted: a principal is durable identity and can be referenced by
-- run/participant rows. The retired template can no longer create one; task-1924 owns the
-- replacement system templates.
--
-- Reversible: re-seed the V95/V97 template and preset documents and re-insert advice subscriptions
-- from the surviving hooks.

-- ---------------------------------------------------------------------------
-- 1) remove the retired template and its preset
-- ---------------------------------------------------------------------------
--
-- The domain is agent-config (V195). config_value is TEXT; trimming operates on the jsonb value.
-- Every other entry is kept byte-identical. When the last entry is removed the key becomes an
-- empty array, which is a valid document state.

UPDATE config
SET config_value = (
    SELECT COALESCE(jsonb_agg(item ORDER BY ordinality), '[]'::jsonb)::text
    FROM jsonb_array_elements(config_value::jsonb) WITH ORDINALITY AS entries(item, ordinality)
    WHERE COALESCE(item ->> 'id', '') <> '00000000-0000-4000-8000-0000000000a2'
)
WHERE layer = 'instance'
  AND domain = 'agent-config'
  AND config_key = 'templates'
  AND jsonb_typeof(config_value::jsonb) = 'array'
  AND EXISTS (
      SELECT 1 FROM jsonb_array_elements(config_value::jsonb) AS entries(item)
      WHERE item ->> 'id' = '00000000-0000-4000-8000-0000000000a2'
  );

UPDATE config
SET config_value = (
    SELECT COALESCE(jsonb_agg(item ORDER BY ordinality), '[]'::jsonb)::text
    FROM jsonb_array_elements(config_value::jsonb) WITH ORDINALITY AS entries(item, ordinality)
    WHERE COALESCE(item ->> 'id', '') <> '00000000-0000-4000-8000-0000000000a1'
)
WHERE layer = 'instance'
  AND domain = 'agent-config'
  AND config_key = 'presets'
  AND jsonb_typeof(config_value::jsonb) = 'array'
  AND EXISTS (
      SELECT 1 FROM jsonb_array_elements(config_value::jsonb) AS entries(item)
      WHERE item ->> 'id' = '00000000-0000-4000-8000-0000000000a1'
  );

-- ---------------------------------------------------------------------------
-- 2) stop projecting the retired hook kind
-- ---------------------------------------------------------------------------
--
-- "guard" was the only approval-guard advisor kind. A non-guard kind that explicitly targets
-- approval.requested is the generic advice channel and is intentionally left in place (task-1911
-- expands the event set later). The surviving hooks are preserved unless they are exactly the
-- retired kind; registrations with other kinds stay readable.

UPDATE agent_principals
SET hooks = jsonb_set(
        hooks,
        '{advisors}',
        (
            SELECT COALESCE(jsonb_agg(advisor ORDER BY ordinality), '[]'::jsonb)
            FROM jsonb_array_elements(hooks -> 'advisors') WITH ORDINALITY AS entries(advisor, ordinality)
            WHERE COALESCE(advisor ->> 'kind', '') <> 'guard'
        )
    ),
    false
)
WHERE hooks IS NOT NULL
  AND jsonb_typeof(hooks -> 'advisors') = 'array'
  AND EXISTS (
      SELECT 1
      FROM jsonb_array_elements(hooks -> 'advisors') AS entries(advisor)
      WHERE advisor ->> 'kind' = 'guard'
  );

-- A hooks document whose only entries were the retired kind no longer declares any subscription.
-- NULL is the shared "no subscriptions" state used by the create path.
UPDATE agent_principals
SET hooks = NULL
WHERE hooks IS NOT NULL
  AND jsonb_typeof(hooks -> 'advisors') = 'array'
  AND jsonb_array_length(hooks -> 'advisors') = 0;

-- Retire the already-materialized guard advice subscriptions. MVP is unreleased, so the
-- retirement is one-shot rather than a disabled tombstone: the guard is a product concept being
-- removed and no generic channel consumes its historical attempts. The FK from deliveries is
-- RESTRICT; deleting the rows explicitly is the same cleanup V268 uses when a retired resource
-- type disappears.

DELETE FROM trigger_deliveries
WHERE subscription_id IN (
    SELECT id
    FROM trigger_subscriptions
    WHERE handler_kind = 'advice'
      AND action_kind = 'advise'
      AND event_type = 'approval.requested'
      AND action_spec ->> 'advisorKind' = 'guard'
);

DELETE FROM trigger_subscriptions
WHERE handler_kind = 'advice'
  AND action_kind = 'advise'
  AND event_type = 'approval.requested'
  AND action_spec ->> 'advisorKind' = 'guard';

COMMENT ON TABLE trigger_subscriptions IS
    'task-1704: closed event catalog, closed filters and fixed typed actions; no class/script/url';
