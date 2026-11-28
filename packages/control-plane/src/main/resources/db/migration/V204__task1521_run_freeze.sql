-- task-1521 / DEV-017 §4: the Run's frozen configuration and binding snapshot.
--
-- A Run is admitted once and must never change what it was admitted with. Today's admission
-- snapshot (`chat_runs.context_template_snapshot`) covers the template and the connection only;
-- the Session's frozen configuration was not carried at all, so a Session edit that landed while
-- a Run was in flight could silently change the run's behaviour. This column carries the Session
-- document frozen at admission, and the sibling columns carry the other three facts the gate now
-- reads from the snapshot instead of re-reading the live Session.
--
-- Shape: the same document `sessions.config_snapshot` holds (values{key:{v,src,clamped}} + digest
-- + capturedAt), copied verbatim. Keeping one shape means a Run and its Session can be compared
-- key by key without a translation layer, and `digest` answers "did anything move" in one query.
--
-- DEFAULT '{}' and NOT NULL: an absent snapshot must be distinguishable from "frozen an empty
-- document", and every existing Run predates the freeze. A pre-existing row keeps '{}'
-- (audit-only, exactly the same convention `plugin_snapshot`/`skills_snapshot` already use); no
-- backfill is attempted because the Session configuration at the time of that Run is not
-- recoverable (D-1953: unreleased, no compatibility layer, no invented data).

ALTER TABLE chat_runs
    ADD COLUMN config_snapshot JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD CONSTRAINT ck_chat_runs_config_snapshot_object
        CHECK (jsonb_typeof(config_snapshot) = 'object');

ALTER TABLE chat_runs
    ADD COLUMN permission_snapshot JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD CONSTRAINT ck_chat_runs_permission_snapshot_object
        CHECK (jsonb_typeof(permission_snapshot) = 'object');

ALTER TABLE chat_runs
    ADD COLUMN template_version INTEGER,
    ADD CONSTRAINT ck_chat_runs_template_version_positive
        CHECK (template_version IS NULL OR template_version > 0);

ALTER TABLE chat_runs
    ADD COLUMN model_binding_fingerprint VARCHAR(72),
    ADD CONSTRAINT ck_chat_runs_model_binding_fingerprint_shape
        CHECK (model_binding_fingerprint IS NULL
               OR model_binding_fingerprint ~ '^sha256:[0-9a-f]{64}$');

COMMENT ON COLUMN chat_runs.config_snapshot IS
    'DEV-017 §4: the Session config document frozen at admission (same shape as sessions.config_snapshot); a Session edit after admission never changes this Run';
COMMENT ON COLUMN chat_runs.permission_snapshot IS
    'DEV-017 §4: the permission path frozen at admission (grants + binding atoms + per-hop ceilings); the Run is judged by this, not by live grants';
COMMENT ON COLUMN chat_runs.template_version IS
    'DEV-017 §4: the Context Template revision pinned for this Run; a later bump on the Session never reaches an in-flight Run';
COMMENT ON COLUMN chat_runs.model_binding_fingerprint IS
    'DEV-017 §4: sha256 over (providerConnectionId, connectionRevision, provider, model); API_TYPE_REBIND_REQUIRED compares against this value only';
