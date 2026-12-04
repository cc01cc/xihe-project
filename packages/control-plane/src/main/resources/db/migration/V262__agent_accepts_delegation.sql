-- task-1889: target-side delegation consent.
--
-- The caller's SPAWN_AGENT + action:clone grants answer "may this caller spawn?".
-- This column answers the different, target-owned question: "may this Agent be used as a
-- spawn target?" It defaults to TRUE so the existing delegation graph keeps its behaviour.
-- MVP has no released data, so there is no compatibility layer; every new row inherits the
-- database default and every existing row is backfilled by the default.

ALTER TABLE agent_principals
    ADD COLUMN accepts_delegation BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN agent_principals.accepts_delegation IS
    'task-1889: target-side consent. FALSE refuses a new spawn target before approval parking.';
