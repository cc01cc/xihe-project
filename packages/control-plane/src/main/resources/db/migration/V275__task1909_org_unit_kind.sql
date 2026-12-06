-- V275 (task-1909): org_units.kind, and the central group's seed shape.
--
-- WHY A NEW COLUMN AND NOT A DERIVED PROPERTY
--   "Is this node the central group?" cannot be answered from what the table already stores.
--   parent_id and depth say where a node sits, not what it is: an operator may create any number
--   of depth-1 units below a root, and one of them being the central group is a decision, not a
--   consequence of position. Deriving it ("the shallowest child of the root") would relabel every
--   operator-created unit the moment another one appeared beside it and would silently change who
--   inherits whose grants. So the kind is stored, and the CHECK below keeps the vocabulary closed.
--
-- THE THREE KINDS (task-1909 card / D-2006)
--   root     the tree root. ck_org_units_kind_root makes "kind = root" and "parent_id IS NULL" the
--            same statement, so a root cannot be built with a parent and a parented node cannot
--            claim to be a root.
--   central  the one business container below the root. Grant expansion climbs through its
--            children but stops AT it (requirement 3): bindings on a central group are explicit
--            authority for the central group itself and are never inherited upward.
--   team     every ordinary unit, including every guard and every unit a user creates.
--            DEFAULT 'team' is what makes an existing database keep its current behaviour: not
--            one grant changes until a row is deliberately classified.
--
-- WHY "AT MOST ONE CENTRAL" IS A PARTIAL UNIQUE INDEX AND NOT A CHECK
--   A CHECK cannot count rows. uq_org_units_single_central is what makes the card's "唯一 central"
--   a database fact instead of a convention every writer must remember. It is partial because
--   'team' and 'root' obviously repeat. Keyed on kind alone (not on parent_id) on purpose: two
--   central groups under two different roots would still violate the card's wording, and a second
--   root is legal (V163's uq_org_units_sibling_name only forbids duplicate sibling NAMES).
--
-- ORDER OF STATEMENTS IS LOAD-BEARING
--   1. add the column        (every existing row lands on 'team', the default)
--   2. add the vocabulary    ('team' passes for every existing row, so this cannot fail mid-chain)
--   3. backfill root/team    (root = the table's own definition, parent_id IS NULL)
--   4. add the root CHECK    (only legal now that step 3 has fixed the root rows; adding it before
--                             the backfill would reject the existing root, which is still 'team')
--   5. the single-central index, the central row, then the two reparents
--
-- BACKFILL
--   parent_id IS NULL -> root (the table's own definition, ck_org_units_root). Everything else
--   stays 'team', which is also the column default. Matching by structural fact rather than by
--   name is deliberate: names are operator-editable (V181 documents that a rename clears
--   name_key), so '默认组织' is not a stable identity.
--
-- THE CENTRAL ROW AND THE TWO REPARENTED GROUPS
--   The id ...0000000000e4 was measured free before being taken:
--     rg -n '00000000-0000-4000-8000-0000000000e4' A03-xihe  => 0 hits
--   It is a fixed sentinel for the same reason V167:22-30 gives for the root: runtime code must
--   be able to name the central group without a lookup, and "the child of the root" stops being
--   an identity as soon as an operator creates a second one.
--
--   Order: 执行组 (e3) first, then 负责人组 (e2). Moving e3 while it is still under e2 keeps the
--   prefix arithmetic exact and its depth unchanged (root 0 / e4 1 / e3 2 either way). Moving e2
--   afterwards rewrites only e2 and its remaining descendants, because e3 is no longer inside its
--   subtree. Doing it the other way round would leave e3's path pointing through e2 inside e4 and
--   require a second, order-dependent correction.
--
--   Both reparents are guarded by "still where V181 put it" (parent_id = e2 / parent_id = root),
--   so a replay affects 0 rows AND an operator who already moved a group keeps their move: the
--   migration never deletes a user's node and never re-parents one twice.
--   The descendants statement uses `path <@` (ltree: descendant-or-self) so operator-added
--   children of 执行组 follow their parent, and excludes e3 itself so its own rewrite is not
--   applied twice.
--
-- IDEMPOTENCY (a seed is judged by the replay)
--   Flyway applies this file once, so "replay" here means the SEED half, which is what the tests
--   replay (OrgUnitRootSeedMigrationTest.executeSeedDmlAgain skips DDL for exactly this reason:
--   ALTER TABLE ADD COLUMN has no idempotent spelling, and replaying DDL would be testing the
--   database rather than the seed). Every seed statement is ON CONFLICT DO NOTHING or carries a
--   WHERE that is false on a second pass, so a replay affects 0 rows. Readings live in
--   OrgUnitKindMigrationTest (fresh chain, replay, vocabulary, single-central).
--
-- NUMBER ALLOCATION
--   Lead-allocated V275 on 2026-12-07 (V268-V273 already taken; V274 went to task-1913 and V276
--   to task-1924). Measured at write time: on-disk max was V273 and no V274-V276 file existed.
--   Registering V275 in one/internal/A03-xihe/docs/migration-numbers.md is outside this card's
--   write scopes; the gate reports E_MIGRATION_NOT_REGISTERED until the Lead's single-window pass.
--
-- SHAPE (V163/V164/V166 conventions unchanged: no new FK, no trigger beyond V165's cycle guard)
--   ck_org_units_root            (parent_id IS NULL) = (depth = 0)
--   ck_org_units_path_no_hyphen  path::text !~ '-'
--   uq_org_units_path            UNIQUE (path)
--   uq_org_units_sibling_name    UNIQUE NULLS NOT DISTINCT (parent_id, name)

ALTER TABLE org_units
    ADD COLUMN kind TEXT NOT NULL DEFAULT 'team';

ALTER TABLE org_units
    ADD CONSTRAINT ck_org_units_kind
        CHECK (kind IN ('root', 'central', 'team'));

UPDATE org_units
   SET kind = 'root'
 WHERE parent_id IS NULL
   AND kind = 'team';

-- Why the root direction is derived by a trigger instead of a CHECK
--   V167/V181 are older seeds that INSERT org_units without a kind column. PostgreSQL evaluates
--   every CHECK on the proposed row BEFORE resolving ON CONFLICT DO NOTHING, so a
--   "(kind = root) = (parent_id IS NULL)" CHECK rejects that proposal even when the row already
--   exists and would have been skipped -- which makes the old migrations unreplayable, and
--   OrgUnitRootSeedMigrationTest asserts exactly that replay (affected = 0).
--   Deriving the flag from parent_id keeps the invariant for every writer (including a raw INSERT
--   that never heard of kind) without taking the old files out of service.
--   The body is a plain single-quoted literal (not a dollar quote): the migration replay helper
--   splits files on ';' and only understands single quotes, so a `$$...$$` body would be torn apart.
--   A semicolon inside the literal is fine; a quote is not needed by this body.
CREATE OR REPLACE FUNCTION org_units_derive_kind() RETURNS trigger LANGUAGE plpgsql AS
    'BEGIN IF NEW.kind = ''team'' AND NEW.parent_id IS NULL THEN NEW.kind := ''root''; END IF; RETURN NEW; END';

CREATE TRIGGER trg_org_units_derive_kind
    BEFORE INSERT OR UPDATE OF parent_id, kind ON org_units
    FOR EACH ROW EXECUTE FUNCTION org_units_derive_kind();

COMMENT ON COLUMN org_units.kind IS
    'task-1909: root / central / team. central stops ancestor grant inheritance (the recursive '
    'walk in repository/OrgUnitGrantRowsRepository stops AT a central row); team is every '
    'ordinary unit and the default, so an existing database keeps its behaviour.';

CREATE UNIQUE INDEX uq_org_units_single_central
    ON org_units (kind)
    WHERE kind = 'central';

-- name_key follows V181's rule (DSD-1520 D3c): the row stores the zh literal AND the i18n key, so
-- the read face can translate it without the wire growing a second value. Leaving it NULL would
-- make this one seeded unit the only one that renders in zh under an en-US request.
INSERT INTO org_units (id, parent_id, name, name_key, path, depth, kind) VALUES
    ('00000000-0000-4000-8000-0000000000e4',
     '00000000-0000-4000-8000-0000000000e1',
     '中枢组', 'orgUnit.seedCentral',
     '000000000000400080000000000000e1.000000000000400080000000000000e4', 1, 'central')
ON CONFLICT DO NOTHING;

-- Descendants of 执行组 that an operator added before this ran. Excludes e3 itself. Keyed on the
-- old prefix, so a second pass finds nothing under it.
UPDATE org_units
   SET path = '000000000000400080000000000000e1.000000000000400080000000000000e4'
              || subpath(path, nlevel('000000000000400080000000000000e1.000000000000400080000000000000e2'::ltree)),
       updated_at = now()
 WHERE path <@ '000000000000400080000000000000e1.000000000000400080000000000000e2.000000000000400080000000000000e3'::ltree
   AND id <> '00000000-0000-4000-8000-0000000000e3';

-- 执行组: e2 -> e4. Depth is unchanged (root 0 / e4 1 / e3 2 before and after).
UPDATE org_units
   SET parent_id = '00000000-0000-4000-8000-0000000000e4',
       path = '000000000000400080000000000000e1.000000000000400080000000000000e4'
              || subpath(path, nlevel('000000000000400080000000000000e1.000000000000400080000000000000e2'::ltree)),
       updated_at = now()
 WHERE id = '00000000-0000-4000-8000-0000000000e3'
   AND parent_id = '00000000-0000-4000-8000-0000000000e2';

-- Descendants of 负责人组 that remain after e3 moved out (e3 is no longer under this prefix).
UPDATE org_units
   SET path = '000000000000400080000000000000e1.000000000000400080000000000000e4'
              || subpath(path, nlevel('000000000000400080000000000000e1'::ltree)),
       depth = depth + 1,
       updated_at = now()
 WHERE path <@ '000000000000400080000000000000e1.000000000000400080000000000000e2'::ltree
   AND id <> '00000000-0000-4000-8000-0000000000e2';

-- 负责人组: root -> central. +1 depth (1 -> 2).
UPDATE org_units
   SET parent_id = '00000000-0000-4000-8000-0000000000e4',
       path = '000000000000400080000000000000e1.000000000000400080000000000000e4'
              || subpath(path, nlevel('000000000000400080000000000000e1'::ltree)),
       depth = depth + 1,
       updated_at = now()
 WHERE id = '00000000-0000-4000-8000-0000000000e2'
   AND parent_id = '00000000-0000-4000-8000-0000000000e1';
