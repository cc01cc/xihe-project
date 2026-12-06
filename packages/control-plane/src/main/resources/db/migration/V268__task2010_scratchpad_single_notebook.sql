-- D-2006 / task-2010: the temporary notebook is one private Markdown document per principal.
--
-- The multi-note model (scratchpad_notes) is retired in this single migration. MVP is unreleased,
-- so there is no compatibility layer: no alias, no dual read/write, no surviving scratchpad_notes
-- reference in active source. Existing note rows, if any, collapse into their owner's notebook as
-- a one-time import block instead of being silently dropped.
--
-- Ownership shape is unchanged from task-1800: the owner principal is the visibility boundary and
-- the row is instance-scoped. A human owner owns one notebook; an Agent principal owns one notebook;
-- an Agent operating in the acting-user partition writes the *acting user's* notebook and therefore
-- never needs (and never gets) a third row for the same document.

CREATE TABLE scratchpad_notebooks (
    id                   UUID         PRIMARY KEY,
    owner_principal_type VARCHAR(24)  NOT NULL
        CHECK (owner_principal_type IN ('user', 'agent_principal')),
    owner_principal_id   UUID         NOT NULL,
    home_scope           VARCHAR(16)  NOT NULL DEFAULT 'instance'
        CHECK (home_scope = 'instance'),
    -- A cleared notebook keeps an empty document rather than a NULL: "no content yet" and
    -- "the owner cleared it" are the same readable state, and the revision carries the history.
    body_markdown        TEXT         NOT NULL DEFAULT '',
    revision             BIGINT       NOT NULL DEFAULT 0 CHECK (revision >= 0),
    -- Capacity is an explicit ceiling (the same 1 MiB the multi-note model allowed per owner).
    -- Writes that would cross it fail closed; content is never silently truncated.
    CONSTRAINT ck_scratchpad_notebook_capacity
        CHECK (octet_length(body_markdown) <= 1048576),
    ttl_days             SMALLINT     NOT NULL DEFAULT 7 CHECK (ttl_days IN (3, 7, 14)),
    expires_at           TIMESTAMPTZ  NOT NULL,
    -- D-2006 requirement 2: an append carries the revision it read plus an idempotency key.
    -- The key of the last applied write is what lets a retry of that same write be answered
    -- with the current document instead of a conflict, without a second history table.
    last_op_key          VARCHAR(128),
    last_op_hash         VARCHAR(64)
        CHECK (last_op_hash IS NULL OR last_op_hash ~ '^[0-9a-f]{64}$'),
    -- Soft delete: `clear` and TTL expiry mark the document unreadable and keep the row inside the
    -- recovery window; any later append or replace_range unsets it.
    deleted_at           TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_scratchpad_notebook_owner
        UNIQUE (owner_principal_type, owner_principal_id)
);

CREATE INDEX idx_scratchpad_notebook_expiry ON scratchpad_notebooks (expires_at);

ALTER TABLE scratchpad_notebooks ENABLE ROW LEVEL SECURITY;
ALTER TABLE scratchpad_notebooks FORCE ROW LEVEL SECURITY;

-- Same principal-isolation contract as scratchpad_notes, plus the two named bypasses:
-- break-glass admin read and the scheduled recovery sweep.
CREATE POLICY scratchpad_notebooks_principal_isolation
    ON scratchpad_notebooks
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

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'xihe_cp_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scratchpad_notebooks TO xihe_cp_app';
    END IF;
END
$$;

-- One-time import: collapse every retired note into its owner's single notebook body.
-- The marker block is what requirement 2 asks for; the note title survives as a heading, so the
-- import is readable and attributable instead of an anonymous blob.
-- The retired table carried no FK on the owner pair. A row naming an owner that no longer
-- resolves would import a document nobody can ever read or delete, so that state fails here
-- instead of being silently dropped or silently imported.
DO $$
DECLARE
    orphan_rows INTEGER;
BEGIN
    SELECT count(*) INTO orphan_rows
    FROM scratchpad_notes n
    WHERE n.expires_at > CURRENT_TIMESTAMP
      AND NOT (
        (n.owner_principal_type = 'user'
            AND EXISTS (SELECT 1 FROM users u WHERE u.id = n.owner_principal_id))
        OR (n.owner_principal_type = 'agent_principal'
            AND EXISTS (SELECT 1 FROM agent_principals p WHERE p.id = n.owner_principal_id))
    );
    IF orphan_rows > 0 THEN
        RAISE EXCEPTION
            'V268 cannot import % scratchpad_notes row(s): their owner principal no longer resolves. List them with SELECT id, owner_principal_type, owner_principal_id FROM scratchpad_notes, then decide per row (delete or re-point) before migrating; importing would create a notebook nobody can read or delete.',
            orphan_rows;
    END IF;
END
$$;

INSERT INTO scratchpad_notebooks (
    id, owner_principal_type, owner_principal_id, body_markdown,
    revision, ttl_days, expires_at, created_at, updated_at
)
SELECT gen_random_uuid(),
       owner_principal_type,
       owner_principal_id,
       '## Imported from Scratchpad notes' || E'\n\n'
           || '- one-time import, migration V268 (task-2010)'
           || E'\n- source notes: ' || COUNT(*)::text
           || E'\n- imported at: ' || to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
           || E'\n\n'
           || STRING_AGG(
                  '### ' || title || E'\n\n' || body || E'\n',
                  E'\n---\n\n' ORDER BY updated_at ASC, title ASC
              ),
       1,
       7,
       now() + INTERVAL '7 days',
       now(),
       now()
FROM scratchpad_notes
WHERE expires_at > CURRENT_TIMESTAMP
GROUP BY owner_principal_type, owner_principal_id;

DROP TABLE scratchpad_notes;

-- Security notices and consents switch resource type in the same wave: no scratchpad_note alias
-- may survive next to scratchpad_notebook (D-2006 requirement 9).
-- Retired-type rows go first: a new CHECK is validated against existing rows, and a per-note
-- consent cannot be re-pointed honestly -- it never named the notebook that row now belongs to,
-- and inventing that mapping would grant access the target user never approved (D-2005: no
-- invented data). MVP is unreleased, so the rows are removed rather than guessed.
DELETE FROM agent_user_data_consents WHERE resource_type = 'scratchpad_note';
DELETE FROM human_notifications WHERE security_resource_type = 'scratchpad_note';

ALTER TABLE human_notifications
    DROP CONSTRAINT ck_human_notifications_security_shape;

ALTER TABLE human_notifications
    ADD CONSTRAINT ck_human_notifications_security_shape
        CHECK (
            (
                notification_type = 'trigger'
                AND workspace_id IS NOT NULL
                AND source_event_id IS NOT NULL
                AND delivery_id IS NOT NULL
                AND title IS NOT NULL
                AND audit_log_id IS NULL
                AND actor_user_id IS NULL
                AND agent_principal_id IS NULL
                AND security_resource_type IS NULL
                AND security_resource_id IS NULL
                AND reason IS NULL
                AND accessed_at IS NULL
            )
            OR
            (
                notification_type IN ('agent_owner_access', 'instance_admin_access')
                AND workspace_id IS NULL
                AND source_event_id IS NULL
                AND delivery_id IS NULL
                AND audit_log_id IS NOT NULL
                AND actor_user_id IS NOT NULL
                AND security_resource_type IN ('memory', 'calendar_event', 'scratchpad_notebook')
                AND security_resource_id IS NOT NULL
                AND reason IS NOT NULL
                AND accessed_at IS NOT NULL
            )
        );

ALTER TABLE agent_user_data_consents
    DROP CONSTRAINT agent_user_data_consents_resource_type_check;

ALTER TABLE agent_user_data_consents
    ADD CONSTRAINT ck_agent_user_data_consents_resource_type
        CHECK (resource_type IN ('memory', 'calendar_event', 'scratchpad_notebook'));

COMMENT ON TABLE scratchpad_notebooks IS
    'D-2006/task-2010: one private temporary Markdown notebook per owner principal; untrusted working material, never auto-injected into context.';
