-- D-2034 / task-2136: make system the MVP outbound proxy mode.
--
-- `system` follows the host's static HTTP(S)_PROXY environment and falls back to direct when
-- none is configured. `direct` bypasses the environment. `proxy:<key>` remains the post-MVP
-- registry form; the MVP does not expose it.

ALTER TABLE provider_connections
    DROP CONSTRAINT ck_provider_connections_proxy_selection;

ALTER TABLE provider_connections
    ADD CONSTRAINT ck_provider_connections_proxy_selection
        CHECK (proxy_selection IS NULL
               OR proxy_selection IN ('system', 'direct')
               OR proxy_selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

COMMENT ON COLUMN provider_connections.proxy_selection IS
    'D-2034 Provider outbound mode: NULL/system follows the host proxy; direct bypasses it. proxy:<key> is post-MVP.';

ALTER TABLE proxy_instance_policy
    DROP CONSTRAINT ck_proxy_instance_policy_default_selection;

ALTER TABLE proxy_instance_policy
    ADD CONSTRAINT ck_proxy_instance_policy_default_selection
        CHECK (default_selection IN ('system', 'direct')
               OR default_selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

ALTER TABLE proxy_workspace_policy
    DROP CONSTRAINT ck_proxy_workspace_policy_selection;

ALTER TABLE proxy_workspace_policy
    ADD CONSTRAINT ck_proxy_workspace_policy_selection
        CHECK (selection IS NULL
               OR selection IN ('system', 'direct')
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

ALTER TABLE proxy_session_selection
    DROP CONSTRAINT ck_proxy_session_selection_selection;

ALTER TABLE proxy_session_selection
    ADD CONSTRAINT ck_proxy_session_selection_selection
        CHECK (selection IN ('system', 'direct')
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

ALTER TABLE proxy_run_freeze
    DROP CONSTRAINT ck_proxy_run_freeze_selection;

ALTER TABLE proxy_run_freeze
    ADD CONSTRAINT ck_proxy_run_freeze_selection
        CHECK (selection IN ('system', 'direct')
               OR selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

UPDATE proxy_instance_policy
SET default_selection = 'system',
    revision = revision + 1
WHERE default_selection = 'direct';

COMMENT ON TABLE proxy_instance_policy IS
    'D-2034 instance outbound mode: system follows the host proxy, direct bypasses it; registry narrowing is post-MVP.';
