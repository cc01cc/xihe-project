-- task-1493 (tool-and-mcp-design §7): the instance-level MCP registry.
-- The instance is the only registration point (design §3). Workspace-level rows stay in
-- mcp_remote_servers / mcp_stdio_servers and are not touched by this migration.
-- credential_id + credential_scope are pre-wired for the future layered resolution
-- (instance -> workspace -> user); MVP writes credential_scope = 'instance' only.

CREATE TABLE mcp_instance_servers (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    transport VARCHAR(16) NOT NULL,
    endpoint VARCHAR(512),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    tool_allowlist TEXT[],
    credential_id UUID,
    credential_scope VARCHAR(16) NOT NULL DEFAULT 'instance',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_mcp_instance_servers_name UNIQUE (name),
    CONSTRAINT ck_mcp_instance_servers_name
        CHECK (length(btrim(name)) BETWEEN 1 AND 255),
    CONSTRAINT ck_mcp_instance_servers_name_reserved
        CHECK (left(name, 2) <> '__'),
    CONSTRAINT ck_mcp_instance_servers_transport
        CHECK (transport IN ('http', 'sse', 'stdio')),
    CONSTRAINT ck_mcp_instance_servers_endpoint
        CHECK (transport = 'stdio' OR endpoint IS NOT NULL),
    CONSTRAINT ck_mcp_instance_servers_tool_allowlist
        CHECK (tool_allowlist IS NULL
               OR array_ndims(tool_allowlist) IS NULL
               OR array_ndims(tool_allowlist) = 1),
    CONSTRAINT ck_mcp_instance_servers_credential_scope
        CHECK (credential_scope IN ('instance', 'workspace', 'user')),
    CONSTRAINT fk_mcp_instance_servers_credential
        FOREIGN KEY (credential_id) REFERENCES credentials (id) ON DELETE RESTRICT
);

-- Phase 2 reads the enabled subset to build the workspace default-on view.
CREATE INDEX ix_mcp_instance_servers_enabled
    ON mcp_instance_servers (enabled) WHERE enabled;
