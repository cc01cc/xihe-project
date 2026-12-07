-- task-1926: a template identity has exactly one active version.
--
-- Before this migration a same-name save-as-template could leave several active rows behind:
-- `version` increased but the previous active row was not archived, so the picker listed both.
-- The version history read face already orders by version; this index makes the invariant a
-- database fact instead of a service convention.

WITH ranked AS (
    SELECT id,
           row_number() OVER (
               PARTITION BY scope,
                            COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid),
                            name
               ORDER BY version DESC, created_at DESC, id DESC
           ) AS position
      FROM agent_templates
     WHERE status = 'active'
)
UPDATE agent_templates template
   SET status = 'archived',
       updated_at = NOW()
  FROM ranked
 WHERE template.id = ranked.id
   AND ranked.position > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_templates_one_active
    ON agent_templates (
        scope,
        COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid),
        name
    )
    WHERE status = 'active';
