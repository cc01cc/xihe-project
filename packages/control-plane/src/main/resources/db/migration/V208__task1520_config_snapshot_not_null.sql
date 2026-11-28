-- task-1520 ruling 2 / DEV-017 §3: every Session owns a frozen config snapshot.
--
-- All seven Session creation paths now write one: SessionService create / fork / createWithId,
-- the Spawn and Delegation child sessions, ImportService, and SessionAttachmentAnchorService.
-- Child paths derive from the parent document and never re-merge the upper layers, so a NULL row
-- is a broken invariant rather than a state to tolerate: task-1521 reads this column to freeze a
-- run, and a NULL there would turn into a new special case on the run side.
--
-- Deliberately NO backfill. The document is a layer merge (instance -> user -> workspace ->
-- workspace-default) followed by the declared-constraint clamp, and both halves live in Java
-- (SessionConfigSnapshotService over ConfigKeyRegistry). Re-implementing that in SQL would create
-- a second source of truth for resolution; writing an empty object would store a snapshot that
-- lies about the effective configuration. A database holding pre-V203 rows is therefore rebuilt
-- rather than papered over (D-1953: unreleased, no compatibility layer, no invented data).

DO $$
DECLARE
    missing INTEGER;
BEGIN
    SELECT count(*) INTO missing FROM sessions WHERE config_snapshot IS NULL;
    IF missing > 0 THEN
        RAISE EXCEPTION
            'V208 cannot freeze config_snapshot for % session row(s): the snapshot is computed by merging the configuration layers and clamping the declared constraints in Java, so SQL cannot reconstruct it and an empty document would be a false value. Fix first, then migrate: (a) dev or discardable database -> node scripts/dev-stack.mjs start --stack <n> --reset-db, which rebuilds from an empty schema and replays V1 -> head; (b) a database you must keep -> list them with SELECT id, title, created_at FROM sessions WHERE config_snapshot IS NULL, delete those rows (a child session derives its snapshot from its parent, so an unresolvable parent leaves the child unfixable too), then re-create them through POST /api/v1/workspaces/{workspaceId}/sessions so every row freezes a real snapshot', missing;
    END IF;
END
$$;

ALTER TABLE sessions ALTER COLUMN config_snapshot SET NOT NULL;

COMMENT ON COLUMN sessions.config_snapshot IS
    'DEV-017 §3: frozen session configuration document; every creation path writes one, child sessions inherit the parent (src=inherited), upper-layer changes never rewrite it';
