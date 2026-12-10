-- task-2235: project the Agent tool bridge's own search/call/refuse rows into the
-- session-scoped audit view. The rows themselves already live in audit_logs (the
-- existing durable sink); this migration adds no table and no write path.
--
-- The view keeps its four original domain types. tool_bridge is a fifth, strictly
-- workspace-scoped projection, because a bridge event is attributed to a ChatRun's
-- session and workspace and must never become an instance-ledger row.
--
-- details is raw TEXT here; the API layer owns the whitelist and redaction. The
-- writer stores key=value; tokens only (query hash / counts / fingerprint / reason),
-- never the query, schema body, arguments or credentials.
--
-- Reversible: DROP VIEW v_audit_entries; the V55 definition can be recreated.

CREATE OR REPLACE VIEW v_audit_entries AS
SELECT
    'chat_run'::VARCHAR(24)     AS type,
    r.id                        AS entry_id,
    r.user_id                   AS user_id,
    r.session_id                AS session_id,
    r.workspace_id              AS workspace_id,
    r.id                        AS run_id,
    r.status                    AS status,
    r.model::TEXT               AS summary,
    r.origin                    AS source,
    r.error_code                AS error_code,
    r.created_at                AS created_at,
    NULL::TIMESTAMPTZ           AS started_at,
    r.terminal_at               AS finished_at,
    r.terminal_outcome          AS terminal_outcome,
    NULL::VARCHAR(16)           AS scope,
    NULL::VARCHAR(64)           AS cancel_reason,
    NULL::UUID                  AS tool_call_id,
    NULL::UUID                  AS approval_request_id,
    r.idempotency_key           AS idempotency_key,
    NULL::UUID                  AS request_id,
    NULL::VARCHAR(128)          AS runtime_job_id,
    NULL::TEXT                  AS details
FROM chat_runs r
UNION ALL
SELECT
    'workspace_job'::VARCHAR(24),
    j.id,
    j.user_id,
    j.session_id,
    j.workspace_id,
    j.run_id,
    j.status,
    NULL::TEXT,
    j.source,
    j.error_code,
    j.created_at,
    j.started_at,
    j.ended_at,
    NULL::VARCHAR(24),
    j.scope,
    j.cancel_reason,
    j.tool_call_id,
    NULL::UUID,
    j.idempotency_key,
    NULL::UUID,
    j.runtime_job_id,
    NULL::TEXT
FROM workspace_jobs j
UNION ALL
SELECT
    'mcp_invocation'::VARCHAR(24),
    m.id,
    m.user_id,
    m.session_id,
    m.workspace_id,
    m.run_id,
    m.status,
    m.tool_name::TEXT,
    m.source,
    m.error_code,
    m.created_at,
    m.started_at,
    m.finished_at,
    NULL::VARCHAR(24),
    NULL::VARCHAR(16),
    NULL::VARCHAR(64),
    m.tool_call_id,
    m.approval_request_id,
    NULL::VARCHAR(128),
    m.request_id,
    NULL::VARCHAR(128),
    NULL::TEXT
FROM mcp_invocations m
UNION ALL
SELECT
    'approval'::VARCHAR(24),
    a.request_id,
    a.user_id,
    a.session_id,
    a.workspace_id,
    a.run_id,
    a.state,
    a.tool::TEXT,
    a.origin,
    a.dispatch_error_code,
    a.created_at,
    NULL::TIMESTAMPTZ,
    a.decided_at,
    NULL::VARCHAR(24),
    NULL::VARCHAR(16),
    NULL::VARCHAR(64),
    NULL::UUID,
    NULL::UUID,
    NULL::VARCHAR(128),
    NULL::UUID,
    NULL::VARCHAR(128),
    NULL::TEXT
FROM approval_requests a
UNION ALL
-- A bridge event is a record of what the model asked the bridge to do, not a grant:
-- the real tool invocation, when it happens, keeps the ordinary mcp_invocation row.
SELECT
    'tool_bridge'::VARCHAR(24),
    bt.id,
    bt.user_id,
    substring(bt.details from 'sessionId=([0-9A-Fa-f-]{36})')::UUID,
    bt.workspace_id,
    substring(bt.details from 'runId=([0-9A-Fa-f-]{36})')::UUID,
    bt.action::VARCHAR(24),
    CASE
        WHEN bt.action = 'tool_bridge_search' THEN 'tool_search'
        WHEN bt.action = 'tool_bridge_refuse' THEN 'tool_call_rejected'
        ELSE 'tool_call'
    END::TEXT AS tool_summary,
    'tool_bridge'::TEXT AS bridge_source,
    NULL::VARCHAR(64),
    bt.created_at,
    NULL::TIMESTAMPTZ,
    NULL::TIMESTAMPTZ,
    NULL::VARCHAR(24),
    NULL::VARCHAR(16),
    NULL::VARCHAR(64),
    NULL::UUID,
    NULL::UUID,
    NULL::VARCHAR(128),
    NULL::UUID,
    NULL::VARCHAR(128),
    bt.details
FROM audit_logs bt
WHERE bt.resource_type = 'tool_bridge'
  AND bt.workspace_id IS NOT NULL;
