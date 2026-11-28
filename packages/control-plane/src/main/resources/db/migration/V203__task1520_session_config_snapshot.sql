-- task-1520 / DEV-017 §3: the session configuration snapshot.
--
-- A session is a single configuration document: created by merging the database layers
-- (instance → user → workspace-default → workspace), applying the declared default and the
-- declaration constraint, then written once as this column. Session reads return this column;
-- they never re-resolve the upper layers (no recompute-on-read compatibility branch).

ALTER TABLE sessions ADD COLUMN config_snapshot JSONB;

COMMENT ON COLUMN sessions.config_snapshot IS
    'DEV-017 §3: frozen session configuration (values{key:{v,src,clamped}} + digest); upper-layer changes never rewrite an existing session';
