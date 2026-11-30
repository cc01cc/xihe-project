-- task-1676: instance registry materialization + installable MCP packages.
--
-- One execution truth: mcp_instance_servers is the registration source. The existing
-- mcp_stdio_servers / mcp_remote_servers rows become a derived projection for the runtime and
-- proxy read faces; mcp_workspace_materializations records which rows this service owns.

ALTER TABLE mcp_instance_servers
    ADD COLUMN command VARCHAR(512),
    ADD COLUMN args TEXT[],
    ADD COLUMN cwd VARCHAR(1024),
    ADD COLUMN package_id VARCHAR(128),
    ADD COLUMN package_version VARCHAR(64),
    ADD COLUMN package_digest VARCHAR(64),
    ADD COLUMN catalog_id VARCHAR(128);

CREATE TABLE mcp_packages (
    id UUID PRIMARY KEY,
    package_id VARCHAR(128) NOT NULL,
    version VARCHAR(64) NOT NULL,
    digest VARCHAR(64) NOT NULL,
    source_kind VARCHAR(16) NOT NULL,
    source_ref VARCHAR(1024) NOT NULL,
    install_path VARCHAR(1024) NOT NULL,
    manifest JSONB NOT NULL,
    size_bytes BIGINT NOT NULL,
    installed_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_mcp_packages_id_version UNIQUE (package_id, version),
    CONSTRAINT uq_mcp_packages_id_digest UNIQUE (package_id, digest),
    CONSTRAINT ck_mcp_packages_source_kind CHECK (source_kind IN ('url', 'directory')),
    CONSTRAINT ck_mcp_packages_size CHECK (size_bytes >= 0)
);

CREATE INDEX ix_mcp_packages_id_installed
    ON mcp_packages (package_id, installed_at DESC);

ALTER TABLE mcp_instance_servers
    ADD CONSTRAINT fk_mcp_instance_servers_package
    FOREIGN KEY (package_id, package_version)
    REFERENCES mcp_packages (package_id, version)
    ON DELETE RESTRICT;

CREATE TABLE mcp_workspace_materializations (
    workspace_id UUID NOT NULL,
    instance_id UUID NOT NULL,
    transport VARCHAR(16) NOT NULL,
    server_name VARCHAR(255) NOT NULL,
    row_id UUID NOT NULL,
    synced_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (workspace_id, instance_id),
    CONSTRAINT ck_mcp_workspace_materializations_transport
        CHECK (transport IN ('http', 'sse', 'stdio'))
);

CREATE INDEX ix_mcp_workspace_materializations_row
    ON mcp_workspace_materializations (workspace_id, row_id);

CREATE TABLE mcp_workspace_materialization_state (
    workspace_id UUID PRIMARY KEY,
    catalog_hash CHAR(64) NOT NULL,
    synced_at TIMESTAMPTZ NOT NULL
);
