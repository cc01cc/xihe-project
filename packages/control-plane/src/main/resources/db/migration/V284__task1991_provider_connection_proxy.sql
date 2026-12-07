-- task-1991 / D-2019: per-connection Provider proxy selection.
--
-- NULL means "inherit the existing three-layer proxy policy at Run admission". A non-null value
-- is either `direct` or `proxy:<key>` and is validated against the instance boundary before it is
-- stored. The actual endpoint and credential remain in proxy_registry; this column is only the
-- selection, never a second proxy store and never a credential value.

ALTER TABLE provider_connections
    ADD COLUMN proxy_selection VARCHAR(80);

ALTER TABLE provider_connections
    ADD CONSTRAINT ck_provider_connections_proxy_selection
        CHECK (proxy_selection IS NULL
               OR proxy_selection = 'direct'
               OR proxy_selection ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$');

COMMENT ON COLUMN provider_connections.proxy_selection IS
    'D-2019 Provider connection proxy choice: NULL inherits the three-layer policy; otherwise direct or proxy:<key>.';
