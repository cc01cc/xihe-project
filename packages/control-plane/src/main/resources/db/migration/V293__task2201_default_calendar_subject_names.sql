-- task-2201 / WUI-032: a default calendar is named after its subject, not its subject kind.
--
-- Only the historical seed rows are touched: is_default = true and the exact generic names that
-- saveDefault wrote before this change. A user-renamed calendar keeps its name even when it is
-- the default row. The same display-name fallback order is used by CalendarDisplayNameDirectory
-- for newly created defaults: display name, username, then email for humans; principal name for
-- agents.

UPDATE calendars c
SET name = COALESCE(NULLIF(BTRIM(u.name), ''), NULLIF(BTRIM(u.username), ''),
                    NULLIF(BTRIM(u.email), ''), LEFT(c.owner_principal_id::text, 8))
           || ' 的日历',
    updated_at = now()
FROM users u
WHERE c.owner_principal_kind = 'human'
  AND c.owner_principal_id = u.id
  AND c.is_default
  AND c.name = 'human calendar';

UPDATE calendars c
SET name = COALESCE(NULLIF(BTRIM(p.name), ''), LEFT(c.owner_principal_id::text, 8))
           || ' 的日历',
    updated_at = now()
FROM agent_principals p
WHERE c.owner_principal_kind = 'agent'
  AND c.owner_principal_id = p.id
  AND c.is_default
  AND c.name = 'agent calendar';
