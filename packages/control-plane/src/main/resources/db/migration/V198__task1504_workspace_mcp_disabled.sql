-- task-1504 (tool-and-mcp-design §7): workspace MCP close-list.
-- The instance registry is default-on for every workspace; a workspace only stores the
-- names it turns off. There is no per-workspace copy of the catalog, so a newly registered
-- instance server is effective immediately without backfilling anything.
--
-- Deleting an instance server removes every close-list row that referenced it (ON DELETE
-- CASCADE on the unique registry name), and disabling an instance server is handled by the
-- effective-list read filter, so neither path leaves a dangling entry.

CREATE TABLE workspace_mcp_disabled (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_workspace_mcp_disabled_workspace_server
        UNIQUE (workspace_id, server_name),
    CONSTRAINT ck_workspace_mcp_disabled_server_name
        CHECK (length(btrim(server_name)) BETWEEN 1 AND 255),
    CONSTRAINT fk_workspace_mcp_disabled_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_workspace_mcp_disabled_server
        FOREIGN KEY (server_name) REFERENCES mcp_instance_servers (name)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_workspace_mcp_disabled_workspace
    ON workspace_mcp_disabled (workspace_id);
