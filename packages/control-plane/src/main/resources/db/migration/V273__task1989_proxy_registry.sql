-- task-1989 (D-2004 §2): the instance proxy registry and the three-layer proxy policy.
--
-- One registry row per approved proxy. The credential is a reference only: no secret value, no
-- username/password column, no resolved address column. `protocol` is deliberately limited to
-- HTTP/HTTPS/CONNECT/SOCKS5; SOCKS5H is rejected by the check constraint because a proxy-side DNS
-- lookup would bypass the local IP pinning that Provider egress relies on (D-2004 §3).
--
-- `exit_kind` names the product egress the row is approved for. Provider connection, Remote MCP and
-- managed Node download share the registry but keep separate selection rows below: D-2004 §1 forbids
-- one generic proxy form that claims to cover every egress.

CREATE TABLE proxy_registry (
    id              UUID         PRIMARY KEY,
    proxy_key       VARCHAR(64)  NOT NULL,
    label           VARCHAR(255) NOT NULL,
    protocol        VARCHAR(16)  NOT NULL,
    host            VARCHAR(255) NOT NULL,
    port            INT          NOT NULL,
    credential_id   UUID,
    no_proxy        TEXT[],
    exit_kind       VARCHAR(32)  NOT NULL,
    health_status   VARCHAR(24)  NOT NULL DEFAULT 'unknown',
    health_message  VARCHAR(512),
    health_checked_at TIMESTAMPTZ,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    revision        BIGINT       NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_proxy_registry_key UNIQUE (proxy_key),
    CONSTRAINT ck_proxy_registry_key
        CHECK (proxy_key ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'
               AND right(proxy_key, 1) !~ '[._-]'),
    CONSTRAINT ck_proxy_registry_label
        CHECK (length(btrim(label)) BETWEEN 1 AND 255),
    CONSTRAINT ck_proxy_registry_protocol
        CHECK (protocol IN ('http', 'https', 'connect', 'socks5')),
    CONSTRAINT ck_proxy_registry_host
        CHECK (length(btrim(host)) BETWEEN 1 AND 255),
    CONSTRAINT ck_proxy_registry_port
        CHECK (port BETWEEN 1 AND 65535),
    CONSTRAINT ck_proxy_registry_exit_kind
        CHECK (exit_kind IN ('provider_connection', 'remote_mcp', 'node_download')),
    CONSTRAINT ck_proxy_registry_health_status
        CHECK (health_status IN ('unknown', 'healthy', 'unreachable', 'auth_failed', 'disabled')),
    CONSTRAINT ck_proxy_registry_no_proxy_dimensions
        CHECK (no_proxy IS NULL
               OR array_ndims(no_proxy) IS NULL
               OR array_ndims(no_proxy) = 1),
    CONSTRAINT fk_proxy_registry_credential
        FOREIGN KEY (credential_id) REFERENCES credentials (id) ON DELETE RESTRICT
);

COMMENT ON TABLE proxy_registry IS
    'D-2004 §2 instance proxy registry: one approved proxy per exit kind; credentials are references only.';
COMMENT ON COLUMN proxy_registry.no_proxy IS
    'Host suffixes / CIDR entries that bypass this proxy; matching happens in ProxyNoProxyMatcher.';

CREATE INDEX ix_proxy_registry_exit_kind
    ON proxy_registry (exit_kind, enabled);

-- Instance default plus the hard boundary. One row per exit kind; the instance is a singleton.
-- `approved_proxy_ids` is the approved set a workspace may narrow within. `allow_direct` decides
-- whether `direct` is a legal member of that set. Keeping both the ids and the flag on one row
-- avoids a second "which proxies are approved" table drifting from the default.
CREATE TABLE proxy_instance_policy (
    exit_kind           VARCHAR(32)  PRIMARY KEY,
    default_selection   VARCHAR(74)  NOT NULL,
    approved_proxy_keys TEXT[]       NOT NULL DEFAULT '{}',
    allow_direct        BOOLEAN      NOT NULL DEFAULT TRUE,
    revision            BIGINT       NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_proxy_instance_policy_exit_kind
        CHECK (exit_kind IN ('provider_connection', 'remote_mcp', 'node_download')),
    CONSTRAINT ck_proxy_instance_policy_default_selection
        CHECK (default_selection = 'direct'
               OR default_selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'),
    CONSTRAINT ck_proxy_instance_policy_approved
        CHECK (array_ndims(approved_proxy_keys) IS NULL
               OR array_ndims(approved_proxy_keys) = 1)
);

COMMENT ON TABLE proxy_instance_policy IS
    'D-2004 §2 instance default proxy plus hard boundary per exit kind; workspaces may only narrow.';

-- The workspace row is a selection inside the instance boundary. NULL means "inherit the instance
-- default"; it never means "unbounded". A workspace may not store a proxy the instance has not
-- approved, and it may not widen `allow_direct`.
CREATE TABLE proxy_workspace_policy (
    workspace_id   UUID         NOT NULL,
    exit_kind      VARCHAR(32)  NOT NULL,
    selection      VARCHAR(74),
    revision       BIGINT       NOT NULL DEFAULT 1,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (workspace_id, exit_kind),
    CONSTRAINT fk_proxy_workspace_policy_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT ck_proxy_workspace_policy_exit_kind
        CHECK (exit_kind IN ('provider_connection', 'remote_mcp', 'node_download')),
    CONSTRAINT ck_proxy_workspace_policy_selection
        CHECK (selection IS NULL
               OR selection = 'direct'
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$')
);

COMMENT ON TABLE proxy_workspace_policy IS
    'D-2004 §2 workspace narrowing inside the instance approved set; NULL inherits the instance default.';

-- The session row carries the final selection only. It has no min/max columns and no approved
-- list: a session cannot define a new boundary (D-2004 §2, rejection rule for "session defines
-- new upper/lower bounds").
CREATE TABLE proxy_session_selection (
    session_id     UUID         NOT NULL,
    exit_kind      VARCHAR(32)  NOT NULL,
    selection      VARCHAR(74)  NOT NULL,
    revision       BIGINT       NOT NULL DEFAULT 1,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (session_id, exit_kind),
    CONSTRAINT fk_proxy_session_selection_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT ck_proxy_session_selection_exit_kind
        CHECK (exit_kind IN ('provider_connection', 'remote_mcp', 'node_download')),
    CONSTRAINT ck_proxy_session_selection_selection
        CHECK (selection = 'direct'
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$')
);

COMMENT ON TABLE proxy_session_selection IS
    'D-2004 §2 session final proxy selection; no new boundaries can be declared here.';

-- Run freeze mirrors DEV-017 §4: the value is copied at admission and is not re-resolved later.
-- A registry edit or a default change after admission must not change what a started run uses.
-- The row stores the selection and the registry revision it was resolved against, so an audit can
-- tell "still the same proxy definition" from "the selection survived but the target changed".
CREATE TABLE proxy_run_freeze (
    run_id           UUID         NOT NULL,
    exit_kind        VARCHAR(32)  NOT NULL,
    selection        VARCHAR(74)  NOT NULL,
    registry_revision BIGINT      NOT NULL DEFAULT 0,
    frozen_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (run_id, exit_kind),
    CONSTRAINT fk_proxy_run_freeze_run
        FOREIGN KEY (run_id) REFERENCES chat_runs (id) ON DELETE CASCADE,
    CONSTRAINT ck_proxy_run_freeze_exit_kind
        CHECK (exit_kind IN ('provider_connection', 'remote_mcp', 'node_download')),
    CONSTRAINT ck_proxy_run_freeze_selection
        CHECK (selection = 'direct'
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$')
);

COMMENT ON TABLE proxy_run_freeze IS
    'D-2004 §4 Run-frozen proxy selection; later registry or default edits never change this row.';

INSERT INTO proxy_instance_policy (exit_kind, default_selection, approved_proxy_keys, allow_direct)
VALUES ('provider_connection', 'direct', '{}', TRUE),
       ('remote_mcp', 'direct', '{}', TRUE),
       ('node_download', 'direct', '{}', TRUE);
