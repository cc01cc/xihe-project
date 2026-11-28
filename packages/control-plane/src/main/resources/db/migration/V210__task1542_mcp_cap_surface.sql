ALTER TABLE mcp_budget_instance_limits
    DROP CONSTRAINT fk_mcp_budget_instance_limits_server,
    ADD CONSTRAINT ck_mcp_budget_instance_limits_server_name
        CHECK (length(btrim(server_name)) > 0);

ALTER TABLE mcp_budget_caps
    DROP CONSTRAINT fk_mcp_budget_caps_server,
    ADD CONSTRAINT ck_mcp_budget_caps_server_name
        CHECK (length(btrim(server_name)) > 0 AND server_name NOT LIKE '\_\_%' ESCAPE '\');

ALTER TABLE mcp_budget_entries
    ALTER COLUMN workspace_id DROP NOT NULL,
    ALTER COLUMN session_path DROP NOT NULL;
