-- task-2182: the read model of the instance audit ledger.
--
-- V278 is already taken by task-1912's guard-surface table; this file follows the CP rule
-- "migration number = develop max + 1 at merge time" and does not rewrite the occupied number.
--
-- The instance ledger is audit_logs plus config_audit, not the four-domain v_audit_entries view.
-- v_audit_entries and GET /api/v1/audit/entries keep their existing behavior for the session/MCP
-- surfaces; this view is a separate, strictly instance-scoped read model.
--
-- Instance rows do not carry a workspace. audit_logs.workspace_id and both of its foreign keys stay
-- nullable, so the predicate is IS NULL rather than joining a workspace; config_audit has no
-- workspace column, so its instance scope is the config layer. Workspace and user config changes are
-- deliberately excluded: the instance page must never claim workspace data.
--
-- details / old_value / new_value are intentionally selected as raw TEXT here. The API layer owns
-- the field whitelist and redaction; the view is not a public contract and must not become a second
-- copy of that policy.
--
-- Reversible: DROP VIEW v_instance_audit_entries.

CREATE VIEW v_instance_audit_entries AS
SELECT
    'audit_log'::VARCHAR(24)     AS entry_type,
    a.id                         AS entry_id,
    a.action                     AS action,
    COALESCE(a.resource_type, 'audit') AS resource_type,
    a.resource_id                AS resource_id,
    a.user_id                    AS actor_user_id,
    a.on_behalf_of_user_id       AS on_behalf_of_user_id,
    a.workspace_id               AS workspace_id,
    a.details                    AS details,
    a.created_at                 AS created_at,
    NULL::VARCHAR(64)            AS environment,
    NULL::VARCHAR(24)            AS layer,
    NULL::VARCHAR(32)            AS domain,
    NULL::VARCHAR(64)            AS config_key,
    NULL::TEXT                   AS old_value,
    NULL::TEXT                   AS new_value
FROM audit_logs a
WHERE a.workspace_id IS NULL
UNION ALL
SELECT
    'config_audit'::VARCHAR(24),
    c.id,
    'config_updated'::VARCHAR(100) AS action,
    'config'::VARCHAR(50)          AS resource_type,
    c.config_id::VARCHAR(36)       AS resource_id,
    CASE WHEN c.changed_by ~ '^[0-9a-fA-F-]{36}$' THEN c.changed_by::UUID ELSE NULL::UUID END,
    NULL::UUID,
    NULL::UUID,
    NULL::TEXT,
    c.changed_at,
    c.environment,
    c.layer,
    c.domain,
    c.config_key,
    NULL::TEXT                   AS old_value,
    NULL::TEXT                   AS new_value
FROM config_audit c
WHERE c.layer = 'instance';

COMMENT ON VIEW v_instance_audit_entries IS
    'task-2182: instance-scoped audit ledger (audit_logs without a workspace + config_audit at layer=instance); raw columns only, the API applies the whitelist and redaction.';
