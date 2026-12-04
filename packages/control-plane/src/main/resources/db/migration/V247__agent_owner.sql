-- task-1855 / D-2002: Agent Owner is a field-derived ownership relation, never a role name.
--
-- MVP has no released data, but a live dev database may contain agents whose creator is the only
-- honest owner candidate available. The backfill below accepts only creators that are ACTIVE,
-- non-soft-deleted humans; if that is absent it resolves the nearest human org-unit ancestor, then
-- the instance owner. Anything unresolved aborts the migration instead of leaving an ownerless
-- agent. The application refuses new agents unless the same chain reaches an ACTIVE human.

ALTER TABLE agent_principals
    ADD COLUMN agent_owner_user_id UUID;

WITH creator_candidate AS (
    SELECT p.id AS principal_id,
           u.id AS candidate_id,
           0 AS rank, 0 AS priority
    FROM agent_principals p
    JOIN users u ON u.id = CAST(p.created_by_user_id AS UUID)
    WHERE u.status = 'ACTIVE' AND u.deleted_at IS NULL
),
org_parent_candidate AS (
    SELECT p.id AS principal_id, parent_user.id AS candidate_id, 1 AS rank,
           -ancestor.depth AS priority
    FROM agent_principals p
    JOIN org_unit_members m
      ON m.member_kind = 'agent_principal' AND m.member_id = p.id
    JOIN org_units child ON child.id = m.org_unit_id
    JOIN org_units ancestor ON child.path <@ ancestor.path AND ancestor.id <> child.id
    JOIN org_unit_members parent_membership
      ON parent_membership.org_unit_id = ancestor.id
     AND parent_membership.member_kind = 'human'
    JOIN users parent_user
      ON parent_user.id = parent_membership.member_id
     AND parent_user.status = 'ACTIVE'
     AND parent_user.deleted_at IS NULL
    WHERE NOT EXISTS (
        SELECT 1 FROM creator_candidate previous
        WHERE previous.principal_id = p.id
    )
),
workspace_owner_candidate AS (
    SELECT p.id AS principal_id, binding.subject_id AS candidate_id, 2 AS rank, 0 AS priority
    FROM agent_principals p
    JOIN workspace_agents wa ON wa.principal_id = p.id
    JOIN grant_preset_bindings binding
      ON binding.subject_type = 'user'
     AND binding.scope_type = 'workspace'
     AND binding.scope_id = wa.workspace_id
    JOIN grant_presets preset ON preset.id = binding.role_id AND preset.name = 'WS_OWNER'
    JOIN users owner_user
      ON owner_user.id = binding.subject_id
     AND owner_user.status = 'ACTIVE'
     AND owner_user.deleted_at IS NULL
    WHERE NOT EXISTS (
        SELECT 1 FROM creator_candidate previous
        WHERE previous.principal_id = p.id
    )
      AND NOT EXISTS (
          SELECT 1 FROM org_parent_candidate previous
          WHERE previous.principal_id = p.id
      )
),
instance_candidate AS (
    SELECT p.id AS principal_id, o.owner_user_id AS candidate_id, 3 AS rank, 0 AS priority
    FROM agent_principals p
    JOIN instance_owner o ON o.id = 1
    JOIN users u ON u.id = o.owner_user_id
    WHERE u.status = 'ACTIVE' AND u.deleted_at IS NULL
      AND NOT EXISTS (
          SELECT 1 FROM creator_candidate previous
          WHERE previous.principal_id = p.id
      )
      AND NOT EXISTS (
          SELECT 1 FROM org_parent_candidate previous
          WHERE previous.principal_id = p.id
      )
      AND NOT EXISTS (
          SELECT 1 FROM workspace_owner_candidate previous
          WHERE previous.principal_id = p.id
      )
),
resolved AS (
    SELECT principal_id, candidate_id, rank, priority,
           row_number() OVER (PARTITION BY principal_id
                              ORDER BY rank, priority, candidate_id) AS row_no
    FROM (
        SELECT principal_id, candidate_id, rank, priority FROM creator_candidate
        UNION ALL
        SELECT principal_id, candidate_id, rank, priority FROM org_parent_candidate
        UNION ALL
        SELECT principal_id, candidate_id, rank, priority FROM workspace_owner_candidate
        UNION ALL
        SELECT principal_id, candidate_id, rank, priority FROM instance_candidate
    ) candidates
)
UPDATE agent_principals p
SET agent_owner_user_id = r.candidate_id
FROM resolved r
WHERE p.id = r.principal_id
  AND r.row_no = 1
  AND p.agent_owner_user_id IS NULL;

DO $$
DECLARE unresolved integer;
BEGIN
    SELECT count(*) INTO unresolved
    FROM agent_principals p
    LEFT JOIN users owner ON owner.id = p.agent_owner_user_id
    WHERE p.agent_owner_user_id IS NULL
       OR owner.id IS NULL
       OR owner.status <> 'ACTIVE'
       OR owner.deleted_at IS NOT NULL
       OR owner.id = p.id;

    IF unresolved > 0 THEN
        RAISE EXCEPTION
            'V247 cannot resolve Agent Owner for % agent_principal row(s); '
            'make the creator/org parent/workspace WS_OWNER/instance owner an ACTIVE human, then restart',
            unresolved;
    END IF;
END $$;

ALTER TABLE agent_principals
    ALTER COLUMN agent_owner_user_id SET NOT NULL;

ALTER TABLE agent_principals
    ADD CONSTRAINT fk_agent_principals_agent_owner
    FOREIGN KEY (agent_owner_user_id) REFERENCES users (id) ON DELETE RESTRICT;

-- SECURITY: arbitrary roles and grants are JSON documents; the FK alone cannot prove the
-- referenced row is a human account or is active. Enforce the create/transfer invariant in the
-- database as well, so no application path can persist a disabled owner.
CREATE OR REPLACE FUNCTION xihe_agent_owner_must_be_active_human()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.agent_owner_user_id IS NULL
       OR NEW.agent_owner_user_id = NEW.id
       OR NOT EXISTS (
           SELECT 1 FROM users u
           WHERE u.id = NEW.agent_owner_user_id
             AND u.status = 'ACTIVE'
             AND u.deleted_at IS NULL
       ) THEN
        RAISE EXCEPTION 'agent_principals.agent_owner_user_id must reference an ACTIVE human'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_agent_principals_owner_active
    BEFORE INSERT OR UPDATE OF agent_owner_user_id
    ON agent_principals
    FOR EACH ROW
    EXECUTE FUNCTION xihe_agent_owner_must_be_active_human();

ALTER TABLE agent_principals
    ADD CONSTRAINT ck_agent_principals_owner_is_human
    CHECK (agent_owner_user_id IS DISTINCT FROM id);

CREATE INDEX idx_agent_principals_agent_owner
    ON agent_principals (agent_owner_user_id);
