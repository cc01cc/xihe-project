-- task-1524 (DEV-018 §2.3/§3): MCP budget limits, caps, counters and the append-only entry ledger.
-- Caps are upper bounds, not allocations: every call is tested against each node of its session
-- path and siblings share the same pool. Counters are a projection of entries and must be
-- rebuildable from them. The instance scope has no row id, so its counter rows use a deterministic
-- name-derived UUID in scope_id; server_name remains the real instance key.

CREATE TABLE mcp_budget_instance_limits (
    server_name      VARCHAR(255) NOT NULL,
    period           VARCHAR(16)  NOT NULL,
    max_calls        BIGINT,
    max_tokens       BIGINT,
    max_bytes        BIGINT,
    depth_limit      SMALLINT     NOT NULL DEFAULT 3,
    run_fanout_limit SMALLINT     NOT NULL DEFAULT 8,
    PRIMARY KEY (server_name, period),
    CONSTRAINT ck_mcp_budget_instance_limits_period
        CHECK (period IN ('day', 'month')),
    CONSTRAINT ck_mcp_budget_instance_limits_values CHECK (
        (max_calls IS NULL OR max_calls >= 0)
        AND (max_tokens IS NULL OR max_tokens >= 0)
        AND (max_bytes IS NULL OR max_bytes >= 0)
    ),
    CONSTRAINT ck_mcp_budget_instance_limits_depth CHECK (depth_limit > 0),
    CONSTRAINT ck_mcp_budget_instance_limits_fanout CHECK (run_fanout_limit > 0),
    CONSTRAINT fk_mcp_budget_instance_limits_server
        FOREIGN KEY (server_name) REFERENCES mcp_instance_servers (name)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE TABLE mcp_budget_caps (
    scope_kind  VARCHAR(16)  NOT NULL,
    scope_id    UUID         NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    max_calls   BIGINT,
    max_tokens  BIGINT,
    max_bytes   BIGINT,
    soft_pct    SMALLINT     NOT NULL DEFAULT 80,
    PRIMARY KEY (scope_kind, scope_id, server_name),
    CONSTRAINT ck_mcp_budget_caps_kind
        CHECK (scope_kind IN ('workspace', 'session', 'run')),
    CONSTRAINT ck_mcp_budget_caps_values CHECK (
        (max_calls IS NULL OR max_calls >= 0)
        AND (max_tokens IS NULL OR max_tokens >= 0)
        AND (max_bytes IS NULL OR max_bytes >= 0)
    ),
    CONSTRAINT ck_mcp_budget_caps_soft_pct CHECK (soft_pct BETWEEN 0 AND 100),
    CONSTRAINT fk_mcp_budget_caps_server
        FOREIGN KEY (server_name) REFERENCES mcp_instance_servers (name)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE TABLE mcp_budget_counters (
    scope_kind      VARCHAR(16)  NOT NULL,
    scope_id        UUID         NOT NULL,
    server_name     VARCHAR(255) NOT NULL,
    window_start    TIMESTAMPTZ  NOT NULL,
    reserved_calls  BIGINT       NOT NULL DEFAULT 0,
    reserved_tokens BIGINT       NOT NULL DEFAULT 0,
    reserved_bytes  BIGINT       NOT NULL DEFAULT 0,
    settled_calls   BIGINT       NOT NULL DEFAULT 0,
    settled_tokens  BIGINT       NOT NULL DEFAULT 0,
    settled_bytes   BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (scope_kind, scope_id, server_name, window_start),
    CONSTRAINT ck_mcp_budget_counters_kind
        CHECK (scope_kind IN ('instance', 'workspace', 'session', 'run')),
    CONSTRAINT ck_mcp_budget_counters_nonneg CHECK (
        reserved_calls >= 0 AND reserved_tokens >= 0 AND reserved_bytes >= 0
        AND settled_calls >= 0 AND settled_tokens >= 0 AND settled_bytes >= 0
    )
);

CREATE TABLE mcp_budget_entries (
    id                UUID PRIMARY KEY,
    -- Association key only: the legacy operation ledger (operation_items) was retired in V56,
    -- so this column stays a plain correlation id with no foreign key (task-1532).
    operation_item_id UUID NOT NULL,
    phase             VARCHAR(16) NOT NULL,
    workspace_id      UUID NOT NULL,
    server_name       VARCHAR(255) NOT NULL,
    principal_id      UUID,
    run_id            UUID,
    session_id        UUID,
    session_path      TEXT NOT NULL,
    calls             BIGINT NOT NULL DEFAULT 0,
    tokens            BIGINT NOT NULL DEFAULT 0,
    bytes             BIGINT NOT NULL DEFAULT 0,
    outcome           VARCHAR(16),
    cap_level         VARCHAR(16),
    created_at        TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_mcp_budget_entries_phase
        CHECK (phase IN ('reserved', 'settled', 'released')),
    CONSTRAINT ck_mcp_budget_entries_outcome
        CHECK (outcome IS NULL OR outcome IN ('success', 'failed', 'timeout', 'rejected')),
    CONSTRAINT ck_mcp_budget_entries_cap_level
        CHECK (cap_level IS NULL OR cap_level IN ('instance', 'workspace', 'session', 'run')),
    CONSTRAINT ck_mcp_budget_entries_cost CHECK (
        calls >= 0 AND tokens >= 0 AND bytes >= 0
    ),
    CONSTRAINT ck_mcp_budget_entries_path
        CHECK (length(btrim(session_path)) > 0),
    CONSTRAINT uq_mcp_budget_entries_phase
        UNIQUE (operation_item_id, phase)
);

CREATE INDEX ix_mcp_budget_entries_workspace
    ON mcp_budget_entries (workspace_id, created_at);
CREATE INDEX ix_mcp_budget_entries_path
    ON mcp_budget_entries (session_path text_pattern_ops);
