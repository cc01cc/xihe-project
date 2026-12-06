-- task-1924 / D-2008: seed the four system guard templates and their opt-in subscriptions.
--
-- The domain store is still one row per document key (`agent-config` / `templates` plus `presets`)
-- because task-1914 (the independent `agent_templates` table) has not landed. This migration is
-- therefore the declaration source only: it does not create principals, bind a workspace, or
-- enable anything. The create path copies the template's hooks into a principal and projects one
-- *disabled* subscription per declared event and bound workspace; an explicit lifecycle enable is
-- the opt-in (D-2008: the shared checkout has no second registry and no auto-enabled guard).
--
-- Deterministic ids:
--   presets     ...b1 decision, ...b2 context, ...b3 tool, ...b4 skill
--   templates   ...c1 decision_guard, ...c2 context_guard, ...c3 tool_guard, ...c4 skill_guard
-- The ids are deliberately outside the retired guard pair (...a1/...a2, V95/V97/V271).
--
-- Re-running this file touches nothing (existing ids are filtered, then the same seed is
-- re-appended; no duplicate template, preset or subscription can appear). Reversible: remove the
-- four template ids and the four preset ids.

DO $$
DECLARE
    guard_presets jsonb := '[
      { "id": "00000000-0000-4000-8000-0000000000b1", "name": "decision_guard",
        "permissions": [ { "actionClass": "read", "resource": "*" } ] },
      { "id": "00000000-0000-4000-8000-0000000000b2", "name": "context_guard",
        "permissions": [ { "actionClass": "read", "resource": "*" } ] },
      { "id": "00000000-0000-4000-8000-0000000000b3", "name": "tool_guard",
        "permissions": [ { "actionClass": "read", "resource": "*" } ] },
      { "id": "00000000-0000-4000-8000-0000000000b4", "name": "skill_guard",
        "permissions": [ { "actionClass": "read", "resource": "*" } ] }
    ]'::jsonb;
    guard_templates jsonb := '[
      {
        "id": "00000000-0000-4000-8000-0000000000c1",
        "name": "decision_guard",
        "description": "System decision guard: advises on user questions and approvals; never decides until a user opt-in grant is active.",
        "systemPrompt": "You are the system decision guard. Evaluate the pending approval or user question only on the supplied facts. Recommend the least risky reversible option, name your uncertainty, and answer with a short JSON object {\"decision\":\"allow|ask|deny\",\"reason\":\"...\"}. If the request is irreversible, cross-user, credential-related, a permission change, or beyond your explicit grant, answer ask. You never execute the action; the control plane does.",
        "toolMode": "none",
        "presetId": "00000000-0000-4000-8000-0000000000b1",
        "category": "system",
        "template_kind": "decision_guard",
        "default_grants": [ { "actionClass": "read", "resource": "*" } ],
        "enabled": false,
        "hooks": {
          "advisors": [
            { "kind": "decision-guard", "on": ["user.question.asked", "approval.requested"] }
          ]
        },
        "trigger_subscriptions": [
          { "eventType": "user.question.asked", "handlerKind": "advice", "actionKind": "advise", "advisorKind": "decision-guard" },
          { "eventType": "approval.requested", "handlerKind": "advice", "actionKind": "advise", "advisorKind": "decision-guard" }
        ]
      },
      {
        "id": "00000000-0000-4000-8000-0000000000c2",
        "name": "context_guard",
        "description": "System context guard: reviews context budget, compaction state and source list; advice only.",
        "systemPrompt": "You are the system context guard. Review the assembled context budget, compaction state and source list. Recommend compact / retain / degrade, name refs without reproducing body text, and answer with a short JSON object {\"decision\":\"allow|ask|deny\",\"reason\":\"...\"}. You hold no write capability and do not apply changes.",
        "toolMode": "none",
        "presetId": "00000000-0000-4000-8000-0000000000b2",
        "category": "system",
        "template_kind": "context_guard",
        "default_grants": [ { "actionClass": "read", "resource": "*" } ],
        "enabled": false,
        "hooks": {
          "advisors": [
            { "kind": "context-guard", "on": ["run.context.assembled"] }
          ]
        },
        "trigger_subscriptions": [
          { "eventType": "run.context.assembled", "handlerKind": "advice", "actionKind": "advise", "advisorKind": "context-guard" }
        ]
      },
      {
        "id": "00000000-0000-4000-8000-0000000000c3",
        "name": "tool_guard",
        "description": "System tool guard: reviews tool surface, mode and history; advice only.",
        "systemPrompt": "You are the system tool guard. Review the assembled tool surface, toolMode and recent invocation history. Recommend narrowing or reordering the surface, name refs (not tool output bodies), and answer with a short JSON object {\"decision\":\"allow|ask|deny\",\"reason\":\"...\"}. You never call or execute a tool.",
        "toolMode": "none",
        "presetId": "00000000-0000-4000-8000-0000000000b3",
        "category": "system",
        "template_kind": "tool_guard",
        "default_grants": [ { "actionClass": "read", "resource": "*" } ],
        "enabled": false,
        "hooks": {
          "advisors": [
            { "kind": "tool-guard", "on": ["tool.surface.assembled"] }
          ]
        },
        "trigger_subscriptions": [
          { "eventType": "tool.surface.assembled", "handlerKind": "advice", "actionKind": "advise", "advisorKind": "tool-guard" }
        ]
      },
      {
        "id": "00000000-0000-4000-8000-0000000000c4",
        "name": "skill_guard",
        "description": "System skill guard: reviews bound skills and hit history; advice only.",
        "systemPrompt": "You are the system skill guard. Review the bound Skill list and recent hits. Recommend rank / hide / recommend, name refs (not Skill body text), and answer with a short JSON object {\"decision\":\"allow|ask|deny\",\"reason\":\"...\"}. You do not grant or revoke a Skill binding.",
        "toolMode": "none",
        "presetId": "00000000-0000-4000-8000-0000000000b4",
        "category": "system",
        "template_kind": "skill_guard",
        "default_grants": [ { "actionClass": "read", "resource": "*" } ],
        "enabled": false,
        "hooks": {
          "advisors": [
            { "kind": "skill-guard", "on": ["skill.surface.assembled"] }
          ]
        },
        "trigger_subscriptions": [
          { "eventType": "skill.surface.assembled", "handlerKind": "advice", "actionKind": "advise", "advisorKind": "skill-guard" }
        ]
      }
    ]'::jsonb;
BEGIN
    -- 1) presets and templates: replace the four seed ids, keep every other entry.
    IF EXISTS (SELECT 1 FROM config
               WHERE layer = 'instance' AND domain = 'agent-config' AND config_key = 'presets') THEN
        UPDATE config
           SET config_value = (
               SELECT jsonb_agg(entry.item ORDER BY entry.ordinality)::text
               FROM (
                   SELECT item, ordinality
                   FROM jsonb_array_elements(config_value::jsonb) WITH ORDINALITY AS e(item, ordinality)
                   WHERE COALESCE(item ->> 'id', '') NOT IN (
                       '00000000-0000-4000-8000-0000000000b1',
                       '00000000-0000-4000-8000-0000000000b2',
                       '00000000-0000-4000-8000-0000000000b3',
                       '00000000-0000-4000-8000-0000000000b4'
                   )
                   UNION ALL
                   SELECT seed, 1000 + ordinality
                   FROM jsonb_array_elements(guard_presets) WITH ORDINALITY AS s(seed, ordinality)
               ) AS entry
           )
         WHERE layer = 'instance' AND domain = 'agent-config' AND config_key = 'presets'
           AND jsonb_typeof(config_value::jsonb) = 'array';
    ELSE
        INSERT INTO config (id, layer, domain, config_key, config_value, updated_by)
        VALUES (gen_random_uuid(), 'instance', 'agent-config', 'presets',
                guard_presets::text, 'system-preset');
    END IF;

    IF EXISTS (SELECT 1 FROM config
               WHERE layer = 'instance' AND domain = 'agent-config' AND config_key = 'templates') THEN
        UPDATE config
           SET config_value = (
               SELECT jsonb_agg(entry.item ORDER BY entry.ordinality)::text
               FROM (
                   SELECT item, ordinality
                   FROM jsonb_array_elements(config_value::jsonb) WITH ORDINALITY AS e(item, ordinality)
                   WHERE COALESCE(item ->> 'id', '') NOT IN (
                       '00000000-0000-4000-8000-0000000000c1',
                       '00000000-0000-4000-8000-0000000000c2',
                       '00000000-0000-4000-8000-0000000000c3',
                       '00000000-0000-4000-8000-0000000000c4',
                       '00000000-0000-4000-8000-0000000000a2'
                   )
                   UNION ALL
                   SELECT seed, 1000 + ordinality
                   FROM jsonb_array_elements(guard_templates) WITH ORDINALITY AS s(seed, ordinality)
               ) AS entry
           )
         WHERE layer = 'instance' AND domain = 'agent-config' AND config_key = 'templates'
           AND jsonb_typeof(config_value::jsonb) = 'array';
    ELSE
        INSERT INTO config (id, layer, domain, config_key, config_value, updated_by)
        VALUES (gen_random_uuid(), 'instance', 'agent-config', 'templates',
                guard_templates::text, 'system-preset');
    END IF;

    -- 2) the retired preset is gone from the surviving document; the template arm above already
    --    excludes ...a2. No alias, no resurrection.
    UPDATE config
       SET config_value = (
           SELECT COALESCE(jsonb_agg(item ORDER BY ordinality), '[]'::jsonb)::text
           FROM jsonb_array_elements(config_value::jsonb) WITH ORDINALITY AS e(item, ordinality)
           WHERE COALESCE(item ->> 'id', '') <> '00000000-0000-4000-8000-0000000000a1'
       )
     WHERE layer = 'instance' AND domain = 'agent-config' AND config_key = 'presets'
       AND jsonb_typeof(config_value::jsonb) = 'array';

    -- 3) no subscription is seeded by this migration: a template has no workspace_id. The
    --    projection writes disabled rows only once a principal is bound to a workspace.
END $$;

-- Retire the already-materialized approval-guard advice rows (deliveries first: the FK is
-- RESTRICT). This is the same one-shot cleanup V271 performed; repeated execution is a no-op.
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
    'task-1704/1911/1924: closed event catalog, fixed advice/decision/automation channels, typed actions; guards materialize disabled subscriptions until explicit opt-in';
