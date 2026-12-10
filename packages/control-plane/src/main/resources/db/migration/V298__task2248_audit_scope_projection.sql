-- task-2248: preserve the audit domain independently from the workspace foreign key.
--
-- Historical rows with a workspace reference are known workspace events. Historical rows with a
-- NULL workspace cannot be distinguished between instance events and workspace events whose
-- workspace was deleted before this migration; keep them unattributed instead of claiming them as
-- instance history. No audit row is deleted.

ALTER TABLE audit_logs
    ADD COLUMN audit_scope VARCHAR(16) NOT NULL DEFAULT 'unattributed',
    ADD COLUMN request_id VARCHAR(128);

UPDATE audit_logs
SET audit_scope = 'workspace'
WHERE workspace_id IS NOT NULL;

ALTER TABLE audit_logs
    ADD CONSTRAINT ck_audit_logs_scope CHECK (
        audit_scope IN ('instance', 'workspace', 'unattributed'));

CREATE INDEX idx_audit_logs_scope_created_at
    ON audit_logs (audit_scope, created_at DESC);

DROP VIEW v_instance_audit_entries;

CREATE VIEW v_instance_audit_entries AS
SELECT
    'audit_log'::VARCHAR(24) AS entry_type,
    'audit_logs'::VARCHAR(24) AS source,
    a.id AS entry_id,
    a.action AS action,
    COALESCE(a.resource_type, 'audit') AS resource_type,
    a.resource_id AS resource_id,
    a.user_id AS actor_user_id,
    a.on_behalf_of_user_id AS on_behalf_of_user_id,
    a.workspace_id AS workspace_id,
    a.details AS details,
    a.created_at AS created_at,
    a.request_id AS request_id,
    NULL::VARCHAR(64) AS environment,
    NULL::VARCHAR(24) AS layer,
    NULL::VARCHAR(32) AS domain,
    NULL::VARCHAR(64) AS config_key,
    NULL::TEXT AS old_value,
    NULL::TEXT AS new_value
FROM audit_logs a
WHERE a.audit_scope = 'instance'
UNION ALL
SELECT
    'config_audit'::VARCHAR(24),
    'config_audit'::VARCHAR(24),
    c.id,
    'config_updated'::VARCHAR(100),
    'config'::VARCHAR(50),
    c.config_id::VARCHAR(36),
    CASE WHEN c.changed_by ~ '^[0-9a-fA-F-]{36}$' THEN c.changed_by::UUID ELSE NULL::UUID END,
    NULL::UUID,
    NULL::UUID,
    NULL::TEXT,
    c.changed_at,
    NULL::VARCHAR(128),
    c.environment,
    c.layer,
    c.domain,
    c.config_key,
    NULL::TEXT,
    NULL::TEXT
FROM config_audit c
WHERE c.layer = 'instance';

COMMENT ON VIEW v_instance_audit_entries IS
    'task-2248: instance ledger includes only audit_logs explicitly tagged instance plus instance config_audit; unattributed historical rows are excluded.';
