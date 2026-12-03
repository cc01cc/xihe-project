ALTER TABLE scratchpad_notes
    RENAME COLUMN workspace_id TO context_workspace_id;

ALTER TABLE scratchpad_notes
    ALTER COLUMN context_workspace_id DROP NOT NULL;

ALTER TABLE scratchpad_notes
    ADD COLUMN home_scope varchar(16) NOT NULL DEFAULT 'instance'
        CHECK (home_scope = 'instance');

ALTER TABLE scratchpad_notes
    ADD COLUMN ttl_days smallint NOT NULL DEFAULT 7
        CHECK (ttl_days IN (3, 7, 14));

ALTER TABLE scratchpad_notes
    DROP CONSTRAINT scratchpad_notes_workspace_id_fkey;

ALTER TABLE scratchpad_notes
    ADD CONSTRAINT scratchpad_notes_context_workspace_id_fkey
        FOREIGN KEY (context_workspace_id) REFERENCES workspaces(id) ON DELETE SET NULL;

DROP INDEX idx_scratchpad_owner_workspace_updated;

CREATE INDEX idx_scratchpad_owner_updated
    ON scratchpad_notes (owner_principal_type, owner_principal_id, updated_at DESC);

CREATE INDEX idx_scratchpad_owner_context_updated
    ON scratchpad_notes
    (owner_principal_type, owner_principal_id, context_workspace_id, updated_at DESC);

DROP POLICY scratchpad_notes_workspace_isolation ON scratchpad_notes;

CREATE POLICY scratchpad_notes_principal_isolation
    ON scratchpad_notes
    USING (
        (
            owner_principal_type = current_setting('app.principal_type', true)
            AND owner_principal_id =
                NULLIF(current_setting('app.principal_id', true), '')::uuid
        )
        OR current_setting('app.scratchpad_admin_read', true) = 'on'
        OR current_setting('app.scratchpad_maintenance', true) = 'on'
    )
    WITH CHECK (
        owner_principal_type = current_setting('app.principal_type', true)
        AND owner_principal_id =
            NULLIF(current_setting('app.principal_id', true), '')::uuid
    );
