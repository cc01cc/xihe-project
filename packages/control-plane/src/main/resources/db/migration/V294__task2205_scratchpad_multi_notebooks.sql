-- task-2205 / WUI-024 + WUI-025: one private container per owner, many independent notebooks.
--
-- The old scratchpad_notebooks table held exactly one document per owner. It becomes the
-- container (owner + instance scope only), and every old document row is copied into the new
-- scratchpad_notebooks table as the owner's default notebook. The old row id is retained as the
-- notebook id so existing security notices, consents and admin-read references keep pointing at
-- the same text unit.
--
-- Expiry and manual archive are soft delete: archived_at is set, the body remains in the row, and
-- restore clears archived_at. No scheduled or API path hard-deletes a notebook.

ALTER TABLE scratchpad_notebooks RENAME TO scratchpad_containers;
ALTER TABLE scratchpad_containers RENAME CONSTRAINT scratchpad_notebooks_pkey
    TO scratchpad_containers_pkey;
ALTER TABLE scratchpad_containers RENAME CONSTRAINT uq_scratchpad_notebook_owner
    TO uq_scratchpad_container_owner;
ALTER POLICY scratchpad_notebooks_principal_isolation ON scratchpad_containers
    RENAME TO scratchpad_containers_principal_isolation;
DROP INDEX idx_scratchpad_notebook_expiry;

CREATE TABLE scratchpad_notebooks (
    id                   UUID         PRIMARY KEY,
    container_id         UUID         NOT NULL
        REFERENCES scratchpad_containers (id) ON DELETE CASCADE,
    title                VARCHAR(200) NOT NULL
        CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    body_markdown        TEXT         NOT NULL DEFAULT '',
    revision             BIGINT       NOT NULL DEFAULT 0 CHECK (revision >= 0),
    last_op_key          VARCHAR(128),
    last_op_hash         VARCHAR(64)
        CHECK (last_op_hash IS NULL OR last_op_hash ~ '^[0-9a-f]{64}$'),
    ttl_days             SMALLINT     NOT NULL DEFAULT 7 CHECK (ttl_days IN (3, 7, 14)),
    expires_at           TIMESTAMPTZ  NOT NULL,
    archived_at          TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_scratchpad_notebook_capacity
        CHECK (octet_length(body_markdown) <= 1048576),
    CONSTRAINT uq_scratchpad_notebook_container_title
        UNIQUE (container_id, title)
);

CREATE INDEX idx_scratchpad_notebook_container_active
    ON scratchpad_notebooks (container_id, updated_at DESC)
    WHERE archived_at IS NULL;
CREATE INDEX idx_scratchpad_notebook_expiry
    ON scratchpad_notebooks (expires_at)
    WHERE archived_at IS NULL;

INSERT INTO scratchpad_notebooks (
    id, container_id, title, body_markdown, revision, last_op_key, last_op_hash,
    ttl_days, expires_at, archived_at, created_at, updated_at
)
SELECT id,
       id,
       'Default notebook',
       body_markdown,
       revision,
       last_op_key,
       last_op_hash,
       ttl_days,
       expires_at,
       COALESCE(deleted_at, CASE WHEN expires_at <= now() THEN expires_at END),
       created_at,
       updated_at
FROM scratchpad_containers;

ALTER TABLE scratchpad_containers
    DROP COLUMN body_markdown,
    DROP COLUMN revision,
    DROP COLUMN last_op_key,
    DROP COLUMN last_op_hash,
    DROP COLUMN ttl_days,
    DROP COLUMN expires_at,
    DROP COLUMN deleted_at;

ALTER TABLE scratchpad_notebooks ENABLE ROW LEVEL SECURITY;
ALTER TABLE scratchpad_notebooks FORCE ROW LEVEL SECURITY;

-- The notebook policy derives its owner from the container. Both the owner branch and the two
-- explicit bypasses (admin read, maintenance) are evaluated on the container row, so no duplicate
-- owner columns can drift from the container.
CREATE POLICY scratchpad_notebooks_principal_isolation
    ON scratchpad_notebooks
    USING (
        EXISTS (
            SELECT 1
            FROM scratchpad_containers container
            WHERE container.id = scratchpad_notebooks.container_id
              AND (
                  (
                      container.owner_principal_type =
                          current_setting('app.principal_type', true)
                      AND container.owner_principal_id =
                          NULLIF(current_setting('app.principal_id', true), '')::uuid
                  )
                  OR current_setting('app.scratchpad_admin_read', true) = 'on'
                  OR current_setting('app.scratchpad_maintenance', true) = 'on'
              )
        )
    )
    WITH CHECK (
        EXISTS (
            SELECT 1
            FROM scratchpad_containers container
            WHERE container.id = scratchpad_notebooks.container_id
              AND container.owner_principal_type =
                  current_setting('app.principal_type', true)
              AND container.owner_principal_id =
                  NULLIF(current_setting('app.principal_id', true), '')::uuid
        )
    );

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scratchpad_containers TO xihe_cp_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scratchpad_notebooks TO xihe_cp_app';
    END IF;
END
$$;

COMMENT ON TABLE scratchpad_containers IS
    'task-2205: one private scratchpad container per owner principal; owner is the only visibility boundary.';
COMMENT ON TABLE scratchpad_notebooks IS
    'task-2205: independent private text units inside one scratchpad container; archived_at is recoverable soft delete.';
