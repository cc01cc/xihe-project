-- PLAN-0691 T2.2: H2-only shim for the two tables that have no JPA entity.
--
-- WHY THIS FILE EXISTS (read this before deleting it as a stray script):
--   * the H2 lane (application-h2.properties) does not run Flyway — it builds its schema with
--     `ddl-auto=create-drop` from the JPA entities, so a table that exists only in a migration file
--     cannot appear there;
--   * plugin_records and plugin_index_declarations are exactly that: raw-JDBC tables introduced by
--     V142 with deliberately no entity (DP-3's index record is written by the index DDL executor, not JPA);
--   * `PluginBindingService.delete` -> `dropForBinding` SELECTs the index record on every binding delete,
--     so without this shim every H2 test that deletes a binding answers 500.
--
-- CONSTRAINT ON THIS FILE: `spring.sql.init.mode=always` plus deferred datasource initialization run
-- it in EVERY H2 context (one shared in-memory database per process), so every statement here MUST
-- stay `CREATE TABLE IF NOT EXISTS` — anything unconditional would either fail on the second context
-- or drop another context's tables.
--
-- This file is a Java-lifecycle fixture, NOT schema evidence: H2 cannot express the PostgreSQL
-- constraints and the runtime index DDL is never exercised here. All schema claims come from
-- Testcontainers on PostgreSQL 17 (PluginRecordsIndexSchemaTest).
--
-- Types are H2 spellings of the V142 columns; keep the column names, order and constraints aligned
-- with the migration so the H2 tests fail for the same reason production would.

CREATE TABLE IF NOT EXISTS plugin_records (
    binding_id UUID NOT NULL,
    collection VARCHAR(32) NOT NULL,
    id VARCHAR(1024) NOT NULL,
    doc JSON NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_plugin_records PRIMARY KEY (binding_id, collection, id)
);

CREATE TABLE IF NOT EXISTS plugin_index_declarations (
    binding_id UUID NOT NULL,
    collection VARCHAR(32) NOT NULL,
    index_name VARCHAR(32) NOT NULL,
    fields VARCHAR(64) ARRAY NOT NULL,
    unique_flag BOOLEAN NOT NULL DEFAULT FALSE,
    state VARCHAR(16) NOT NULL DEFAULT 'pending',
    applied_at TIMESTAMP WITH TIME ZONE,
    error VARCHAR(4000),
    CONSTRAINT pk_plugin_index_declarations PRIMARY KEY (binding_id, collection, index_name),
    CONSTRAINT ck_plugin_index_declarations_state CHECK (state IN ('pending', 'applied', 'failed')),
    CONSTRAINT ck_plugin_index_declarations_fields CHECK (CARDINALITY(fields) BETWEEN 1 AND 4)
);

-- task-911: the org-unit family (V162–V167) also has no JPA entity, so create-drop cannot build it.
-- Since d9964ffc7 the workspace HTTP authorization read evaluates the org-unit grant source, so every
-- `POST /api/v1/workspaces` on this lane answered 500 (`Table "org_unit_members" not found`).
-- The read SQL is portable (`WITH RECURSIVE` over `parent_id`, see OrgUnitGrantRowsRepository), so
-- only the SHAPES are shimmed here: no ltree column, no cycle trigger, no seed rows, no subtree
-- writes. `path` is VARCHAR holding the same dotted text PostgreSQL stores as an ltree; columns
-- that the two grant reads join are exactly the ones V163/V164/V166 define.
-- Like the two tables above, every statement MUST stay `CREATE TABLE IF NOT EXISTS`.

CREATE TABLE IF NOT EXISTS org_units (
    id UUID NOT NULL,
    parent_id UUID,
    name VARCHAR(120) NOT NULL,
    path VARCHAR NOT NULL,
    depth INT NOT NULL,
    -- task-1909 / V275: the node kind. The shim has no CHECK vocabulary (H2's crossmodule lane
    -- only needs the column to exist so the shared org reads compile on both databases); the
    -- production CHECK lives in V275. DEFAULT 'team' matches it so a fixture that omits the
    -- column keeps the pre-1909 meaning.
    kind VARCHAR(16) NOT NULL DEFAULT 'team',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_org_units PRIMARY KEY (id),
    CONSTRAINT uq_org_units_path UNIQUE (path),
    CONSTRAINT fk_org_units_parent FOREIGN KEY (parent_id) REFERENCES org_units (id)
);

CREATE TABLE IF NOT EXISTS org_unit_members (
    org_unit_id UUID NOT NULL,
    member_kind VARCHAR(16) NOT NULL,
    member_id UUID NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_org_unit_members PRIMARY KEY (member_kind, member_id),
    CONSTRAINT fk_org_unit_members_unit FOREIGN KEY (org_unit_id) REFERENCES org_units (id),
    CONSTRAINT ck_org_unit_members_kind CHECK (member_kind IN ('human', 'agent_principal'))
);

CREATE TABLE IF NOT EXISTS org_unit_preset_bindings (
    id UUID NOT NULL,
    org_unit_id UUID NOT NULL,
    role_id UUID NOT NULL,
    granted_by UUID,
    granted_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_org_unit_preset_bindings PRIMARY KEY (id),
    CONSTRAINT uq_org_unit_preset_bindings UNIQUE (org_unit_id, role_id),
    -- Deliberately no FK to grant_presets: that table is an Hibernate entity, and `create-drop`
    -- dropping it would then need to cascade through a shim table that outlives every context.
    -- The read only joins the columns; referential integrity for role_id stays a PostgreSQL fact.
    CONSTRAINT fk_org_unit_preset_bindings_unit FOREIGN KEY (org_unit_id) REFERENCES org_units (id)
);

-- task-1257: `agent_run_tokens` (V190) is the third no-entity table on this lane, and the reason it
-- bites is different from the two above. `ChatRunTerminalService.terminalize` calls
-- `AgentRunTokenService.revokeForRun` inside the terminal transaction, so the FIRST H2 test that ever
-- drives a run to a terminal state would fail on `Table "AGENT_RUN_TOKENS" not found` — and because
-- that UPDATE *is* the revocation, a future `try/catch "tolerate a missing table"` would turn it into
-- "logged as revoked, actually still live" (same shape as the empty-set pass-through in §3.2).
-- Two H2 classes already create this table themselves in `@BeforeEach`
-- (`AgentRunTokenServiceTest`, `McpProxyRunContextTest`); with the shim present their
-- `create table if not exists` is a no-op, so THIS definition is the lane's shape. It is deliberately
-- the SAME column types those two classes already used (`timestamp`, `char(64)`) — upgrading them to
-- `timestamp with time zone` without a green run is what regressed them, see below.
--
-- SHAPE vs V190, and what is deliberately NOT mirrored. Each omission is a measured H2 limit, not a
-- shortcut; the authoritative schema facts stay on the Testcontainers PostgreSQL lane, which is what
-- this file's header has always claimed:
--   * `TIMESTAMPTZ` → plain `TIMESTAMP` (NOT `WITH TIME ZONE`), and V190's two ordering CHECKs are
--     dropped. Measured on this lane with H2 2.5.252: adding `WITH TIME ZONE` + the two CHECKs turned
--     7/7 green into 5/7 —
--       `expiredTokenIsRefusedEvenWhenNotRevoked` breaks on `ck_..._expiry_after_issue` because the
--         fixture legitimately backdates `expires_at` below `issued_at` to force the EXPIRED branch,
--         which that CHECK forbids by construction; and
--       `revokedTokenIsRefused` breaks on `ck_..._revoke_after_issue`, i.e. the service's own
--         `set revoked_at = CURRENT_TIMESTAMP` produced `revoked_at < issued_at` for a tz column.
--       A raw-JDBC probe of the identical shape (setTimestamp(Instant) then CURRENT_TIMESTAMP) does
--       NOT reproduce the second one on either H2 2.4.240 or 2.5.252, so the divergence comes from
--       how Hibernate binds the parameter into a tz column vs how H2 evaluates CURRENT_TIMESTAMP —
--       i.e. on this lane the tz column and the service's own write are not the same clock. That is
--       a real H2 limitation and it is escalated rather than papered over: the tz fidelity question
--       belongs to the PostgreSQL lane, where V190 actually runs.
--     Keeping `TIMESTAMP` + no ordering CHECKs preserves exactly what the lane already relied on.
--   * `run_id` keeps NOT NULL + UNIQUE (one live credential per run) but NO foreign key to
--     `chat_runs`: that is a Hibernate entity, and the `org_unit_preset_bindings` note above is the
--     precedent — `create-drop` drops the parent per context while this shim table outlives it.
--     `verify()` joins `chat_runs` anyway, so liveness is still enforced by the join, not the FK.
--   * `token_hash` is `CHAR(64)` as in V190 (the service writes lowercase sha256 hex).
--     V190's `CHECK (token_hash ~ '^[0-9a-f]{64}$')` is skipped: H2 has no `~` regex operator.
--   * No `gen_random_uuid()` default on `id` (PostgreSQL-only here): every writer passes the id.
--   * No partial index `idx_agent_run_tokens_unrevoked_expiry`, no `agent_run_tokens_matches_run()`
--     trigger. The context-vs-`chat_runs` divergence guard stays a PostgreSQL fact.
--   * `issued_by` is `VARCHAR(64)` where V190 says `TEXT`; the only production value is
--     `cp-dispatch`. V190's `btrim(issued_by) <> ''` is skipped — the service already normalizes a
--     blank issuer to `ISSUER_DISPATCH` before it ever reaches the table.

CREATE TABLE IF NOT EXISTS agent_run_tokens (
    id UUID NOT NULL,
    run_id UUID NOT NULL,
    session_id UUID NOT NULL,
    workspace_id UUID,
    agent_principal_id UUID,
    token_hash CHAR(64) NOT NULL,
    issued_at TIMESTAMP NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMP NOT NULL,
    revoked_at TIMESTAMP,
    issued_by VARCHAR(64) NOT NULL,
    CONSTRAINT pk_agent_run_tokens PRIMARY KEY (id),
    CONSTRAINT uq_agent_run_tokens_run UNIQUE (run_id),
    CONSTRAINT uq_agent_run_tokens_hash UNIQUE (token_hash)
);

-- The spawn-join projection is raw JDBC (SpawnChildJoinProjection), so create-drop cannot build
-- it. ChatRunTerminalService writes the V3 child result columns in the same terminal transaction;
-- without this shape every H2 terminal transition fails on `child_summary_truncated`.
-- Keep the columns aligned with V1__baseline_schema.sql (join row) + V3__spawn_child_join_result.sql
-- (child result). The table outlives a Hibernate context, so every statement must stay IF NOT EXISTS.
CREATE TABLE IF NOT EXISTS chat_run_child_joins (
    workspace_id UUID NOT NULL,
    parent_run_id UUID NOT NULL,
    child_run_id UUID NOT NULL,
    tool_call_id UUID NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'waiting',
    terminal_status VARCHAR(16),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    joined_at TIMESTAMP WITH TIME ZONE,
    child_summary VARCHAR(4000),
    child_error_code VARCHAR(64),
    child_terminal_state VARCHAR(16),
    child_summary_truncated BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT pk_chat_run_child_joins PRIMARY KEY (parent_run_id, child_run_id),
    CONSTRAINT uq_chat_run_child_joins_child UNIQUE (child_run_id),
    CONSTRAINT uq_chat_run_child_joins_tool UNIQUE (parent_run_id, tool_call_id)
);

ALTER TABLE chat_run_child_joins
    ADD COLUMN IF NOT EXISTS child_summary VARCHAR(4000);
ALTER TABLE chat_run_child_joins
    ADD COLUMN IF NOT EXISTS child_error_code VARCHAR(64);
ALTER TABLE chat_run_child_joins
    ADD COLUMN IF NOT EXISTS child_terminal_state VARCHAR(16);
ALTER TABLE chat_run_child_joins
    ADD COLUMN IF NOT EXISTS child_summary_truncated BOOLEAN NOT NULL DEFAULT FALSE;

-- FILE-002: these canonical tables are raw JDBC (FileStorageService) rather than
-- JPA entities, so the H2 lifecycle lane needs their shapes here.
CREATE TABLE IF NOT EXISTS blob_objects (
    id UUID NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    mime_type VARCHAR(127),
    storage_backend VARCHAR(32) NOT NULL,
    storage_root_id VARCHAR(64) NOT NULL DEFAULT 'default',
    storage_key VARCHAR(512) NOT NULL,
    storage_format SMALLINT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL,
    verified_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_blob_objects PRIMARY KEY (id),
    CONSTRAINT uq_blob_objects_sha256 UNIQUE (sha256),
    CONSTRAINT uq_blob_objects_root_key UNIQUE (storage_root_id, storage_key),
    CONSTRAINT ck_blob_objects_storage_root_id CHECK (
        REGEXP_LIKE(storage_root_id, '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$')
    )
);

CREATE INDEX IF NOT EXISTS idx_blob_objects_root_status
    ON blob_objects (storage_root_id, status, created_at);

CREATE TABLE IF NOT EXISTS files (
    id UUID NOT NULL,
    blob_id UUID NOT NULL,
    owner_user_id UUID NOT NULL,
    workspace_id UUID,
    filename VARCHAR(255) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'active',
    metadata JSON NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMP,
    CONSTRAINT pk_files PRIMARY KEY (id)
);

CREATE TABLE IF NOT EXISTS message_attachments (
    message_id UUID NOT NULL,
    file_id UUID NOT NULL,
    position INT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_message_attachments PRIMARY KEY (message_id, file_id),
    CONSTRAINT uq_message_attachments_position UNIQUE (message_id, position)
);

CREATE TABLE IF NOT EXISTS session_draft_files (
    session_id UUID NOT NULL,
    file_id UUID NOT NULL,
    position INT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_session_draft_files PRIMARY KEY (session_id, file_id),
    CONSTRAINT uq_session_draft_files_position UNIQUE (session_id, position)
);

-- V201 defines config_keys as the raw-JDBC declaration table consumed by
-- ConfigKeyRegistry; it has no JPA entity. Only the mandatory declarations from
-- ConfigKeyRegistry.validate are seeded here. Other domains may remain absent on
-- this lane because ChatAttachmentControllerTest does not exercise config APIs.
CREATE TABLE IF NOT EXISTS config_keys (
    "key" VARCHAR(200) NOT NULL,
    "type" VARCHAR(32) NOT NULL,
    "default" JSON,
    "constraint" JSON NOT NULL,
    layers VARCHAR(32) ARRAY NOT NULL,
    lockable BOOLEAN NOT NULL,
    explicit_only BOOLEAN NOT NULL,
    session_surface BOOLEAN NOT NULL DEFAULT FALSE,
    session_overridable BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT pk_config_keys PRIMARY KEY ("key")
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.defaultParticipants',
    'array',
    JSON '[]',
    JSON '{"max":20,"enum":["HUMAN","AGENT"],"pattern":"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    TRUE,
    TRUE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'mcp.toolAllowlist',
    'array',
    JSON '[]',
    JSON '{"allowlist":[],"mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    TRUE,
    TRUE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.softThresholdPct',
    'number',
    JSON '0.7',
    JSON '{"min":0.1,"max":1,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    TRUE,
    TRUE
);

-- task-1537 / H2 lane: the full V201 declaration set. The H2 context does not run Flyway,
-- and ConfigServiceTest / ConfigLockServiceTest exercise these domains directly. Keep this
-- projection in sync with V201 (and later layer-bound migrations) rather than trimming it.

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.budgetAccounting',
    'enum',
    JSON '"growth"',
    JSON '{"enum":["growth","cumulative"],"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

-- V224 trigger foundation: trigger_events has no JPA entity (raw-JDBC append-only operation record), so
-- create-drop cannot produce it. ChatRunTerminalService now publishes the chat.run.terminal event
-- on every terminal transition, including the H2 lane's run-token revocation test. H2 has JSON but
-- no jsonb type; the domain keeps the production `?::jsonb` cast parseable while the table remains
-- a lifecycle shim, not PostgreSQL schema evidence.
CREATE DOMAIN IF NOT EXISTS jsonb AS JSON;

CREATE TABLE IF NOT EXISTS trigger_events (
    id UUID PRIMARY KEY,
    event_key VARCHAR(200) NOT NULL,
    type VARCHAR(80) NOT NULL,
    schema_version SMALLINT NOT NULL DEFAULT 1,
    workspace_id UUID NOT NULL,
    source_kind VARCHAR(32) NOT NULL,
    source_id VARCHAR(1024) NOT NULL,
    actor_kind VARCHAR(16) NOT NULL,
    actor_id VARCHAR(1024) NOT NULL,
    subject_type VARCHAR(64) NOT NULL,
    subject_id VARCHAR(1024) NOT NULL,
    subject_revision BIGINT,
    visibility VARCHAR(16) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    payload jsonb NOT NULL,
    correlation_id VARCHAR(200),
    causation_event_id UUID,
    root_event_id UUID,
    automation_depth SMALLINT NOT NULL DEFAULT 0,
    fanout_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_trigger_events_key UNIQUE (event_key)
);

-- V224 delivery record: also a raw-JDBC table with no JPA entity. TriggerAdviceService sweeps it
-- on a schedule, so its absence surfaces as a repeating BadSqlGrammarException and, on the MCP
-- materialization path, as a 500 for unrelated tool calls.
CREATE TABLE IF NOT EXISTS trigger_deliveries (
    id UUID PRIMARY KEY,
    event_id UUID NOT NULL,
    subscription_id UUID NOT NULL,
    handler_kind VARCHAR(16) NOT NULL,
    action_kind VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    attempts SMALLINT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    last_error VARCHAR(1000),
    dead_letter_at TIMESTAMP WITH TIME ZONE,
    lease_owner VARCHAR(80),
    lease_expires_at TIMESTAMP WITH TIME ZONE,
    started_at TIMESTAMP WITH TIME ZONE,
    finished_at TIMESTAMP WITH TIME ZONE,
    result_ref VARCHAR(200),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);

-- V199 MCP budget pool: raw-JDBC tables with no JPA entity. The reserve path reads the
-- instance limits and caps before forwarding any user file tool, so their absence is a 500 on
-- /api/v1/mcp rather than a missing-feature warning.
CREATE TABLE IF NOT EXISTS mcp_budget_instance_limits (
    server_name VARCHAR(255) NOT NULL,
    period VARCHAR(16) NOT NULL,
    max_calls BIGINT,
    max_tokens BIGINT,
    max_bytes BIGINT,
    depth_limit SMALLINT NOT NULL DEFAULT 3,
    run_fanout_limit SMALLINT NOT NULL DEFAULT 8,
    PRIMARY KEY (server_name, period)
);

CREATE TABLE IF NOT EXISTS mcp_budget_caps (
    scope_kind VARCHAR(16) NOT NULL,
    scope_id UUID NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    max_calls BIGINT,
    max_tokens BIGINT,
    max_bytes BIGINT,
    soft_pct SMALLINT NOT NULL DEFAULT 80,
    PRIMARY KEY (scope_kind, scope_id, server_name)
);

CREATE TABLE IF NOT EXISTS mcp_budget_counters (
    scope_kind VARCHAR(16) NOT NULL,
    scope_id UUID NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    window_start TIMESTAMP WITH TIME ZONE NOT NULL,
    reserved_calls BIGINT NOT NULL DEFAULT 0,
    reserved_tokens BIGINT NOT NULL DEFAULT 0,
    reserved_bytes BIGINT NOT NULL DEFAULT 0,
    settled_calls BIGINT NOT NULL DEFAULT 0,
    settled_tokens BIGINT NOT NULL DEFAULT 0,
    settled_bytes BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (scope_kind, scope_id, server_name, window_start)
);

CREATE TABLE IF NOT EXISTS mcp_budget_entries (
    id UUID PRIMARY KEY,
    operation_item_id UUID NOT NULL,
    phase VARCHAR(16) NOT NULL,
    workspace_id UUID NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    principal_id UUID,
    run_id UUID,
    session_id UUID,
    session_path TEXT NOT NULL,
    calls BIGINT NOT NULL DEFAULT 0,
    tokens BIGINT NOT NULL DEFAULT 0,
    bytes BIGINT NOT NULL DEFAULT 0,
    outcome VARCHAR(16),
    cap_level VARCHAR(16),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.defaultAgentPrincipalId',
    'string',
    NULL,
    JSON '{"pattern":"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.defaultParticipants',
    'array',
    JSON '[]',
    JSON '{"max":20,"enum":["HUMAN","AGENT"],"pattern":"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.delegationMaxCountCeiling',
    'int',
    JSON '0',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.delegationMaxDepthCeiling',
    'int',
    JSON '0',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.instructions',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopErrorRunEscalate',
    'int',
    JSON '5',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopErrorRunEscalateCeiling',
    'int',
    JSON '10',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopErrorRunWarn',
    'int',
    JSON '3',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopExemptTools',
    'array',
    NULL,
    JSON '{"max":64,"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopRepeatEscalate',
    'int',
    JSON '5',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopRepeatEscalateCeiling',
    'int',
    JSON '10',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopRepeatRefuse',
    'int',
    JSON '3',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopRepeatWarn',
    'int',
    JSON '2',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopStaleResultEscalate',
    'int',
    JSON '5',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopStaleResultEscalateCeiling',
    'int',
    JSON '10',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopStaleResultWarn',
    'int',
    JSON '2',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopWindowSize',
    'int',
    JSON '20',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.loopWindowSizeCeiling',
    'int',
    JSON '50',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.maxConcurrentRunsPerSession',
    'int',
    JSON '2',
    JSON '{"min":1,"max":4,"pattern":"^[1-4]$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.presets',
    'array',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.providerRequestFingerprintEnabled',
    'enum',
    JSON 'true',
    JSON '{"enum":["true","false"],"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxElapsedSeconds',
    'int',
    JSON '600',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxElapsedSecondsCeiling',
    'int',
    JSON '3600',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxTokens',
    'int',
    JSON '500000',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxTokensCeiling',
    'int',
    JSON '1000000',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxTurns',
    'int',
    JSON '25',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.runMaxTurnsCeiling',
    'int',
    JSON '100',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.systemToolTimeoutS',
    'int',
    NULL,
    JSON '{"min":1,"max":30,"pattern":"^(30|[12][0-9]|[1-9])$","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.templates',
    'array',
    NULL,
    JSON '{"locked":"clear","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.toolOutputLimitBytes',
    'int',
    NULL,
    JSON '{"min":1,"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.useRegistry',
    'enum',
    NULL,
    JSON '{"enum":["true","false"],"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.useSupervisor',
    'enum',
    NULL,
    JSON '{"enum":["true","false"],"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.wakeChainMaxDepth',
    'int',
    JSON '3',
    JSON '{"min":1,"max":10,"pattern":"^([1-9]|10)$","mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-config.workersDir',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'agent-profile.userName',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'approval-policy.askActionClasses',
    'array',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'approval-policy.mode',
    'enum',
    JSON '"manual"',
    JSON '{"enum":["manual","auto"],"mode":"reject"}',
    ARRAY['instance', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'context-templates.defaultTemplate',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace-default', 'workspace'],
    TRUE,
    TRUE,
    TRUE,
    TRUE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'context-templates.providerModelDefaults',
    'array',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace-default', 'workspace'],
    TRUE,
    TRUE,
    TRUE,
    TRUE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'context-templates.templates',
    'array',
    NULL,
    JSON '{"locked":"clear","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace-default', 'workspace'],
    TRUE,
    TRUE,
    TRUE,
    TRUE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'context-templates.userDefault',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace-default', 'workspace'],
    TRUE,
    TRUE,
    TRUE,
    TRUE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'embedding.profile',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'job-policy.defaultTimeoutSecs',
    'int',
    JSON '3600',
    JSON '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}',
    ARRAY['instance', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'job-policy.maxTimeoutSecs',
    'int',
    JSON '0',
    JSON '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}',
    ARRAY['instance', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.centralTelemetryEnabled',
    'enum',
    JSON 'false',
    JSON '{"enum":["true","false"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.levelAgent',
    'enum',
    JSON '"INFO"',
    JSON '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.levelCp',
    'enum',
    JSON '"INFO"',
    JSON '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.levelRuntime',
    'enum',
    JSON '"INFO"',
    JSON '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.levelUi',
    'enum',
    NULL,
    JSON '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'logging.logLevel',
    'enum',
    JSON '"INFO"',
    JSON '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'mcp.toolAllowlist',
    'array',
    JSON '[]',
    JSON '{"allowlist":[],"mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    TRUE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.connectionDefaultTemplates',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.agentsMdMaxBytes',
    'int',
    JSON '32768',
    JSON '{"min":1024,"max":262144,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.envMaxBytes',
    'int',
    JSON '4096',
    JSON '{"min":256,"max":65536,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.fingerprintEnabled',
    'bool',
    JSON 'true',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.hardThresholdPct',
    'number',
    NULL,
    JSON '{"min":0.1,"max":1,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.keepRecentMessages',
    'int',
    JSON '10',
    JSON '{"min":0,"max":200,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.maxConsecutiveIneffective',
    'int',
    NULL,
    JSON '{"min":1,"max":10,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.maxInputTokens',
    'int',
    JSON '128000',
    JSON '{"min":8192,"max":10000000,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.pruneWindowChars',
    'int',
    JSON '80000',
    JSON '{"min":2000,"max":2000000,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.recoveryBand',
    'number',
    JSON '0.8',
    JSON '{"min":0.5,"max":0.95,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.softThresholdPct',
    'number',
    JSON '0.7',
    JSON '{"min":0.1,"max":1,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.summaryModel',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.summaryProvider',
    'enum',
    JSON '"rule"',
    JSON '{"enum":["llm","rule"],"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.defaults.summaryTimeoutMs',
    'int',
    JSON '15000',
    JSON '{"min":1000,"max":60000,"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.imageProfile',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.imageProvider',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.modelParams',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.models',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.profile',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.providerModelBindings',
    'string',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user', 'workspace'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'model-config.templates',
    'string',
    NULL,
    JSON '{"locked":"clear","mode":"reject"}',
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'pricing.models',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance'],
    FALSE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'rag.chunkOverlap',
    'int',
    JSON '200',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'rag.chunkSize',
    'int',
    JSON '1000',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'rag.minScore',
    'number',
    JSON '0',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'rag.topK',
    'int',
    JSON '5',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'user-preference.memoryInjectionOptOut',
    'bool',
    JSON 'false',
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'user-preference.language',
    'string',
    JSON '"zh-CN"',
    JSON '{"pattern":"^[a-z]{2}(-[A-Z][a-z]+)?$","mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'user-preference.layout.global',
    'json',
    NULL,
    JSON '{"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

MERGE INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only,
    session_surface, session_overridable
) KEY ("key") VALUES (
    'user-preference.theme',
    'enum',
    JSON '"system"',
    JSON '{"enum":["dark","light","system"],"mode":"reject"}',
    ARRAY['instance', 'user'],
    TRUE,
    FALSE,
    FALSE,
    FALSE
);

